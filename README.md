# Tivplay

Tivplay 是一款面向 Android TV、支持遥控器操作的播放器，应用 ID 为 `com.ai.playtv`，最低支持 Android 8（API 26）。本仓库拥有独立的 Gradle Wrapper 和 `app`、`base`、`model`、`support` 模块。

当前 debug 包提供媒体来源输入与播放验证页面；GitHub、HTTPS 地址和播放列表等路径仍在逐步验证。已验证的设备、来源和未完成的回归见 [播放验证记录](docs/feature/test-tv-playback.md)，不能将测试页面视为完整发布版本。

## 获取源码

```sh
git clone https://github.com/earthpanda/Tivplay.git
cd Tivplay
```

## 构建 Tivplay

用 Android Studio 打开本仓库，配置 JDK 17 和 Android SDK 35。工程使用 Gradle Wrapper；首次构建需要下载 Gradle 和相关依赖，或已有可用缓存。

在 Windows 的项目根目录执行：

```powershell
powershell -ExecutionPolicy Bypass -File .\build-playtv.ps1
```

发布包使用 `powershell -ExecutionPolicy Bypass -File .\build-playtv.ps1 -Release`；离线构建可加 `-Offline`。默认入口构建 debug 包并启用 `-DTest=true`；两种构建均对照 APK 与 SDK AAR 中的 32 位和 64 位原生库。入口允许不共享构建输出的其他工程并行，并等待可识别的同工程或共享构建输出；无法识别归属时按 AGENTS 核实。入口使用单次 Gradle 守护进程和进程内 Kotlin 编译，结束后只清理本次进程。直接 Gradle 打包或 Android Studio 默认 Run 会提示使用该入口；安装时使用本次入口成功生成的 APK。Linux/macOS 的等效打包入口尚未提供。

校验成功后，脚本会在对应的 APK 输出目录生成 `Tivplay-debug.apk` 或 `Tivplay-release.apk`，供分发使用；Gradle 原始输出仍保留。只有本次脚本成功结束后，才能把同名文件作为本次构建结果。

首次克隆后，debug 包默认使用 Android 本机调试签名，无需项目私钥。若本机已配置项目签名，debug 继续使用该签名，以便覆盖安装现有版本。release 始终需要项目签名。项目签名默认从当前用户目录的 `.android/playtv-signing/` 读取 `playtv.p12` 和 `signing.properties`；也可设置 `PLAYTV_SIGNING_DIR` 指向这两个文件所在的目录。属性文件包含 `storePassword`、`keyPassword` 和 `keyAlias`，私钥及密码不放入仓库；配置不完整时构建会失败，需补齐或移除该配置。不同签名的 APK 无法直接覆盖安装；更换机器时如需继续升级已有版本，应安全迁移原签名。release 和 debug 均关闭代码缩减和混淆，实际运行验证见功能记录。

发布正式版本时，从实际签名 APK 生成 `update.json`，与 APK 一起上传到同一个 GitHub Release。生成工具与字段见 [应用自更新](docs/feature/app-update.md)。

当前应用版本为 `0.1.6`、Android `versionCode` 为 `7`。后续发布需要更新 `app/build.gradle.kts` 中的 `versionName`，并确保每个新发布版本的 `versionCode` 大于之前已发布版本；签名与应用 ID 保持一致才能覆盖升级。

## 播放能力

仓库包含打包所需的播放器二进制依赖。普通 APK 支持 SMB2/SMB3；独立的 `-SmbTest` 调试包提供专项验证入口。

## 安装到设备

成功构建并校验的 APK 位于 `app/build/outputs/apk/debug/Tivplay-debug.apk`。设备启用 ADB 并连接后，在项目根目录使用实际设备序列号安装：

```powershell
adb devices -l
$deviceSerial = '在此填写设备序列号'
adb -s $deviceSerial install -r .\app\build\outputs\apk\debug\Tivplay-debug.apk
```

安装命令返回 `Success` 表示安装成功。如果设备上的已有版本签名不同，覆盖安装会失败，应先确认处理方式。其他项目可通过应用 ID `com.ai.playtv` 识别已安装的 Tivplay；安装和实际播放能力需要分别验证。

## 开发资料

- [项目工作规则](AGENTS.md)
- [播放验证记录](docs/feature/test-tv-playback.md)
- [播放器开发计划](docs/plans/playtv-player-v1-plan.md)
- [播放器能力协作](docs/collaboration/player-ui-capability.md)
- [依赖与构建配置](docs/rule/build-dependency-catalog.md)
