# CrossDrop（极速互传）

一款面向 Android 跨品牌设备的高速局域网/离线直连文件互传应用，支持同 Wi-Fi 自动发现、无网热点扫码直传、系统分享面板直接调起、已安装应用（含拆分包 `.apks`）直传以及面向电脑/其他设备的网页免装互传。

## 下载安装

- 本次 Android 构建为 **v1.2.7**（`versionCode = 10`）
- 适用设备：**Android 10 及以上（`minSdk = 29`）**，仅支持 **`arm64-v8a`**
- 本地签名包为 `CrossDrop-v1.2.7.apk`（9.78 MiB）。公开发布的版本见 [GitHub Releases](https://github.com/lryyddy/CrossDrop/releases)。
- 本次签名包的 SHA-256 为 `A8BD2B7DC02E90A8BF9DA8BFB6975678AD26DF8DA794B859F6725A0BE6E2656F`

中文名称保留「极速互传」，英文名称统一为 CrossDrop。沿用原来的应用 ID 和签名，可覆盖升级 v1.2.6。保留与 Windows v1.0.1、v1.0.2 通信的扫码与传输协议。兼容性提示按协议版本显示，已完成的批次重试不再触发额外的维护调度。

## 核心特性

- **按需待命**。打开应用、返回前台和网络变化时及时刷新附近设备，空闲后减少广播。默认关闭后台接收待命，离开应用后空闲保留约 60 秒，已有传输、热点和网页共享单独管理。需要长时间后台接收时可在设置中手动开启待命。系统仍可能限制后台进程。

- **自定义接收目录**。在「传输与保存设置」中选择默认文件夹，也可以按批次临时改选。关闭「媒体自动归类」后，单独发送的图片、视频和音频也存入所选目录。

- **跨品牌局域网互传**：同一 Wi-Fi 下自动发现附近设备，支持二维码扫码配对、6 位数字设备码核对、可信设备管理与手动添加 IP/端口。
- **无网热点直连**：利用 Android `LocalOnlyHotspot` 生成热点与二维码，无需路由器、不耗移动流量，支持断线重试与同一会话免重复确认续传。
- **端到端加密与完整性校验**：手机间默认使用双向 TLS 加密传输，4 MiB 分块实时计算与校验 SHA-256，支持暂停/继续与断点续传。
- **高速批量传输**：支持递归发送整个文件夹并保留目录层级、选择性接收、剩余空间预检；满足条件的小文件批次自动启用双通道复用连接。
- **系统分享与应用直传**：支持从系统「分享」面板直接选择发送文件/图片/文本，也支持直接提取并发送已安装应用的 APK 或拆分包（`.apks`）。
- **网页免装互传**：默认关闭，按需开启。电脑或其他手机浏览器扫码/输入地址即可互传文件与文本，支持手机端审批授权、HTTPS 自签名校验及可信局域网 HTTP 便捷模式。
- **轻量化前台通知**：常规浏览与选文件时不常驻通知栏，仅在传输、热点、网页共享或手动开启「后台接收待命」时按需运行前台服务。

## 从源码构建

### 环境要求

- JDK 17
- Android SDK（`compileSdk = 37` / `buildToolsVersion = "36.0.0"`）

### Debug 构建与单元测试

```bash
./gradlew -PdeviceTestBuild=release :app:testReleaseUnitTest :app:lintRelease
./gradlew assembleDebug
```

### Release 签名构建

正式签名密钥不包含在仓库中。如需自行编译签名版本，请在项目根目录准备 `keystore/release.jks` 和 `keystore.properties`（已被 `.gitignore` 忽略）：

```properties
storeFile=keystore/release.jks
storePassword=your_store_password
keyAlias=your_key_alias
keyPassword=your_key_password
```

然后执行：

```bash
./gradlew assembleRelease
```
