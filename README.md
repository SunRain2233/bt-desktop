# bt-desktop

**日产 NTDA3 车机蓝牙歌词桌面** —— 2019 款日产轩逸智联款（Sylphy）车机，HSAE NTDA3 平台，Android 4.4.3 / API 19 / 1280×672。

Bluetooth lyric desktop for the 2019 Nissan Sylphy head unit (HSAE NTDA3 platform, Android 4.4.3).

纯原生 Java，零第三方依赖（不使用 AndroidX / support 库），只有一个 Activity 加一个前台服务。

> 这是个人业余项目，只在一台自己的车上验证过，不是通用的 Android 桌面。

> **AI 声明**：本项目的代码（Java 源码、构建脚本、文档）由 AI 大语言模型生成，作者负责提出需求、提供实车日志、在车上测试并验收。代码没有经过人工逐行编写和评审，使用或二次开发前请留意这一点。

## 功能

- **蓝牙歌词舞台**：从车机蓝牙音乐服务读取当前句，大字显示当前句、上面三行历史、下面两句预告
- **在线完整歌词**：按 歌手 + 歌名 搜索酷狗 LRC，搜不到时退回网易云；拿到整首歌词后用当前进度定位行号，显示下一句 / 下下句预告
  - 在线歌词默认关闭，需要到设置里打开（公开发行版不主动联网）
  - 歌词匹配按时间窗口消歧，同一句在前半首/后半首各出现一次时不会串台
- **悬浮窗歌词**：可拖动、可锁定、可调字号/透明度/对齐/历史条数（需要悬浮窗权限）
- **进度光条**：跟随车机上报的真实播放位置（`A2DP_PLAYBACKPOS` 广播），没有位置数据时按 时长 + 已流逝时间 推算
- **应用抽屉**：3×4 分页网格，跟手滑动翻页、长按隐藏应用、支持「常规 / 系统组件」两种列表
- **底部播控**：上一曲 / 播放暂停 / 下一曲，状态跟随手机端的播放/暂停实时同步
- **歌词滚动动效**：整行推进时上滚 + 当前句放大，可在设置中关闭
- **主题与外观**：歌词字号 52~92sp、五种高亮配色、左对齐/居中、历史行数、预告行数、夜间压暗
- **诊断日志**：写在 `Android/data/com.btprobe.desktop/files/btprobe/`，文件数 / 总大小都有上限（12 个 / 4MB）

## 截图

第一张为实机运行页面，第二三张为平板安装后的功能展示截图。

<img width="4080" height="3060" alt="1798122753464" src="https://github.com/user-attachments/assets/08fe4783-8402-487e-8082-1bf75851657f" />
<img width="3008" height="1880" alt="Screenshot_2026-12-24-22-36-41-942_com btprobe desktop" src="https://github.com/user-attachments/assets/a76e1cab-41f2-4f27-aee7-a3eeff696622" />
<img width="3008" height="1880" alt="Screenshot_2026-12-24-22-36-44-522_com btprobe desktop" src="https://github.com/user-attachments/assets/9e9012c0-6d0b-4a0a-8a2a-d81a2e837d7b" />

## 兼容性

| 项 | 说明 |
|---|---|
| 设备 | 2019 款日产轩逸智联款（NTDA3_BOARD_S02 / NTDA3_P350），HSAE 车机 |
| 系统 | Android 4.4.3（API 19） |
| 分辨率 | 1280×672，密度 1.0 |
| 依赖 | `minSdkVersion 19`、`targetSdkVersion 19`，纯 Java 7 |
| 其他设备 | 未测试 |

应用通过反射调用车机自带的 HSAE 自动 SDK（`com.hsae.autosdk.*`）和 AnwSDK 服务（`com.anwsdk.service.*`），
**这些厂商 SDK 不包含在本仓库中**。换一辆车 / 换一套车机，这些接口不一定存在。

## 安装

1. 到 [Releases](../../releases) 下载最新 APK，用 U 盘拷到车机或 `adb install -r`
2. 首次启动后按提示授予**悬浮窗权限**（只有用悬浮窗歌词时才需要）
3. 可选：在系统设置里把本应用设为默认桌面

APK 使用 v1（JAR）签名 —— Android 4.4 只认这个方案。

## 权限

| 权限 | 用途 |
|---|---|
| `SYSTEM_ALERT_WINDOW` | 悬浮窗歌词 |
| `FOREGROUND_SERVICE` | 前台服务，保活蓝牙歌词监听 |
| `WAKE_LOCK` | 保持蓝牙监听不中断 |
| `INTERNET` / `ACCESS_NETWORK_STATE` | 在线歌词搜索（仅在设置中开启后） |
| `BLUETOOTH` / `BLUETOOTH_ADMIN` | 读取蓝牙音乐状态 |
| `WRITE_EXTERNAL_STORAGE` | 导出日志 / 调试 |

不收集、不上传任何个人信息；唯一的网络请求是歌词搜索。

## 从源码构建

需要：

- **JDK 8~15**（推荐 JDK 11，AGP 4.2.2 不支持 16+）
- **Android SDK**：Platform 30、Build-Tools 30.0.3
- **Gradle 6.7.1**（AGP 4.2.2 的配套版本）
- 系统里没有 `gradlew`，用本机 Gradle 或按下面「一键脚本」方式

### 方式 A：一键脚本（Windows）

```cmd
scripts\build.cmd
```

脚本会在 `..\_tools\` 找便携 JDK / SDK / Gradle，找不到就读环境变量。
工具链缺失时可以运行 `scripts\setup-toolchain.ps1` 自动下载（JDK 11 + SDK + Gradle 6.7.1）。

### 方式 B：手动

```bat
gradle --no-daemon --console=plain assembleRelease
```

产物：`app/build/outputs/apk/release/bt-desktop-<version>-release.apk`。

### 签名

仓库**不包含**签名密钥。需要自己在项目根目录放一个 keystore，然后任选一种方式提供密码：

- 环境变量：`BT_KEYSTORE_FILE`、`BT_KEYSTORE_PASSWORD`、`BT_KEY_ALIAS`、`BT_KEY_PASSWORD`
- 或 `local.properties`（已加入 `.gitignore`）：

```properties
BT_KEYSTORE_FILE=keystore/release.jks
BT_KEYSTORE_PASSWORD=你的密码
BT_KEY_ALIAS=btprobe
BT_KEY_PASSWORD=你的密码
```

没有 keystore 时 release 构建不会签名。生成自己的 keystore：

```bat
scripts\gen-keystore.bat
```

## 已知限制

- 只在一台 2019 款日产车机上实测过，其他车型/系统未验证
- 在线歌词来自酷狗 / 网易云的非官方接口，随时可能失效
- 车机不上报播放位置时，进度条只能按「总时长 + 已流逝时间」估算；中途启动桌面会从 0 开始
- 悬浮窗窗口强制软件渲染（`WindowManager` 窗口不继承 Activity 的硬件加速，加硬件加速标志有挂载失败风险）
- 歌词滚动动效在个别超长句上可能和上下行短暂重叠

## 致谢

- 蓝牙音乐接口、播放状态广播、播放位置广播的行为通过观察车机自带 `BluetoothMusic` 应用和 `autosdk.jar` 得出
- 车机平台：东风日产 / HSAE

## 免责声明

- 本项目是**非官方**社区作品，与东风日产、HSAE 及其关联公司没有任何关系
- 仓库内**不包含**任何厂商 SDK、ROM、固件或从原厂 APK 提取的文件
- 仅用于个人学习与研究，按「现状」提供，不提供任何担保
- 因安装或使用本软件造成的任何车辆功能异常、数据丢失或损失由使用者自行承担
- 请勿在驾驶过程中操作或调试

## 许可证

[MIT](LICENSE)
