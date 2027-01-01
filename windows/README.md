# 极速互传 Windows v1.0.4

Windows 10/11 x64 桌面客户端，Rust 2024、Slint 软件渲染。分发与操作说明见 [使用说明](使用说明.txt)。

## 原生标题栏

使用 Winit 的 Windows 原生接口同步背景、文字和边框。Windows 11 支持单独设置标题栏颜色。Windows 10 按系统能力显示，高对比度模式恢复系统默认颜色。保留窗口拖动、系统菜单和贴靠操作，不修改系统主题或注册表。

## 发送到多台设备

「附近设备」默认单选。切到多选后，文件、文件夹、剪贴板截图和文本均可发给多台设备。每台设备沿用原有的双向 TLS 协议，分别维护确认、暂停、取消和续传状态。一次发送最多同时处理 3 台，其余设备排队。多台设备共享网络和磁盘带宽。

可右键点击本次运行或历史记录中的文件，重新加入发送列表。程序只检查该文件，不会扫描它的父目录。原文件已移动、大小已变化、临时截图已清理或接收尚未完成时，请重新选择来源。文本可复制或重新编辑。

接收确认时可单独勾选允许自动接收，也可在「接收」页管理。仅记住设备不会自动授权收件。已开启每批确认保存位置时，文件仍需确认。

## 接收与续传

收到文件时，确认窗口会显示当前卷可用空间、所选文件还需写入的字节数和预留空间。预留量包括 16 MiB 安全余量，以及同一卷正在写入和等待接收的其他文件剩余量。仅对勾选文件计入本批所需容量。已通过校验的续传进度可以抵扣本批所需空间。

信任设备自动接收时，如空间不足或默认目录不可用，窗口会提示手动确认。可减少勾选的文件，或点「本批换目录」。切换目录保留原进度，新目录按其自身的断点重新核算。确认前不会创建发送方提供的子目录。纯文本无需检查收件磁盘。

单个文件或目录名最多 240 个 UTF-8 字节，相对目录最多 1024 个 UTF-8 字节。超过限制时可缩短名称或改选下级文件夹。

## 构建

在 Windows x64 使用 Rust 的 x86_64-pc-windows-msvc 工具链、Visual Studio Build Tools C++ 和 Windows SDK。首次运行 cargo fetch --locked 获取依赖。以下命令在本项目目录执行。

```powershell
cargo fmt --all -- --check
cargo build --locked --release
cargo test --release --locked -- --test-threads=1
cargo test --release --locked android -- --ignored --nocapture
cargo test --release --locked large_pause_resume -- --ignored --nocapture
cargo test --release --locked throughput -- --ignored --nocapture
```

Android 互操作测试使用同仓库 `android` 目录中已编译的 release、releaseUnitTest Kotlin 类、Gradle 本地依赖及 `JAVA_HOME` 中的 JDK。只在本机回环地址启动测试对端，不调用 ADB。大文件用例会在 target/testdata 下创建 4 GiB 加 777 字节的样本，传输过程中暂停并恢复，最后独立计算整文件 SHA-256。请预留至少 12 GiB。为减少硬盘争用，大文件和 Kotlin 用例分开执行。

如需恢复中途停止的大文件集成测试，可将 CROSSDROP_RESUME_TEST 设为以逗号分隔的四个测试子目录名，依次为接收端、发送端、目标目录和源目录。仅可传入本项目 target/testdata 中对应的随机测试 ID。该模式保留输出以便检查。

## 桌面与发布

v1.0.4 沿用软件渲染和 Winit，启用 Slint 的 accessibility 功能。图像缩略图只针对主动选择的本地 JPEG、PNG、WebP、GIF 和 BMP，单个后台工作线程按视口取样，限制输入 12 MiB、1300 万像素、单边 8192。最多缓存 128 张 100 × 80 RGBA 位图。解码临时内存另计。文件传输期间不再调度新缩略图，不生成磁盘缩略图。主动查看大图时按需读取，输入限制为 48 MiB、3600 万像素、单边 16384，预览长边不超过 2048。文件、收件选择和活动任务使用 VecModel 行更新。

基准用例在本机回环传输 512 MiB，预热 1 轮后取 5 轮中位数。为保持可比性，单独运行，避免与编译、解压或其他磁盘测试并行。该数值不代表无线网络速度。

- 运行 cargo build --release --features ui-qa 后，测试版可通过 --layout-test 在 target 下生成 Slint 布局快照。示例数据和测试入口仅存在于此功能开关启用时。
- 可叠加 --dark 和 --small 检查深色和 910 × 590。布局测试还会验证截图回车、2000 行单项更新、暂停、预览与删除。查看 target/qa-model.log 中的模型计时，计时不含渲染和输入设备延迟。
- 使用 cargo build --release --locked 重新构建正式版。运行 portable_profile 测试和 tests/smoke.ps1 可核对隔离设置、程序目录下的运行库、主窗口及正常退出。
- 测试通过后，运行 ./pack.ps1。必要时通过 -Runtime 指定 Visual Studio Redistributable 目录内的 x64 vcruntime140.dll。脚本重新构建正式版、收集许可并从干净目录生成 ZIP，解压核对每个文件后将包写入上级工作目录。脚本拒绝覆盖同名发布包。

## 代码分工

| 模块 | 内容 |
|---|---|
| src/identity.rs | Windows 用户身份保护、客户端与服务端证书验证 |
| src/lan.rs | 网卡枚举、发现、侦听和网络变化 |
| src/wire.rs | 双向 TLS、HTTP 消息边界与回执 |
| src/storage.rs | 文件枚举、路径保护、4 MiB 分块、断点复核和提交 |
| src/engine.rs | 会话、批量控制和任务状态 |
| src/engine/receive.rs | 接收决策、目录预检、续传进度复用和并发预留 |
| src/desktop.rs | 托盘、电源请求、登录启动与只读防火墙诊断 |
| src/ui.rs 和 ui/main.slint | 窗口、剪贴板、交互与视图 |
