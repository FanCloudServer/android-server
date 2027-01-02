# android-server 公开版代码审查与修复建议

> **历史归档说明**：本文档基于早期提交 `9af7e66` 的代码审查记录，文中列出的 P0 / P1 / P2 主要缺陷（纯变更信号隐私模式、分享组件隔离、确认后去重、序列化字节上限、SignalR 握手与状态恢复、连接状态机代次隔离、Keystore 加密与账号切换清理、独立 Docker Compose 网络、CI 权限拆分等）均已在后续版本中修复，保留本文档仅供追溯演进背景。

审查基于 [9af7e66](https://github.com/FanCloudServer/android-server/tree/9af7e66d103edf2e1235babda6add3b5128e16ee)。适用于自行部署 ntfy、SyncClipboard 和 Bridge 的用户。下文源码链接固定到审查版本。

**发布建议**　优先解决剪贴板内容暴露、外部调用边界、消息漏发和错误复制。完成断线与切换账号测试前，建议保留原客户端作为备用。单连接复用值得保留，耗电改善幅度需要同设备对照测试。

**产品边界**　项目将两种功能合并到 Android 客户端，Bridge 仍需两个上游服务。当前实现支持文本上传、接收和手动复制。图片和文件只传递部分元数据，告警列表及剪贴板列表只在内存中保存。建议 README 补充支持矩阵、已验证上游版本、离线语义和权限要求。用户自选的主题、服务器位置、编程语言和缓存时长均不作为缺陷。

**证据等级**　“复现”指直接调用原版 Bridge 函数并替换网络依赖。“源码”指可以从代码确认的行为。“待验证”指具体影响取决于设备、服务版本或部署配置。未编译 APK，未做真机、真实 SignalR、Docker 全链路或耗电测试。以下验收项均为建议测试，未标为复现的项目不代表实测通过。

## P0　公开推荐使用前优先解决

### 01　剪贴板正文被复制到第二个服务和通知栏〔源码〕

[Bridge 转发](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/server/bridges/syncclipboard-bridge/bridge.py#L94-L122) 将短文本全文、长文本前 200 个字符、文件名和内容摘要发给 ntfy。即使将 INLINE_TEXT_LIMIT 设为 0，非空文本仍发送预览。未设置禁止缓存的请求头，实际留存取决于服务配置。[状态摘要](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/java/com/fancloud/androidserver/plugins/clipboard/ClipboardPlugin.kt#L80-L86) 又将短文本前 20 个字符交给[前台通知](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/java/com/fancloud/androidserver/core/connection/UnifiedPushService.kt#L268-L277)。传输层加密无法阻止接收服务读取正文。是否能在锁屏看到预览取决于系统设置。

**修复**　默认只发版本、随机事件 ID、变更时间和可选的不透明版本号。省略原文、预览、文件名和可跨事件关联的内容摘要。用户点击后经认证从 SyncClipboard 拉取。通知默认仅显示“剪贴板已更新”。将内联模式作为显式选项，解释缓存和订阅权限。剪贴板事件按需设置 [Cache: no](https://docs.ntfy.sh/publish/#message-caching)，同时在重连时校准最新状态。不要对需要离线补收的告警一并禁用缓存。

**验收**　使用合成短文本、长文本和文件名，检查实际请求体、日志、通知、锁屏和重连结果。隐私模式下以上位置均不包含原文或预览，断线后仍能主动取得最新值。

### 02　分享入口与内部剪贴板操作共用导出组件〔源码，系统表现待验证〕

[Manifest](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/AndroidManifest.xml#L45-L57) 对外开放的 [ClipboardProxyActivity](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/java/com/fancloud/androidserver/plugins/clipboard/ClipboardProxyActivity.kt#L23-L88) 同时处理系统分享、上传本地剪贴板、写入指定文本和拉取远端内容。分享分支会自动上传。内部动作依赖窗口焦点，获得焦点不能证明用户同意该操作。此处未验证其他应用能够静默读取数据。

**修复**　将通知和磁贴指向不导出的内部 Activity。对外只保留专用分享页，严格检查动作、类型、大小及空值，在显示目标服务并取得确认后上传。取消、异常、未知动作都不改变本地和远端状态。参考 [Android 导出组件说明](https://developer.android.com/privacy-and-security/risks/android-exported)。

**验收**　通过应用边界测试验证外部调用不能触发内部动作。正常分享可确认或取消，通知和磁贴保持可用。

## P1　影响消息正确性、可靠性与账号隔离

### 03　发布前提交去重状态，失败后相同内容被跳过〔复现〕

[去重与发布](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/server/bridges/syncclipboard-bridge/bridge.py#L89-L122) 在 POST 成功前更新 last_pushed_hash。[异常处理](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/server/bridges/syncclipboard-bridge/bridge.py#L162-L166) 只记录警告。模拟连续两次 GET 返回相同内容，第一次 POST 超时，第二次允许成功。实测 GET 2 次、POST 1 次，第二次直接返回。该内容在哈希变化或进程重启前可能一直被跳过。

**修复**　分开记录待发送和已确认状态，成功确认后才更新后者。超时、429 和 5xx 采用有上限的退避与抖动，尊重 Retry-After。认证失败进入可见的配置错误状态。重试复用事件 ID，让接收端处理响应丢失造成的重复。避免在 SignalR 接收循环内等待重试。

**验收**　覆盖超时后成功、连续失败、响应丢失、相同事件重复到达和 A→B→A。对首次超时用例应观察到两次 POST，客户端只展示一次。

### 04　按原文长度判断，实际 JSON 可能远超消息上限〔复现〕

[长度判断](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/server/bridges/syncclipboard-bridge/bridge.py#L94-L106) 忽略 JSON 转义、字段和文件名开销。[示例配置](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/server/.env.example#L19-L20) 暗示 3500 字节足够。以默认阈值、Text 类型、空文件名运行原函数，记录 POST 的 content 字节数。

| 合成输入 | 原文 UTF-8 字节 | 实际 JSON 字节 | 结果 |
|---|---:|---:|---|
| 3500 个 a | 3500 | 3677 | 全文 |
| 1750 组双引号加空格 | 3500 | 5427 | 全文 |
| 3500 个双引号 | 3500 | 7177 | 全文 |
| 1167 个“中” | 3501 | 776 | 预览 |

以 4096 字节为例，中间两组超限。实际处理取决于 [ntfy 发布和附件配置](https://docs.ntfy.sh/publish/)。即使 HTTP 成功，客户端也未必取得可解析的 JSON 正文。

**修复与验收**　对最终序列化后的 UTF-8 字节计数，超限则退回最小变更事件。测试边界前后各 1 字节、引号、换行、反斜杠、emoji、超长文件名和服务器自定义限制。验收必须检查 Android 最终收到的 message。

### 05　握手和重连缺少状态恢复〔源码，协议兼容待验证〕

[SignalR 循环](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/server/bridges/syncclipboard-bridge/bridge.py#L138-L170) 把第一次 recv 整体记为握手成功，未解析错误或保留同帧后续记录。首次收到响应没有独立超时，正常关闭后可能立即反复连接。只有收到特定事件才 GET 当前内容，断线期间的变更可能一直不可见。连续事件均读取最新快照，中间版本可能合并。

**修复**　按记录分隔符解析握手和业务帧，设置握手超时，处理错误与关闭原因，避免打印原始帧。连接成功后校准最新版本，首连是否导入旧内容由产品明确。将读取与发布移出接收循环。若承诺完整历史，需要上游提供可按版本读取的历史记录，仅凭最新快照无法恢复中间值。

**验收**　覆盖握手错误、握手与事件同帧、正常关闭、长时间无响应、离线修改后不再产生新事件，以及快速连续修改。与选定的 SyncClipboard 版本验证事件名称、字段、心跳及认证。

### 06　点击历史长文本可能复制另一条内容〔源码〕

[历史记录点击逻辑](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/java/com/fancloud/androidserver/plugins/clipboard/ClipboardPlugin.kt#L201-L225) 对截断文本调用 [fetchLatest](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/java/com/fancloud/androidserver/plugins/clipboard/SyncClipboardClient.kt#L44-L62)，没有核对类型或摘要就写入剪贴板并提示成功。长文本 A 后出现 B，点击 A 可能复制 B。请求失败时该分支也缺少提示。

**修复与验收**　有版本读取接口时按版本获取。仅支持最新值时，核对类型和已有记录摘要，不匹配则保持原剪贴板并明确提示“该版本已过期”。新隐私模式若无稳定版本号，只提供“拉取最新”，不展示可恢复旧内容的按钮。测试 A→B、A→图片、空值、超时和页面退出。

### 07　旧连接回调会修改新连接状态〔源码，时序待验证〕

[网络回调与重连](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/java/com/fancloud/androidserver/core/connection/UnifiedPushService.kt#L92-L138) 关闭旧连接后立即创建新连接。[关闭和失败回调](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/java/com/fancloud/androidserver/core/connection/UnifiedPushService.kt#L191-L235) 无条件清空共享引用并安排重试。旧回调晚到可能让仍在工作的连接失去引用。监听所有符合条件的网络也会让非当前网络的丢失影响现有连接。

**修复与验收**　用单一串行状态机管理连接、配置版本和重试任务。每次替换连接递增代次，所有回调先确认身份，销毁后拒绝重试。按实际默认网络变化重连。模拟 A 关闭回调晚于 B 打开、反复保存配置、Wi-Fi 与蜂窝切换、服务销毁，断言最多一条有效订阅，旧消息不会进入新账号。

### 08　接收进度提前推进且无法跨进程恢复〔源码〕

[接收逻辑](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/java/com/fancloud/androidserver/core/connection/UnifiedPushService.kt#L175-L211) 在插件处理前更新内存中的 lastMessageId，随后并发派发。[插件注册表](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/java/com/fancloud/androidserver/core/plugin/PluginRegistry.kt#L21-L29) 将异常转换为未消费。处理失败可能被跳过，晚完成的旧消息也可能排到列表首位。重启后无游标，切换服务时旧游标又可能被复用。

**修复与验收**　采用有界有序队列，区分已处理、未匹配、可重试失败和永久无效。保留协程取消语义。按服务地址、账号和订阅集合隔离进度，处理完成后提交连续游标；若持久化游标，同步保证相应业务结果已可靠保存。验证混合主题、无缓存事件和缓存过期时的补收策略，避免以不可回放的剪贴板事件作为告警恢复的唯一依据。测试进程重启、插件抛错、乱序完成和重复回放。

### 09　凭据进入普通偏好文件，账号切换缺少清理〔源码〕

[配置存储](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/java/com/fancloud/androidserver/core/config/ServerConfigStore.kt#L82-L135) 将密码和 Token 写入应用私有 SharedPreferences。[Manifest](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/AndroidManifest.xml#L12-L18) 启用备份，未声明排除规则。按 [Android Auto Backup](https://developer.android.com/identity/data/autobackup) 的默认范围，偏好文件可能参与备份。私有文件不意味着其他普通应用可以直接读取。插件由 [Application](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/java/com/fancloud/androidserver/AndroidServerApp.kt#L17-L28) 长期持有，保存新配置未清除旧列表。

**修复与验收**　将凭据与普通配置分离，使用 Android Keystore 支持的密钥保护本地凭据，排除云备份及设备迁移中的敏感文件，处理迁移和密钥失效。切换身份时取消旧请求，清理记录、通知操作、回声标记与游标。验证从旧版本升级、备份恢复及 A 账号切到 B 后旧数据不可见。

### 10　示例地址会触发连接，主题冲突可能吞掉告警〔源码〕

[默认配置](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/java/com/fancloud/androidserver/core/config/ServerConfigStore.kt#L90-L108) 将示例域名作为真实值。[主界面](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/java/com/fancloud/androidserver/MainActivity.kt#L45-L46) 会据此启动服务。[剪贴板插件](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/java/com/fancloud/androidserver/plugins/clipboard/ClipboardPlugin.kt#L54-L77) 优先消费同名主题，解析失败也返回已消费，未校验 schema。若告警和剪贴板主题相同，普通告警可能无提示消失。URL 校验主要检查前缀和长度，非法地址可能在构建请求时抛错。

**修复与验收**　初始地址留空，示例仅作输入提示。保存前解析 URL、校验主题格式和互斥关系，提供只启用告警的模式。要求显式确认匿名发布剪贴板事件，文档提供最小读写权限示例。按 schema、类型和字段校验消息，对未知版本给出脱敏诊断。验证首次安装无外连、无效地址不崩溃、主题冲突不可保存、权限不足可定位。

## P2　部署、维护与发布体验

### 11　公网地址配置仍强制依赖外部 Docker 网络〔源码〕

[快速开始](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/README.md#L40-L54) 允许两个服务均使用公网 HTTPS，但 [Compose](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/server/docker-compose.yml#L17-L40) 始终引用 external 网络。根据 [Docker Compose 网络规范](https://docs.docker.com/reference/compose-file/networks/#external)，该网络不存在时 Compose 不会创建它。

**修复与验收**　默认使用 Compose 自建网络，将外部网络放入可选覆盖文件。对必填变量做非空检查，启动时拒绝占位凭据。分别在无预建网络和已有共享网络的环境验收，确保文档命令可直接使用。

### 12　客户端在上传成功前标记本地回声〔源码〕

[上传函数](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/java/com/fancloud/androidserver/plugins/clipboard/SyncClipboardClient.kt#L20-L41) 在请求前登记摘要，[回声过滤](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/android/app/src/main/java/com/fancloud/androidserver/plugins/clipboard/ClipboardLoopGuard.kt#L10-L29) 在 15 秒内按内容消费一次。上传失败后另一设备复制相同文本可能被隐藏，延迟到达的自身事件也可能重复显示。

**修复与验收**　优先使用来源设备和操作 ID。上游不支持时记录待确认操作，失败时撤销，区分超时未知与明确拒绝，避免永久吞掉无法确认来源的事件。测试失败后同文、先回声后响应及多设备同文。

### 13　构建成功不能证明业务可用，发布签名可能变化〔源码〕

[Bridge CI](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/.github/workflows/bridges-ci.yml) 只检查语法和镜像构建。[Android CI](https://github.com/FanCloudServer/android-server/blob/9af7e66d103edf2e1235babda6add3b5128e16ee/.github/workflows/android-ci.yml#L39-L86) 缺少签名配置时回退到调试包，临时签名不能保证跨构建覆盖安装。仓库未包含 Gradle Wrapper，首次本地构建缺少统一入口。

**修复与验收**　普通 PR 使用只读权限运行测试、Lint 和调试构建。受信任发布任务独立持有签名权限，正式标签缺少密钥时停止发布，调试包单独标识。补充 Wrapper 或明确本地工具链版本，验证两个连续正式版本覆盖安装。Bridge CI 加入上述超时、编码、重连用例，并用隔离测试服务验证从变更到客户端消费的完整路径。

## 建议拆分与发布门槛

1. **隐私与权限**　先让客户端兼容旧消息和新版变更事件，再切换 Bridge 默认格式。旧客户端无法理解新事件时应提示升级。回退不应自动重新启用正文转发。
2. **投递与复制正确性**　落实确认后去重、失败重试、重连校准、消息大小限制和过期记录保护。所有测试使用合成数据。
3. **连接与账号隔离**　加入可控制回调顺序的测试，验证前后台、进程重建、网络切换和账号切换。记录活动连接数、重试次数及脱敏错误类别，不记录内容或凭据。
4. **发布验证**　全新部署与升级分别验收。最低支持版本、目标版本和至少一台实际设备覆盖通知授权、磁贴、分享、锁屏和重启。记录上游版本、测试环境及未覆盖场景后再声明兼容性。
