# 贴贴 / TieTie

[![Build](https://github.com/Youzix-Star/tietie/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/Youzix-Star/tietie/actions/workflows/build.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

> 两台 Android 手机贴一下，交换彼此的一段文字或一个文件。
>
> **NFC DATA TRANSFER · 无网络 · 无蓝牙 · 只靠碰一下**

TieTie lets two Android phones exchange a short piece of text (up to 16 KiB of
UTF-8) or a file (up to 512 MiB, sent in 32 KiB chunks per tap and resumed
automatically on the next tap) by tapping them back-to-back. The whole link is
built on Host Card Emulation (HCE) and NFC reader mode: no network, no
Bluetooth, no server. The UI is built with Kotlin, Jetpack Compose and Miuix
(OS4 glass style).

## 当前版本：v0.4.8

v0.4.8 修复启动画面图标异常：自适应图标前景图里残留了原图的不透明白底矩形，桌面因自适应背景同为白色看不出来，但启动第一屏（深色背景）会露出白色方块。现已将前景白底抠成透明，启动画面只显示角色本身，桌面图标保持不变。

v0.4.7 更换应用图标为蓝发猫耳角色（白底自适应图标），并补齐与「一中帮」一致的更新检测：启动时自动查询 GitHub 最新 Release，有新版本时弹窗展示更新说明，可直接打开 GitHub Release 页面；「关于 → 检查更新」也可以手动检查，并提示已是最新或检查失败。为查询 Release 元数据新增 `INTERNET` 权限，除此之外应用仍不联网。

v0.4.6 更换应用图标：白底黑色的两台手机对贴，中间是触碰点和两层信号波纹，替代原先容易被看成「暂停键」的两条竖胶囊；同时提供适配 Android 13 主题图标的单色版本。

v0.4.5 让接收端也能看到实时进度：以前 HCE 卡片方在贴贴时虽然已经写入分片，但界面状态只在 Activity 回到前台时刷新，所以只有发送端有进度条。现在 `Store` 在接收或推进文件分片后主动通知界面刷新，接收端每贴一次就会更新「正在接收」卡片的百分比与字节数，收完后立刻出现在「最近收到」。另外把钱包抢占 NFC 的失败弹窗改了：标题和说明改为直白的短句，只保留三条设置建议，不再按机型列长段路径。

v0.4.4 确认并说明真机日志里的 `6A82` / `NfcA+MifareClassic` 失败原因：对方手机的默认钱包、安全元件或系统门禁卡占用了 NFC 卡模拟，贴贴的 HCE 服务没有收到命令（对方日志里不会出现 `NfcCardService` 的 APDU 记录）。此版本会在首次遇到这两类失败时弹出原因与设置路径，状态栏保留「解决方法」入口和「NFC 设置」按钮；传输结束后读卡模式会延后 2 秒再释放，避免手机还贴在一起时被系统 NFC 抢走标签弹出系统选择框。启动日志还会列出设备上声明的 HCE 服务，便于确认是哪个钱包占用了路由。

v0.4.3 尝试通过前台动态注册 AID、设置 `setPreferredService` 与记录路由诊断来兼容 HyperOS：真机日志显示这些调用都成功（`preferredSet=true`、`dynamicAfter=F0544945544945`），但系统仍未把 AID 交给贴贴，最终确认需要对方关闭系统钱包/门禁卡对 NFC 卡模拟的占用，见下文「贴贴失败时」。

v0.4.2 修复贴卡后“读取失败，重贴一次”：Android 17（SDK 37）把
`IsoDep.getHiLayerResponse()` 标成了非空，但真机仍可能返回 null，日志里直接读取时被
Kotlin 空检查抛出 `NullPointerException`，传输还没开始就中断。现在 `historicalBytes` 与
`hiLayerResponse` 都改为容错读取，不会再因为诊断日志影响贴卡。

v0.4.1 修复启动闪退：v0.4.0 的启动环境日志在 `onCreate` 里直接读取系统
`Settings.Secure` 的 `nfc_payment_default_component`，Android 12 及以上会对普通应用抛
`SecurityException`，导致界面还没出来就崩溃。现在所有启动诊断项都做了容错读取，同时新增
全局未捕获异常处理，崩溃堆栈会同步写入日志，下次启动可在「关于 → 诊断日志」里查看。

v0.4.0 新增「诊断日志」：在「关于 → 诊断日志」里可以实时查看 NFC 读卡、HCE 应答、
每一步 APDU 收发、协议状态机、文件分片与落盘、发送进度确认等完整过程记录，支持复制、
分享日志文件和清空。日志保存在应用的 `files/logs/tietie.log`（超过 2 MiB 自动轮转为
`tietie.log.1`），只记录长度、ID、偏移、CRC 与 APDU 十六进制，不记录文字正文。
同时为 `SW=6A82`（读卡方选到其它卡或对方未启用贴贴 HCE）补充了更明确的提示。

v0.3.2 的页面切换改用 Miuix 官方导航 `NavDisplay` 的 `MiuixDefault` 转场（屏幕圆角裁剪、
遮罩与预测性返回），并恢复关于页的「主要贡献者」栏，目前只展示 Youzix_Star 与深度求索两位。
关于页保留 OS3 动态效果背景、Hero 滚动逐级淡出、开源许可列表和音符盒彩蛋。

v0.2.0 在 v0.1 的数据链路之上，做了三件事：

1. **Miuix OS4 glass 前端**：Kotlin + Jetpack Compose 重写整个界面，只使用 Miuix 的 OS4
   玻璃样式——`GlassTopAppBar`、`GlassSegmentedTabRow`、`GlassCard`、`GlassDialog`、
   `GlassFloatingActionButton`，配合动态背景与 `layerBackdrop` 采样。
2. **新增文件传输**：在原有 v1 链路上加一层 `TTE1` 应用信封，每次贴贴每个方向可携带
   一段文字或一个 32 KiB 文件分片，并附带接收进度确认。大文件多贴几次自动续传，
   丢片、乱序会被下一次确认自动修复。
3. **GitHub Actions 构建 release 包**：CI 跑单元测试并同时产出 release 与 debug APK；
   推送 `v*` tag 时自动发布 GitHub Release。

- 双方各自准备要传出的内容：一段文字（UTF-8，最多 16 KiB）或一个文件（最大 512 MiB，
  不能为空文件），一台点底部圆形「去贴」按钮，另一台保持页面在前台，两台背靠背贴紧。
- 一次贴贴完成一个往返：双方都能收到对方的内容。文件按每次 32 KiB 推进，
  贴一次传一片，双方自动确认进度。
- 没有账号、没有蓝牙、没有服务器；贴一下是传输数据的唯一信道。
- 权限只有 `NFC` 与 `INTERNET`；`INTERNET` 仅用于查询 GitHub Release 检查更新，传输本身不联网。
- 通过 GitHub Actions 构建，从 [Releases](https://github.com/Youzix-Star/tietie/releases)
  下载签名好的 APK。没有上架任何应用商店。

## 为什么是 HCE + reader mode

Android 从 9 开始弃用 Android Beam，从 10 开始彻底移除。系统不再提供 App 之间「碰一碰」传数据的公共接口，Nearby Share 也不是给第三方 App 用的点对点数据通道。

所以贴贴自己搭了一条公开 API 能做到的链路：

| 角色 | 做法 |
| --- | --- |
| 被动方（Card） | `HostApduService` 做 HCE，把手机模拟成一张 ISO-DEP 卡，等待读卡命令 |
| 主动方（Initiator） | `NfcAdapter.enableReaderMode()` 进入读卡模式，用 `IsoDep.transceive()` 发命令 |

卡片方在 `processCommandApdu()` 里应答，读卡方用 `transceive()` 驱动整个会话。一次会话里先推自己的数据、再取对方的数据，所以**同一次贴贴就能双向交换**，不用贴两次。APDU 格式、分块、CRC32、状态机以及 `TTE1` 应用信封见 [docs/protocol.md](docs/protocol.md)。

## 两台手机怎么用

1. 在 [Releases](https://github.com/Youzix-Star/tietie/releases) 下载最新的 `tietie-vX.Y.Z.apk`，两台手机都安装（需要允许「安装未知来源应用」）。可以顺手用 Release 里的 `.sha256` 校验文件。
2. 两台手机都打开贴贴，并确认系统里 **NFC 已打开**、屏幕已解锁。
3. 在顶部分段标签选择这次要传的类别：
   - **文字**：在「我要传出的内容」里写好想给对方的内容，最多 16 KiB，可以留空。
   - **文件**：点「选择文件」挑一个文件，最大 512 MiB。发送端显示已发送进度，接收端贴的时候同步显示「正在接收」进度。
4. 选其中一台，点底部 **「去贴」** 圆形按钮，它进入读卡等待（按钮变成「取消」）。
5. 另一台**不用点按钮**，保持贴贴页面在前台，它会作为 HCE 卡片被动应答。
6. 把两台手机**背靠背贴紧**，让两台手机的 NFC 天线区域对齐（多在机身背面中上部，不同机型位置不同；没反应就慢慢挪动找位置）。
7. 贴住片刻，直到点「去贴」的那台提示结果。另一台也会同时收到。

传文件时每次贴贴每个方向只传 32 KiB（文字则是整段一次传完）：

- 如果自己或对方还有文件没传完，状态栏会提示「再贴一次继续」。移开、再贴一次即可，
  不需要重新选择文件，进度会自动接上。
- 收到的文件保存在本机应用私有目录，完成后出现在「最近收到」里，可以点「打开」
  或「分享」。
- 如果失败或超时：移开、重新贴；等待中可点「取消」退出。锁屏、把 App 切到后台、
  关闭 NFC 都会导致失败。

### 贴贴失败时（`6A82` / 只暴露门禁卡）

如果点「去贴」后出现「对方钱包抢了 NFC（6A82）」或「对方手机在模拟门禁卡」，说明对方手机的钱包、门禁卡或安全元件占用了 NFC，贴贴的 HCE 服务没有拿到请求。让对方手机改一下钱包再贴：

- **钱包**：取消门禁卡、公交卡的默认卡，或直接停用它。
- **系统 NFC**：默认为「钱包」的，改成「使用 HCE 钱包」；「触碰付款」里把默认应用切到钱包之外。
- **快速分享**：设置 → Google → 快速分享，关掉「轻触分享」。

澎湃和 ColorOS 的叫法略有不同，页面上的弹窗和状态栏「解决方法」都能再看一遍，按钮可以直接跳到 NFC 设置。

## 功能与限制

**现在能做的**

- 一次贴贴双向交换 ≤ 16 KiB 的 UTF-8 文本。
- 文件传输：单文件最大 512 MiB，按 32 KiB 分片、多贴续传；收到文件可打开 / 分享。
- 兼容 v0.1 旧版纯文本对端：旧版发来的原始 UTF-8 文本会按文字消息接收。
- 界面为 Miuix OS4 glass 风格：玻璃顶栏、分段标签、玻璃卡片、玻璃对话框与圆形玻璃主按钮，
  跟随系统深浅色；在支持 RenderEffect 的设备上启用模糊 / 折射效果。
- 关于页沿用「一中帮」的设计：OS3 动态效果背景、Hero 滚动逐级淡出、主要贡献者墙（Youzix_Star
  与深度求索）、开源许可列表；点击音符盒有音符粒子彩蛋，连点三下触发角色跳舞配乐。
- 诊断日志：关于页 →「诊断日志」，实时查看 NFC 读卡与 HCE 应答、APDU 十六进制、
  协议状态变化、文件分片读写与发送进度，可一键复制、分享日志文件或清空。
- 传输不需要网络、蓝牙或服务器；应用只申请 `NFC` 和检查更新用的 `INTERNET` 权限，更新检查只读取 GitHub Release 信息，下载通过浏览器打开 GitHub Release 页面完成。
- 本地保存最近收到的内容（最多 20 条），可清空；清空会同时删除收到的文件和接收进度。
- 所有构建（debug 与 release）共用同一把公开签名，CI 新产物可直接覆盖升级。

**现在还做不到 / 已知限制**

- 仅 Android 13（API 33）及以上；需要 NFC 且支持 HCE。iPhone 目前既不能安装，也不能作为卡片方。
- 两台手机都必须解锁、NFC 打开、贴贴 App 在前台；没有后台自动接收。
- 明文传输，**没有加密、没有身份认证、没有签名**；只适合面对面、可信的场景。
- 文件只在双方都回到前台并再次贴贴时才会继续；中断的接收会保留未完成分片，直到完成或清空记录。
- 历史记录保存在应用私有的 SharedPreferences 里，不加密，上限 20 条；收到的文件保存在应用私有
  `files/received/` 目录，不加密。
- 不同厂商对 HCE、reader mode、省电与后台策略的处理有差异，NFC 天线位置和感应距离也不同；当前版本
  **尚未做多机型真机兼容性验证**，欢迎反馈实测结果。
- 签名密钥是公开提交在仓库里的调试级密钥，不是正式发布密钥。

## 架构

```
手机 A（点「去贴」）                              手机 B（保持页面）
MainActivity（Compose + Miuix）                    MainActivity + Store
  └─ NFC reader mode ── IsoDep.transceive ──▶  NfcCardService（HostApduService）
       Initiator ── APDU 命令 ────────────────▶      CardSession
       ◄───────── APDU 应答 + SW ───────────────────┘
  BeginOutgoingSession → TTE1 信封                  BeginOutgoingSession → TTE1 信封
Store（SharedPreferences + FileAssembler）        Store（SharedPreferences + FileAssembler）
```

| 路径 | 作用 |
| --- | --- |
| [`app/src/main/java/.../protocol/`](app/src/main/java/io/github/youzixstar/tietie/protocol) | 纯 Kotlin 协议核心：APDU 编解码、分块与 CRC32、卡片状态机、读卡流程、`TTE1` 信封、文件组装与文件名清洗；不依赖 Android，可在 JVM 上单测 |
| [`app/src/main/java/.../ui/TieTieScreen.kt`](app/src/main/java/io/github/youzixstar/tietie/ui/TieTieScreen.kt) | Compose + Miuix OS4 glass 界面：玻璃顶栏 / 分段标签 / 卡片 / 对话框 / 圆形主按钮 |
| [`app/src/main/java/.../ui/TieTieTheme.kt`](app/src/main/java/io/github/youzixstar/tietie/ui/TieTieTheme.kt) | Miuix 主题（Monet 动态取色，跟随系统深浅色） |
| [`app/src/main/java/.../ui/AboutScreen.kt`](app/src/main/java/io/github/youzixstar/tietie/ui/AboutScreen.kt) | 关于页：OS3 动态效果背景、Hero、信息卡片、开源许可入口与彩蛋宿主 |
| [`app/src/main/java/.../ui/ContributorWall.kt`](app/src/main/java/io/github/youzixstar/tietie/ui/ContributorWall.kt) | 蜂窝贡献者墙：拖拽、双指缩放、惯性回弹与点按详情（改编自 Duck-Detector，Apache-2.0） |
| [`app/src/main/java/.../ui/LicenseScreen.kt`](app/src/main/java/io/github/youzixstar/tietie/ui/LicenseScreen.kt) | 开源许可页（aboutLibraries 自动收集依赖与许可证全文） |
| [`app/src/main/java/.../ui/LogScreen.kt`](app/src/main/java/io/github/youzixstar/tietie/ui/LogScreen.kt) | 诊断日志页：实时查看、复制、分享与清空日志 |
| [`app/src/main/java/.../Logs.kt`](app/src/main/java/io/github/youzixstar/tietie/Logs.kt) | 诊断日志器：文件轮转、内存尾部缓存与 `TTE1` 信封摘要 |
| [`app/src/main/java/.../ui/egg/`](app/src/main/java/io/github/youzixstar/tietie/ui/egg) | 音符盒彩蛋：果冻曲线、Minecraft 音符粒子与角色跳舞配乐 |
| [`app/src/main/java/.../MainActivity.kt`](app/src/main/java/io/github/youzixstar/tietie/MainActivity.kt) | 界面状态、NFC reader mode、文件选择、打开 / 分享收到文件 |
| [`app/src/main/java/.../NfcCardService.kt`](app/src/main/java/io/github/youzixstar/tietie/NfcCardService.kt) | HCE 服务：`HostApduService` 驱动 `CardSession` |
| [`app/src/main/java/.../Store.kt`](app/src/main/java/io/github/youzixstar/tietie/Store.kt) | 出站内容、收到历史、文件发送进度与 `TTE1` 收发 |
| [`app/src/main/java/.../protocol/FileAssembler.kt`](app/src/main/java/io/github/youzixstar/tietie/protocol/FileAssembler.kt) | 接收文件的暂存、续传、校验与完成落盘 |
| [`app/src/main/java/.../protocol/TransferEnvelope.kt`](app/src/main/java/io/github/youzixstar/tietie/protocol/TransferEnvelope.kt) | `TTE1` 应用信封编解码（None / Text / FileChunk + Ack） |
| [`app/src/main/AndroidManifest.xml`](app/src/main/AndroidManifest.xml) | 权限 `NFC` 与 `INTERNET`（仅检查更新）；声明 HCE 服务、AID 与 `FileProvider` |
| [`docs/protocol.md`](docs/protocol.md) | TieTie Link v1 协议与 `TTE1` 应用信封说明 |

协议要点（细节以协议文档为准）：

- 链路层：AID `F0544945544945`；读卡方与卡片方通过 `SELECT → BEGIN → DATA* → END → PULL* → BYE` 完成一次交换；payload 按 240 字节分块，每方向独立 CRC32，单方向上限 65535 字节。
- 应用层：每个方向的 payload 是一个 `TTE1` 信封（`magic + kind + version + ack + body`），承载文字、文件分片或空负载，并附带对对方文件传输的确认偏移。收到确认时回退发送进度，送达后推进一个分片，从而支持多贴续传与丢片自愈。

## 构建与发布

**这个仓库只通过 GitHub Actions 构建。** 仓库不提交 APK，也不要求本地安装 Android SDK；所有分发用的 APK 都由 CI 从源码生成。

### 流水线

[`.github/workflows/build.yml`](.github/workflows/build.yml) 在以下情况触发：push 到 `main`、推送 `v*` tag、pull request、手动 `workflow_dispatch`。

`build` job 做这些事：

1. 安装 Temurin JDK 21、Android SDK（platform 37.2、build-tools 37.0.0）。
2. 运行 `./gradlew testDebugUnitTest assembleRelease assembleDebug --no-daemon --stacktrace`。
3. 上传 release APK（`app/build/outputs/apk/release/app-release.apk` → artifact `tietie-release`）与 debug APK（`tietie-debug`），各保留 14 天。

JVM 单测用假传输把 `Initiator` 与 `CardSession` 回环起来，覆盖协议编解码、状态机、异常路径，
以及 `TTE1` 信封、文件分片组装、文件名清洗等纯 JVM 逻辑；**NFC 射频行为无法在 CI 里验证**，只能在两台真机上测。

工具链：

| 项目 | 版本 |
| --- | --- |
| 语言 | Kotlin 2.5.0 |
| UI | Jetpack Compose + Miuix 0.9.5-rc06（OS4 glass） |
| Android Gradle Plugin | 9.5.3 |
| Gradle | 9.9.4（wrapper 已入库，含 `gradle-wrapper.jar`） |
| JDK | 21（CI 使用 Temurin 21） |
| compileSdk / targetSdk | 37（`minorApiLevel = 2`） / 37 |
| minSdk | 33（Android 13，Miuix 玻璃效果要求） |
| build-tools | 37.0.0 |
| 单元测试 | JUnit 4.13.2（仅 `testImplementation`） |

### 查看构建产物

打开 [Actions](https://github.com/Youzix-Star/tietie/actions) → 选择某次 `Build` 运行 → 页面底部 **Artifacts** → 下载 `tietie-release` 或 `tietie-debug`。PR 也可以看产物；PR 的 token 是只读的，来自 fork 的 PR 拿不到仓库写权限，也不会触发发布。

### 发版（打 tag → Release）

1. 把 [`app/build.gradle.kts`](app/build.gradle.kts) 里的 `versionName` 改成要发布的版本（例如 `0.4.7` → `0.4.8`，同时把 `versionCode` 加一），提交到 `main`。
2. 打 tag 并推送：

   ```bash
   git tag -a v0.4.8 -m "贴贴 v0.4.8"
   git push origin v0.4.8
   ```

3. 推送 `v*` tag 会触发 `Build` 工作流：`build` 通过后，`release` job 下载 `tietie-release` artifact，把它重命名为 `tietie-<tag>.apk`，生成 `tietie-<tag>.apk.sha256`，再用 `gh release create` 生成带自动发行说明的 Release。
4. 在 [Releases](https://github.com/Youzix-Star/tietie/releases) 查看。对同一个 tag 重跑工作流会覆盖已有 Release 的两个附件，不会重建 Release。

`release` job 只在 `refs/tags/v*` 上运行，并且单独申请 `contents: write`；工作流默认权限是 `contents: read`。

### 固定签名密钥（公开，不是秘密）

[`keystore/tietie-debug.jks`](keystore/tietie-debug.jks) 是**故意提交进仓库的公开签名密钥**（alias `tietie`，密码 `tietie`，RSA 2048，有效期约 100 年）。debug 与 release 构建都用它签名，所以每次 CI 产出的 APK 使用同一张证书，新构建可以直接覆盖安装旧版本；如果每次随机生成 key，升级就得先卸载。

它**不是**用于正式身份发布的密钥：文件和密码都在公开仓库里，任何人都能拿它签 APK。请不要把它当作身份凭据，也不要用它签名需要身份保证的产物。将来如果需要正式签名，应在仓库之外生成密钥，通过 GitHub Secrets / 受保护环境注入。更多说明见 [`keystore/README.md`](keystore/README.md)。

## 安全说明

- **只传你愿意给对方看的内容。** 传输是明文、无认证的：任何把手机贴上来、发对 APDU 的设备都能读走卡片方当前要发出的内容（文字或当前这一个文件分片），读卡方也会把内容交给对方。不要传密码、验证码、私钥、证件或任何敏感信息。
- NFC 的距离短并不等于安全；它不能替代加密和身份校验。
- 贴贴不申请网络权限、不包含联网代码；收到的文字存在应用私有 SharedPreferences，收到的文件存在应用私有目录，均不加密，可在界面里清空。
- 固定签名密钥是公开的，任何人都能签出同包名的 APK。请只从本仓库的 [Releases](https://github.com/Youzix-Star/tietie/releases) 下载，并用随附的 `.sha256` 校验后再安装；不要安装来源不明的安装包。
- 当前版本不提供任何抗重放、防篡改或隐私保护承诺；这些是后续工作方向，不是已实现的功能。

## 路线图：贴贴网

v0.1 铺了物理链路，v0.2 加了文件传输与 Miuix OS4 前端。接下来想在这条「碰一下」的链路上做 **贴贴网**——每个人带着自己的动态，在人与人相遇时交换、转发，让信息沿着贴贴关系一跳一跳地传下去。以下都还是规划，当前代码不包含：

- **动态 gossip**：每台手机维护自己的动态与见过的名片，贴一下时交换并合并。
- **传递路径**：记录信息从哪里来、经过谁，支持多跳传播与去重。
- **中继**：让暂时不直接相遇的人，通过中间人的手机接力传递。
- 配套的签名 / 会话密钥、更大 payload 的传输优化等，待数据链路稳定后再考虑。

## 验证状态

- 自动化：CI 每次构建都会编译 release / debug APK 并运行 JVM 单元测试（`testDebugUnitTest`）。
- 未验证：真机 NFC 行为、不同厂商与机型的兼容性、感应距离与传输耗时、真实设备上的文件打开 / 分享路径。项目目前没有声称经过多机型实测；如果你在两台手机上试过，欢迎在 [Issues](https://github.com/Youzix-Star/tietie/issues) 反馈机型、系统版本和结果。

## 参与

- 问题与建议：[Issues](https://github.com/Youzix-Star/tietie/issues)
- 只接受通过 GitHub Actions 构建的产物；请不要在 PR 里提交 APK 或签名密钥。

## License

[MIT](LICENSE) © 2026 Youzix-Star

关于页的贡献者墙改编自 [eltavine/Duck-Detector-Refactoring](https://github.com/eltavine/Duck-Detector-Refactoring)（Apache-2.0），动态效果背景移植自 [compose-miuix-ui](https://github.com/compose-miuix-ui/miuix)（Apache-2.0）；音符盒彩蛋的果冻曲线移植自 [jiaotan798/friendswine](https://github.com/jiaotan798/friendswine)（已获作者授权用于本彩蛋）。
