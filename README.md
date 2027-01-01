# android-server

专为 Android 稳定后台长连接场景设计的个人服务聚合仓库（Monorepo），采用**「单长连接复用 + 插件化架构」**：

- **单条长连接**：Android 端仅维持 1 条到 `ntfy` 的 WebSocket 前台服务，彻底避免多 App 保活导致的移动网络射频错峰唤醒耗电。
- **插件化扩展**：业务能力以 `BackgroundPlugin` 形式热插拔注册，新功能自动复用底层保活、网络感知重连、消息分发与主界面导航，无需改动连接引擎。
- **服务端解耦**：`server/bridges/` 存放各外部服务到 `ntfy` 的轻量 Sidecar 桥接器（首期内置 `SyncClipboard -> ntfy`），桌面端与 iOS 端继续使用原版客户端零改动。

## 目录结构

```text
android-server/
├── .github/workflows/
│   ├── android-ci.yml                 # 固定密钥签名构建 APK 并自动发布到 GitHub Releases
│   └── bridges-ci.yml                 # Sidecar 桥接脚本语法与 Docker 构建校验
├── server/
│   ├── docker-compose.yml             # 桥接服务编排
│   ├── .env.example                   # 环境变量模板
│   └── bridges/
│       ├── syncclipboard-bridge/      # SyncClipboard SignalR -> ntfy 桥接器
│       └── _template/                 # 新增外部服务桥接器的脚手架模板
└── android/
    ├── gradle/libs.versions.toml      # 统一依赖版本目录
    └── app/src/main/java/com/fancloud/androidserver/
        ├── AndroidServerApp.kt        # 插件注册入口（新增模块仅需追加 1 行）
        ├── MainActivity.kt            # 动态渲染各插件 Tab + 连接诊断与设置页
        ├── core/
        │   ├── config/                # 统一配置中心（StateFlow 响应式，支持 https 与双鉴权）
        │   ├── connection/            # 单 WebSocket 前台服务、断网感知、开机自启
        │   ├── plugin/                # BackgroundPlugin 接口与 PluginRegistry 注册中心
        │   └── runtime/               # 全局共享 OkHttpClient 与应用级协程作用域
        └── plugins/
            ├── alerts/                # ntfy 普通告警通知插件
            ├── clipboard/             # SyncClipboard 剪贴板插件 + 透明焦点代理页 + 磁贴
            └── _example/              # 扩展新服务的参考插件模板
```

## 快速开始

### 1. 部署服务端 Bridge（SyncClipboard -> ntfy）

```bash
git clone https://github.com/FanCloudServer/android-server.git
cd android-server/server
cp .env.example .env
# 编辑 .env，填入 SyncClipboard 和 ntfy 的地址（支持 https:// 或内网 http://）与凭据
docker compose up -d --build
```

- **SyncClipboard 地址**：只需填 `SC_URL`（如 `https://clip.example.com` 或内网 `http://syncclipboard-server:5033`），程序会自动派生对应的 `wss://` / `ws://` SignalR 地址（也兼容手动指定 `SC_WS_URL`）。
- **ntfy 鉴权（双模式）**：填写 `NTFY_USER` + `NTFY_PASS`（Basic Auth）或 `NTFY_TOKEN`（Bearer Token）任一种即可；同时填写时优先使用 Token。
- 确保 `docker-compose.yml` 中的外部网络名与你现有的 `ntfy`、`syncclipboard-server` 容器所在网络一致（若均填写公网 `https://` 地址则无需共享内网）。

### 2. 下载并安装 Android 端（GitHub Releases）

1. 打开仓库的 **Releases** 页面，直接下载最新 `.apk` 安装到手机（每次推送到 `main` 会自动更新 `latest` Release；推送 `v*` 标签会创建独立版本 Release）。
2. 为支持后续版本**无损覆盖安装**（不丢失已填配置），建议在仓库 `Settings -> Secrets and variables -> Actions` 配置以下 4 个 Secrets（未配置时 CI 会自动回退为 Debug 包）：
   - `KEYSTORE_BASE64`：`.jks` 签名文件的 Base64 编码
   - `KEYSTORE_PASSWORD`：Keystore 密码
   - `KEY_ALIAS`：密钥别名（如 `androidserver`）
   - `KEY_PASSWORD`：密钥密码
3. 打开 App，在 **「设置」** Tab 中按官方习惯直接填写：
   - **ntfy 服务器地址**：直接填 `https://ntfy.你的域名`（底层自动转换为 `wss://`）。
   - **ntfy 鉴权**：填「用户名 + 密码」或「Access Token」均可（两者都填时优先使用 Token）。
   - **SyncClipboard 地址与账号密码**：填 `https://clip.你的域名` 与对应凭据。
4. 点击 **「保存配置并重连」**，授予通知权限，并在手机系统设置中为本 App 开启「自启动 + 电池无限制 + 多任务锁定」。
5. 在下拉控制中心添加 **「传剪贴板」** 快捷磁贴。

---

## 后期如何扩展新服务（3 步迭代）

例如未来你想加入「定时自动签到」「服务器命令触发」「短信转发」或「设备状态心跳」：

1. **客户端新增插件**：复制 `android/app/src/main/java/com/fancloud/androidserver/plugins/_example/TemplatePlugin.kt` 到 `plugins/<your_feature>/`，实现 `BackgroundPlugin` 接口：
   - 在 `subscribedTopics(config)` 返回该功能需要监听的 ntfy Topic（底层会自动合并进唯一一条 WebSocket）。
   - 在 `onMessage(context, message, config)` 处理收到的数据或指令。
   - 在 `Content()` 用 Jetpack Compose 编写独立界面。
2. **注册插件**：在 `AndroidServerApp.kt` 的 `PluginRegistry(plugins = listOf(...))` 中追加一行实例，主界面底部导航与消息路由会自动生效。
3. **（可选）服务端新增桥接**：复制 `server/bridges/_template/` 到 `server/bridges/<your_bridge>/`，将外部事件统一转为轻量 JSON 推送到对应 Topic，并在 `server/docker-compose.yml` 中增加一个 service。
