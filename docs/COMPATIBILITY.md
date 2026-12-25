# 设备兼容矩阵（Compatibility Matrix）

> **诚实口径声明**：本表仅登记有真实设备或受控验证证据的记录，**编译通过 ≠ 全机型兼容，单箱可用 ≠ 多箱同步 / 静音 / 后台保活全通过**。详细未测缺口请先阅读 [docs/LIMITATIONS.md](LIMITATIONS.md)。

📣 **欢迎共建**：如果你手上有小米 / MiPlay 音箱或不同系统版本的 Android / iOS 发送端设备，无论测试结果是 **可用 ✅** 还是 **异常 ❌**，都欢迎点此提交实测反馈：

👉 **[提交你的设备兼容实测报告（GitHub 表单）](https://github.com/JasirVoriya/cozyting/issues/new)**

---

## 状态图例

| 标识 | 含义 |
| --- | --- |
| ✅ | 已有实测通过记录 |
| ⚠️ | 部分可用 / 存在已知限制（见备注） |
| ❌ | 实测失败或尚未解决 |
| ⏳ | 尚未实测 / 等待社区回报 |

---

## 一、接收端（音箱 / 电视 / MiPlay 设备）

> **官方妙播硬件能力 ≠ 本表实测**：哪些小米 / 小爱音箱型号本身支持 / 不支持 MiPlay（妙播），见独立汇总  
> **[MIPLAY_SPEAKERS.md](MIPLAY_SPEAKERS.md)**（按支持度排序，含官方产品图）。下表仅登记窝爱听侧有证据的实测结果。

| 接收端型号 / 代号 | 认证模式 | mDNS 发现 | 单箱投送 | 多箱并发 / 晚加入 | 备注与证据来源 |
| --- | --- | :---: | :---: | :---: | --- |
| **小米音箱 `L17A`** | Legacy / Auto | ✅ | ✅ | ⏳ | `0.9.4` MAR-AL00 真机 UI 静音投送验收通过（`streaming`、行内延迟显示、停止后 `inspect` 回读 `state=0`）；多箱双机真实音乐听感待补测 |
| **小爱音箱 Pro (`LX06`)** | Legacy / Safety | ✅ | ⚠️ | ❌ | 已知晚加入扩组 / 反向 RTSP 仍存在协议差异，见 [LX06_V8_POSTMORTEM.md](LX06_V8_POSTMORTEM.md)（**不宣称已修好**） |
| **Xiaomi Sound / Sound Pro** | Auto / Safety | ⏳ | ⏳ | ⏳ | 等待社区实测上报 |
| **小爱音箱 Art 系列** | Auto / Legacy | ⏳ | ⏳ | ⏳ | 等待社区实测上报（官方妙播适配状态未确认，见 [MIPLAY_SPEAKERS.md](MIPLAY_SPEAKERS.md)） |
| **小爱音箱 Play 系列**（Play / 增强版 / 2019 / Redmi Play） | — | ❌ | ❌ | ❌ | 官方不支持 MiPlay（硬件限制，不提供局域网妙播接收能力），详见 [MIPLAY_SPEAKERS.md](MIPLAY_SPEAKERS.md) |
| **小米电视（声明 MiPlay 能力）** | Auto | ✅ | ⏳ | ⏳ | 路由层已支持作为合法 MiPlay sink 勾选并展示协议徽标；实机音画/声道行为待社区回报 |

### 1.1 接收端支持边界：仅面向官方小米 MiPlay 硬件（不支持第三方逆向接收器软件）

- **明确边界**：窝爱听（CozyTing）的接收端仅面向**官方小米 MiPlay 硬件设备**（支持局域网妙播的小米 / 小爱音箱与小米电视等），**不支持也不承诺兼容第三方逆向实现的 MiPlay 接收器软件**（例如 `myplay`、`FusionPlay-Android` 等，见 Issue #81）。
- **协议与握手差异**：窝爱听 L1 Rust 发送端状态机按官方小米音箱固件行为建模（包括 `SafetyAuth` / `SafetyData` 加密控制帧序，以及 `Open` 后由接收端依次建立 RTSP、辅助通道与音频通道的反向连接预期）。第三方逆向接收器软件在 `SafetyAuth` 帧交互与反向辅助连接处理上与官方固件存在差异（即便能被 mDNS 发现，仍可能出现 `timeout: reverse auxiliary connection` 或控制帧校验失败/断流等问题），且其实现随各自版本独立演进。
- **核心稳定性考量**：在 L1 核心认证与会话状态机中为第三方接收器维护协议兼容分支，会增加官方小米硬件握手与重连逻辑的回归风险及长期维护成本，因此本项目不对此类软件接收端做协议分支适配。

---

## 二、发送端（Android / iOS 设备与系统版本）

> **Android 端**：最低要求 **Android 10（API 29）**，当前正式包构建 **`arm64-v8a`**（支持 16KB ELF 页对齐）。  
> **macOS 端**：最低要求 **macOS 14.2（Sonoma）**，基于原生 Core Audio Process Tap（`AudioHardwareCreateProcessTap` + `CATapDescription(.mutedWhenTapped)`）与 `AudioToolbox` 48 kHz 256 kbps AAC-LC 硬件编码，免虚拟声卡；M1–M9（`CozyTingShared` 三子库 + `apple/macOS` 菜单栏悬浮卡/三语/日志/更新器/DMG 打包脚本）均已通过离线编译与单测，真机 TCC 系统音频录制授权、五类音源 DRM 表现与实箱多机听感待人工交互验收后逐项更新。  
> **iOS 端**：L1 Rust C ABI（`ffi_c.rs` / `cozyting_core.h` / `build-ios-xcframework.sh`）与跨端共享设计规范 `design/` 已就绪，L2/L3 原生客户端（`ReplayKit` / `AudioToolbox` / `SwiftUI`）规划推进中。

| 设备型号 / 平台 | 系统 / ROM | 版本 / API | 冷启动与发现 | 投送实测 | 后台保活 / 备注 |
| --- | --- | :---: | :---: | :---: | --- |
| **华为 MAR-AL00 (Android)** | EMUI / HarmonyOS（Android 10） | API 29 | ✅ | ✅ | API 29 冷启动零权限弹窗、模糊降级与 `L17A` 静音投送已核验；`0.9.3`/`0.9.4` 已实测可投送；长时后台/多箱真实音乐待进一步验证 |
| **HUAWEI P40 Pro (`ELS-AN00`)** | HarmonyOS 4.2 / EMUI 14.2（Android 12） | API 31 | ✅ | ⚠️ | `0.9.14` 社区实测（#92）：Android 12 不支持 13+ 无感模式，走兼容模式（`AudioPlaybackCapture`）；实测酷我音乐（`cn.kuwo.player`）开启本机静音约 60–70s 后捕获输出可能静默跌为 `peak=0`（RTSP 链路正常），详见 [2.4](#24-厂商-rom-实机兼容注意事项与变通方案) |
| **Xiaomi / Redmi (Android)** | HyperOS / MIUI | API 31–36 | ⏳ | ⏳ | 需注意 HyperOS Greeze 后台冻结机制，电池优化入口不等于全机型永不杀后台 |
| **MEIZU 18 Pro (Android)** | Flyme 10.5（Android 13） | API 33 | ✅ | ⚠️ | `0.9.14` 社区实测（#66）：无感模式（`AudioPolicy` `ROUTE_FLAG_LOOP_BACK`）建连推流但持续 `peak=0` 静音，且 Flyme 易断开/轮换本机无线调试端口；**已验证变通：兼容模式（`AudioPlaybackCapture`）可正常出声**（`peak=32768`），详见 [2.4](#24-厂商-rom-实机兼容注意事项与变通方案) |
| **OnePlus / OPPO / realme (Android)** | ColorOS（含 ColorOS 17） | API 29–37（实测 API 37） | ✅ | ⚠️ | `0.9.14` 社区实测 `OnePlus 15T`（#111）与 `realme GT5 Pro`（#119）：持续稳定投送可达 53 分钟 0 断连；但 ColorOS 17 夜间/睡眠待机省电（含 `battery-exempt=false` 或跨日清理）可能静默回收后台进程、断网或闲置关闭无线调试，详见 [2.4](#24-厂商-rom-实机兼容注意事项与变通方案)（其余 ColorOS 版本/机型待补测） |
| **vivo / iQOO (Android)** | OriginOS（含 OriginOS 7） | API 29–37（实测 API 37） | ✅ | ⚠️ | `0.9.14` 社区实测 `vivo X200 Pro mini`（#106）与 `vivo X Fold6`（#107）：亮屏投送稳定（实测 3 箱 52 分钟 0 断连），但 OriginOS 7 / Android 17 在熄屏/后台下即使已开标准电池优化豁免仍会周期性强断后台 TCP（`os error 103`）或静默杀进程，详见 [2.4](#24-厂商-rom-实机兼容注意事项与变通方案)（其余 OriginOS 版本/机型待补测） |
| **Samsung / Pixel (Android)** | One UI / AOSP | API 29–36 | ⏳ | ⏳ | 等待社区实测上报（欢迎实测 Android 15/16 16KB 页设备） |
| **Mac (Apple Silicon / macOS)** | macOS Sonoma / Sequoia+ | macOS 14.2+ | ⏳ | ⏳ | `aarch64-apple-darwin` 静态库、`CozyTingAudioKit` 多格式 AAC 单测与 `ProcessTapAudioEngine` 离线编译通过；真机系统音频录制授权（TCC）与实箱投送待人工交互验收 |
| **iPhone / iPad (iOS / iPadOS)** | iOS / iPadOS | iOS 16+（规划） | ⏳ | ⏳ | L1 Rust C ABI / XCFramework 与 `design/` 规范已就绪，SwiftUI 客户端开发中 |

### 2.1 华为 / 鸿蒙找不到无线调试或 6 位配对码

- 窝爱听的**「无感模式（内置无线调试）」**依赖 **Android 13+（API 33+）** 的标准 AOSP 无线调试（6 位配对码配对）与 `com.android.shell` 音频路由特权，并非全机型必选项。
- 部分华为 / 荣耀（EMUI / HarmonyOS 2–4）设备底层仍基于 Android 10–12（API 29–31），或系统开发者选项未开放标准 AOSP 无线调试 6 位配对码入口，因此在系统设置里找不到「无线调试」或配对码属于**系统层能力差异**，并非 App 故障。
- **使用建议**：这类设备无需折腾无线调试，直接使用窝爱听默认的**「标准投屏模式」**（基于标准 `AudioPlaybackCapture`，最低支持 Android 10 / API 29）即可正常进行局域网单 App 音频投送。

### 2.2 华为纯血鸿蒙（HarmonyOS 5+ / NEXT）卓易通容器看不到音乐软件

- **容器隔离原因**：在华为纯血鸿蒙（HarmonyOS 5+ / NEXT）上通过**卓易通**等第三方 Android 兼容容器运行窝爱听时，Android 兼容容器与鸿蒙原生系统侧处于沙箱隔离状态。窝爱听依赖 Android 标准应用可见性查询（`ACTION_MAIN` / `CATEGORY_LAUNCHER`）以及按独立 UID 隔离的单 App 音频捕获（`AudioPlaybackCapture`），因此「常用音源与选择」列表仅能看到并捕获安装在**同一个兼容容器内**的 Android 应用，无法跨容器读取或捕获安装在鸿蒙原生系统侧的音乐软件。
- **可行变通方案**：
  1. 将需要投送的 **Android 版音乐软件**（如 Android 版网易云音乐、QQ 音乐、汽水音乐、Spotify、Apple Music 等）安装到**同一个卓易通容器**中，安装完成后重新打开窝爱听「常用音源与选择」页，即可在列表中看到该音乐软件并点击选中（也可点击右侧「`+ 常用`」加入常用音源名单）。
  2. 若容器内无法使用标准 AOSP 无线调试配对，建议前往 **设置 → 采集引擎** 优先尝试 **「兼容模式（旧机投屏）」** 进行局域网投送。
- **诚实测试边界**：本项目目前尚未在纯血鸿蒙真机与卓易通容器环境下完成端到端实机捕获与播控实测；容器内 `AudioPlaybackCapture` 的单 App 隔离、音频路由与后台保活表现取决于兼容容器底层虚拟化实现，不承诺全机型与全音源可用，欢迎社区实测后通过 Issue 回报结果。

### 2.3 Android 无感模式：Shizuku 与 Root 授权说明与测试边界

- **适用场景**：在 **设置 → 采集引擎 → 无感授权方式** 中，除默认零外部依赖的「无线调试」外，还支持选择 **Shizuku**（一次授权在重启前保持可用，适合手机开热点给音箱联网或频繁切换 Wi-Fi 的场景，兼容 ADB/Root 模式的 Shizuku 及 Sui）与 **Root**（通过标准 `su` 拉起内置采集 Helper，免开开发者选项与无线调试，兼容 Magisk / KernelSU / APatch；且仅在主动测试或发起投送时调用 `su`，不在启动期静默弹窗）。
- **系统版本要求**：三种授权方式共用同一套无感采集后端与 Fail-Closed 边界——**Android 13+（API 33+）** 支持单 App UID 隔离与真单 App 本机静音，**Android 11–12（API 30–32）** 仅支持显式全局媒体，**Android 10（API 29）** 仍沿用兼容模式。
- **诚实测试边界**：Shizuku（`UserService`）与 Root（`su` + `uid=0` `"root"` 归属上下文）通道目前已完成构建、R8 混淆与离线 JVM 单测验证，**尚未在已 Root / 安装 Shizuku 的真机上完成端到端实测**（不同 ROM 下 `AudioFlinger` 对 `uid=0` 归属策略及 Magisk/KernelSU/APatch 授权行为可能存在差异），欢迎已开启 Shizuku / Root 的社区用户实测后在 Issue #61 回报结果。

### 2.4 厂商 ROM 实机兼容注意事项与变通方案

以下条目均基于社区实机运行日志核验整理，如实标注当前已验证与未验证边界，不宣称未经真机验证的底层修复：

- **魅族 Flyme 10.5（`MEIZU 18 Pro` · Android 13 / API 33，Issue #66）**：
  - **实测现象**：无感模式（`AudioPolicy` `ROUTE_FLAG_LOOP_BACK`）可与音箱正常建连并推流，但采集峰值全程为 `peak=0` 全零静音；同时 Flyme 10.5 易在运行期间关闭或轮换本机无线调试服务端口。
  - **已验证变通与后续改善**：切至 **设置 → 采集引擎 → 兼容模式（`AudioPlaybackCapture`）** 可正常采集并出声（实机日志 `peak=32768`）。下一版本已补充连续 `peak=0` 静音诊断提示（PR #143）及 **Shizuku / Root** 无感授权方式（PR #126 / PR #144，待真机验证）；Flyme 底层 `ROUTE_FLAG_LOOP_BACK` 静音根因仍需真机进一步取证，当前不宣称已修复。
- **华为 HarmonyOS 4.2 / EMUI 14.2（`HUAWEI P40 Pro` · Android 12 / API 31，Issue #92）**：
  - **实测现象**：Android 12 不支持 Android 13+ 无感单 App 捕获，走兼容模式（`AudioPlaybackCapture`）。实机日志观察到播放酷我音乐（`cn.kuwo.player`）并开启本机静音时，约 60–70 秒后 `AudioPlaybackCapture` 输出可能静默跌为 `peak=0`（期间 RTSP/音箱链路保持正常）。
  - **建议变通排查**：① 临时关闭本机静音，改为 **「保留本机出声」** 并手动调低手机媒体音量（不静音）测试是否缓解；② 关闭音乐 App 内的 Hi-Res / 硬件直通（Offload）与音效增强；③ 为 **窝爱听** 与 **音乐 App** 同时关闭电池优化限制并在多任务界面锁定两者卡片；④ 换用其他音乐 App 交叉对比。
- **vivo OriginOS 7（`vivo X200 Pro mini` & `vivo X Fold6` · Android 17 / API 37，Issues #106、#107）**：
  - **实测现象**：亮屏投送链路稳定（日志实测连续投送 3 台音箱 52 分钟、0 次断连）；但在熄屏/后台下，即使已开启 Android 标准电池优化豁免（`battery-exempt=true`），OriginOS 7 / Android 17 仍可能周期性强断后台 TCP 连接（`os error 103`）或直接静默回收后台进程与无感采集 Helper。
  - **建议变通设置**：① 在系统设置中为 **窝爱听** 和 **音乐 App** 同时开启厂商级 **允许后台高耗电 / 无限制后台运行** 及 **熄屏/后台联网权限**；② 在多任务界面同时锁定两者卡片；③ 若无感采集 Helper 仍频繁被打断，可前往 **设置 → 采集引擎** 对比测试 **「兼容模式（旧机投屏）」**。
- **OnePlus / realme ColorOS 17（`OnePlus 15T` & `realme GT5 Pro` · Android 17 / API 37，Issues #111、#119）**：
  - **实测现象**：连续投送本身可稳定运行（日志实测最高连续 53 分钟、0 次断连）；但 ColorOS 17 的夜间/睡眠待机省电策略（例如未开电池豁免 `battery-exempt=false` 或跨日/凌晨清理）可能静默回收后台进程、断掉后台网络连接，或在闲置后关闭本机无线调试服务。
  - **建议变通设置**：① 在应用耗电管理中开启 **「允许完全后台行为」 / 不限制电池**，并在多任务界面锁定应用卡片；② 检查并关闭 **睡眠待机优化 / 夜间省电断网** 限制；③ 若 ColorOS 闲置反复关闭无线调试，升级至包含 **Shizuku / Root** 无感授权（PR #126 / PR #144）的下一版本后，可优先尝试切换 Shizuku 或 Root 授权（真机兼容边界见 [2.3](#23-android-无感模式shizuku-与-root-授权说明与测试边界)），高频后台断流时亦可对比测试兼容模式。

---

## 三、第三方音源 App 说明

### 3.1 Android 端
- 本项目基于 Android 标准 `AudioPlaybackCapture` API 实现**严格单 App UID 捕获**，不采用 Root 或系统级 Hook。
- 若第三方 App 在其清单中显式设置 `android:allowAudioPlaybackCapture="false"`，系统层会返回静音或拒绝捕获，本项目**不会尝试绕过**，也不承诺所有第三方 App 均可捕获。
- 在普通未 Root 权限下，Android 公开 API 不支持单独静音某一第三方 App 的本机输出，因此提供「全局媒体静音（默认）」与「保留本机出声」两种显式策略。

### 3.2 macOS 端（macOS 14.2+ Core Audio Process Tap）
- 基于原生 `AudioHardwareCreateProcessTap` + `CATapDescription(.mutedWhenTapped)` 实现**严格单 App 进程树隔离**（聚合主进程与 Chromium / Electron `Helper (Audio)` 子进程）与**真·单 App 本机静音**，免虚拟声卡，不绕过 FairPlay / Widevine DRM。
- 以下五类核心音源的真机捕获、单 App 静音与 DRM 表现按诚实边界逐项登记（自动化无人值守环境无法交互授予 macOS 系统音频录制 TCC 弹窗，且网易云音乐 / Spotify 未安装于当前构建机，均保持 `⏳` 待人工交互实测后更新）：

| 音源 App（macOS） | 单 App 进程树捕获 | 单 App 本机静音 | DRM / 边界说明 |
| --- | :---: | :---: | --- |
| **网易云音乐** | ⏳ | ⏳ | 待装机并完成 TCC 授权后实测（Electron/Chromium 子进程树聚合逻辑已实现） |
| **QQ 音乐** | ⏳ | ⏳ | 待完成 TCC 授权与实箱播放后实测 |
| **Spotify** | ⏳ | ⏳ | 待装机并完成 TCC 授权后实测（同步验证 AppleScript 元数据） |
| **Apple Music（Music.app）** | ⏳ | ⏳ | 受 FairPlay DRM 保护流可能返回静音缓冲（不绕过，待 TCC 授权后实测本地曲库与流媒体差异） |
| **Chrome / Safari 网页音频** | ⏳ | ⏳ | 待完成 TCC 授权后实测（普通 HTML5 音视频与 Widevine/FairPlay 受保护流将分别记录） |

---

## 四、如何快速采集只读设备信息？

如果你希望帮助适配一款新的小米音箱，可在同一局域网的电脑上使用 `cozyting-cli` 执行**只读查询**（仅发 `GET_*` 并以 TCP shutdown 退出，不会打断音箱当前状态）：

```bash
cozyting-cli discover
cozyting-cli inspect <音箱IP> --auth legacy
```

将脱敏后的输出附在 [设备兼容实测报告](https://github.com/JasirVoriya/cozyting/issues/new) 中即可。
