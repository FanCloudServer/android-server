# android-server

专为 Android 稳定后台长连接场景设计的个人服务聚合仓库（Monorepo），采用**「单长连接复用 + 插件化架构」**：

- **单条长连接**：Android 端通过一条 ntfy WebSocket 接收告警与剪贴板信号。首次订阅以服务器连接时间为起点，重连使用告警发布秒数（`?since=<Unix 秒>`），按订阅范围保存最近 512 条已处理告警 ID，避免同秒补收时重复提醒。剪贴板信号不推进告警断点。升级时旧 ID 无法区分告警和未缓存信号，仅首次回看最近 5 分钟，可能漏掉更早的离线通知。
- **隐私优先设计**：剪贴板桥接默认走**纯变更信号模式**（`BRIDGE_INLINE_TEXT=false` + `X-Cache: no`），剪贴板明文不经过 `ntfy` 缓存也不出现在锁屏/通知栏，用户点击时直连 SyncClipboard 拉取并校验 SHA-256 防误复制；Android 凭据使用 Keystore AES-256-GCM 加密存储并全面禁用系统云备份与设备迁移，分享入口与内部剪贴板代理严格组件隔离。
- **插件化扩展**：业务能力以 `BackgroundPlugin` 形式热插拔注册，新功能自动复用底层保活、网络感知重连、消息分发与主界面导航，无需改动连接引擎。

## 目录结构

```text
android-server/
├── .github/workflows/
│   ├── android-ci.yml                 # 单元测试 + Lint + 固定签名构建滚动 latest Release
│   ├── release.yml                    # v* 标签正式发版（强制校验固定签名 + SHA256SUMS）
│   └── bridges-ci.yml                 # 桥接脚本单元测试、Compose 校验与 Docker 构建验证
├── server/
│   ├── docker-compose.yml             # 默认独立网络即可直接启动（无外部网络强依赖）
│   ├── docker-compose.external-net.yml# 可选覆盖文件：接入现有共享外部 Docker 网络
│   ├── .env.example                   # 环境变量模板
│   └── bridges/
│       ├── syncclipboard-bridge/      # SyncClipboard SignalR -> ntfy 桥接器 + 单元测试
│       └── _template/                 # 新增外部服务桥接器的脚手架模板
└── android/
    ├── gradle/libs.versions.toml      # 统一依赖版本目录
    └── app/src/
        ├── main/java/com/fancloud/androidserver/
        │   ├── AndroidServerApp.kt    # 插件注册入口（新增模块仅需追加 1 行）
        │   ├── MainActivity.kt        # 动态渲染各插件 Tab + 表单校验与连接诊断
        │   ├── core/
        │   │   ├── config/            # Keystore AES-GCM 加密存储 + ConfigValidator
        │   │   ├── connection/        # ConnectionCoordinator 状态机 + 持久化断点 + 前台服务
        │   │   ├── plugin/            # BackgroundPlugin 接口与 PluginRegistry（含主题冲突检测）
        │   │   └── runtime/           # 全局共享 OkHttpClient 与应用级协程作用域
        │   └── plugins/
        │       ├── alerts/            # ntfy 普通告警通知插件
        │       ├── clipboard/         # SyncClipboard 插件 + 内部代理页 + 隔离分享页 + 磁贴
        │       └── _example/          # 扩展新服务的参考插件模板
        └── test/java/com/fancloud/androidserver/
            └── ...                    # JVM 单元测试套件
```

## 快速开始

### 1. 部署服务端 Bridge（SyncClipboard -> ntfy）

**方式 A：公网 `https://` 地址直接启动（零外部网络依赖）**

```bash
git clone https://github.com/FanCloudServer/android-server.git
cd android-server/server
cp .env.example .env
# 编辑 .env，填入 SC_URL / NTFY_URL 及凭据
docker compose up -d --build
```

**方式 B：通过共享 Docker 内网连接现有 `ntfy` 和 `syncclipboard-server`**

在 `.env` 中设置 `SHARED_DOCKER_NETWORK=你的共享网络名`，并把 `SC_URL` / `NTFY_URL` 填为容器内网地址，使用叠加编排启动：

```bash
docker compose -f docker-compose.yml -f docker-compose.external-net.yml up -d --build
```

- **隐私默认值**：`BRIDGE_INLINE_TEXT=false`（仅推送变更元数据与 SHA-256，不把明文发到 `ntfy`），`NTFY_NO_CACHE=true`（附带 `X-Cache: no` 禁止 `ntfy` 落盘缓存）。
- **ntfy 双鉴权**：填写 `NTFY_USER` + `NTFY_PASS`（Basic Auth）或 `NTFY_TOKEN`（Bearer Token）任一种即可；同时填写时优先使用 Token。

### 2. 下载并安装 Android 端（GitHub Releases）

1. 打开仓库的 **[Releases](https://github.com/FanCloudServer/android-server/releases)** 页面下载最新 `.apk` 及校验文件 `SHA256SUMS.txt`。
   - PR 触发只读质检（单元测试、Lint、Debug 构建）；推送 `main` 分支通过质检后自动构建并更新滚动 `latest` Release。
   - 推送 `v*` 标签自动触发 `release.yml` 正式发版（强制校验固定密钥 Secrets）。
2. 打开 App 后进入固定 4-Tab 主界面（**总览 / 剪贴板 / 通知 / 设置**），先在 **「设置」** 中填入你的 `ntfy` `https://` 地址、账号密码（或 Token）、告警 Topics 与 `SyncClipboard` 信息，点击 **「保存」** 自动重连。
3. 在手机系统设置中为本 App 开启「自启动 + 电池无限制 + 多任务锁定」，并在下拉控制中心添加 **「传剪贴板」** 快捷磁贴。

- **告警通知**：按 ntfy 优先级（高/普通/低）分渠道提醒并自动归组，点击通知直接跳转到「通知」Tab；本地 Room 数据库持久化最近 500 条记录。
- **剪贴板双向收发**：兼容 SyncClipboard 3.3.6 的 `text`、`dataName`、`transferDataHash` 和旧版 `Clipboard`、`File`，支持**文本、图片与文件**双向收发。上传文本同时填写两套正文字段；图片与文件通过 `PUT /file/{fileName}` + `PUT /SyncClipboard.json` 流式上传（最大 100 MiB，使用 60s 独立长超时客户端），支持应用内选图/选文件、系统分享入口及本机图片剪贴板上传；下载支持从 `file/{dataName}` 与 `/api/history/{profileId}/data` 流式拉取并校验 SHA-256（外链长文本最大 20 MiB，图片/文件最大 100 MiB），图片支持内存 LRU 缩略图预览与写入本机剪贴板，图片/文件均支持一键保存到系统相册/下载目录或调用系统分享。

---

## 本地运行测试

> 本仓库未提交 Gradle Wrapper，本地构建 Android 需要安装 **JDK 17** 与 **Gradle 8.10.2**（与 CI 保持一致）。

```bash
# 服务端 Bridge 单元测试
python -m unittest discover -s server/bridges/syncclipboard-bridge/tests -v

# Android JVM 单元测试与 Lint
cd android && gradle testDebugUnitTest lintDebug
```

---

## 后期如何扩展新服务（3 步迭代）

1. **客户端新增插件**：复制 `plugins/_example/TemplatePlugin.kt` 到 `plugins/<your_feature>/`，实现 `BackgroundPlugin` 接口（`subscribedTopics`、`onMessage`、`onResetState`、`Content`）。
2. **注册插件**：在 `AndroidServerApp.kt` 的 `PluginRegistry(plugins = listOf(...))` 中追加一行实例。
3. **（可选）服务端新增桥接**：复制 `server/bridges/_template/` 到 `server/bridges/<your_bridge>/`，并在 `server/docker-compose.yml` 中追加一个 service。
