# CrossDrop

局域网点对点文件与文本传输工具，包含 Android 与 Windows x64 客户端，基于双向 TLS 与 4 MiB 分块 SHA-256 校验实现跨端互通。

## 平台与下载

预编译安装包见 [GitHub Releases](https://github.com/lryyddy/CrossDrop/releases/latest)：

| 平台 | 当前版本 | 系统要求 | 安装包 | SHA-256 |
| :--- | :--- | :--- | :--- | :--- |
| Android | v1.3.2 (`versionCode = 16`) | Android 10+ (`arm64-v8a`) | `CrossDrop-v1.3.2.apk` | `32F5F1821B6E03F6446ECAEF7849F355C23C8E76E8BEB2DA705A808623E9F1DB` |
| Windows | v1.0.4 | Windows 10/11 x64 | `CrossDrop-Windows-x64-v1.0.4.zip` | `9E8AC3F72AF59AA998EDA1C3DABF0E8B4DEB2BB96CEE526A6D06071546983683` |

## 主要功能

- 局域网设备自动发现（UDP 53318）、手动连接 IP/端口、二维码配对（6 位设备码核对）
- 双向 TLS 加密传输（协议 v3），支持 4 MiB 分块校验、暂停/继续、取消、断点续传与多设备并发发送（最多 3 台并行）
- 多文件与整个文件夹递归传输、选择性接收、剩余空间预检、自定义接收目录、发送前图片预览与历史记录重新加入待发
- Android 端支持手机/平板/折叠屏响应式布局、系统分享面板接入、已安装应用（含拆分包 `.apks`）直传、无网热点直连、按需开启的网页互传及本地崩溃日志查看/导出
- Windows 端提供绿色便携目录、系统托盘待命、原生标题栏主题同步、剪贴板粘贴（文件/截图/文本）、网卡切换与只读防火墙检查

## 目录结构

- `android/` — Android 客户端源码与构建说明（Kotlin + Jetpack Compose），详见 [android/README.md](android/README.md)
- `windows/` — Windows 客户端源码与构建说明（Rust + Slint），详见 [windows/README.md](windows/README.md)

## 第三方组件声明

Windows 客户端界面基于 Slint（Slint Royalty-free Desktop, Mobile, and Web Applications License 2.0），第三方许可清单随发布包提供。
