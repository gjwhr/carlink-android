# 车机工具箱（CarLink Toolkit Android）

安卓手机端车机工具箱，内置 ADB 协议实现，不依赖电脑即可通过 **无线 ADB** 或 **USB OTG** 连接车机（面向东风奕派 SA8155 / SA8295 车机适配，也兼容标准 Android ADB 设备）。

- 包名：`com.nibajun.carlink`
- 当前版本：`2.1`（versionCode `12`）
- 最低系统：Android 8.0（API 26）
- 预编译 APK：见 [Releases](../../releases)

## 功能

- **设备连接**：无线 ADB（mDNS 自动发现、随机端口扫描、Android 11+ 配对码配对、手动 IP:端口）、USB OTG 有线 ADB
- **车机 ADB / USB 模式控制**（均作用于当前连接的车机）
  - **打开 5555 端口**：写入 `persist.adb.tcp.port=5555`、`vendor.adbd.disable_tcp=false`，并向车机 adbd 发送 `tcpip:5555`，完成后自动重连并显示车机 `wlan0` 地址
  - **锁定有线 ADB**：设置 `sys.usb.device_mode=enable_persist`，持久保持车机 USB ADB 设备模式
  - **切回 USB 模式**：向车机 adbd 发送 `usb:`（等价 `adb usb`），把车机 ADB 端口切回 USB 模式并关闭 5555 监听
- **安装 APK**：支持普通安装与 JDWP 跳板 + PackageInstaller 静默安装（适配 SA8295 shell 密码闸门场景）
- **应用管理**：应用列表、导出 APK、备份、禁用/启用、强行停止、清除数据等
- **设备调试**：设备信息、Shell、系统属性浏览、logcat、进程列表与结束进程、性能信息、启动项管理
- **文件管理**：车机目录浏览、上传/下载、删除等
- 内置本地 Web 控制台，手机端离线可用

## 目录结构

```
AndroidManifest.xml          应用清单（包名 com.nibajun.carlink）
build.ps1                    Windows 命令行构建脚本（javac + d8 + aapt2 + zipalign + apksigner）
assets/web/                  内置 Web 控制台（index.html / app.js / style.css）
res/                         图标与字符串资源
libs/                        libspake2.so（无线调试配对 SPAKE2 JNI 预编译库，arm64-v8a / armeabi-v7a）
src/com/nibajun/carlink/     应用主体与内置 ADB 协议栈
src/io/github/muntashirakon/crypto/spake2/  SPAKE2 JNI 封装
src/org/lsposed/hiddenapibypass/           HiddenApiBypass（Android 隐藏 API 反射辅助）
stubs/                       编译期 stub（VMRuntime）
test/                        签名/证书自测 Java 示例
```

## 构建

环境要求：

- Windows PowerShell
- JDK 17（需包含 `javac`、`jar`、`keytool`）
- Android SDK：`build-tools`（含 `aapt2`、`d8`、`zipalign`、`apksigner`）与 `platforms/android-33/android.jar`

直接运行：

```powershell
.\build.ps1
```

脚本会按以下顺序寻找工具链，也可通过环境变量显式指定：

| 环境变量 | 说明 |
| --- | --- |
| `JAVA_HOME` | JDK 目录 |
| `CARLINK_TOOLS` | 本地工具链目录（默认兼容 `C:\work\carinstaller`，即 `jdk-*` + `android-14` + `android-13\android.jar` 布局） |
| `ANDROID_BUILD_TOOLS` | 含 `aapt2.exe` 等工具的 build-tools 目录 |
| `ANDROID_JAR` | `android.jar` 路径 |

输出：`carlink-release.apk`。

签名说明：仓库**不包含**发布签名证书 `ks.jks`。本地没有 `ks.jks` 时脚本会自动生成一个自用测试证书（密码 `android`）；如需覆盖升级已有安装，请把自有 `ks.jks` 放到项目根目录（storePass/keyPass 为 `android`，或自行修改脚本中的签名参数）。

## 使用提示

1. 手机与车机在同一局域网（或手机开启热点供车机连接）时，可在「设备」页使用无线 ADB：Android 11+ 首次需在车机打开「无线调试 → 使用配对码配对设备」，填入 6 位配对码；之后点「自动找无线端口」即可。
2. 车机当前只支持有线 ADB 时，用 OTG 线连接手机与车机 USB/ADB 口，点「USB 有线连接（OTG）」，再点「打开 5555 端口」。
3. 车机重启后若希望保持 ADB 可用，可先点「锁定有线 ADB」；当前版本对冷启动持久化的验证依赖具体车型固件，请在实车确认。
4. 涉及车机属性修改、重启等操作请自行评估风险，仅在你有权限调试的车辆上使用。

## 第三方组件说明

- `libs/*/libspake2.so` 为预编译原生库，仅用于无线调试配对 SPAKE2 计算。
- `src/org/lsposed/hiddenapibypass/` 基于 LSPosed HiddenApiBypass（Apache-2.0）。
- `src/io/github/muntashirakon/crypto/spake2/` 为对应 SPAKE2 JNI 的 Java 封装。

## License

[MIT](LICENSE)