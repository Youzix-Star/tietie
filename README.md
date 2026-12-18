# 贴贴 / TieTie

[![Build](https://github.com/Youzix-Star/tietie/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/Youzix-Star/tietie/actions/workflows/build.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

> 两台 Android 手机贴一下，交换彼此的一段文字。
>
> **NFC DATA TRANSFER · 无网络 · 无蓝牙 · 只靠碰一下**

TieTie lets two Android phones exchange a short piece of text (up to 16 KiB of
UTF-8) by tapping them back-to-back. The whole link is built on Host Card
Emulation (HCE) and NFC reader mode: no network, no Bluetooth, no server. This
is v0.1 — the data link only.

## 当前版本：v0.1，只做数据链路

v0.1 只做一件事：**两台手机在同一次贴贴里，双向交换各自的一段文本**。

- 双方各自准备一段文本（UTF-8，最多 16 KiB），一台点「去贴」，另一台保持页面在前台，两台背靠背贴紧。
- 一次贴贴内完成一个往返：双方都能收到对方的那段文本。
- 没有账号、没有联网、没有蓝牙、没有服务器；贴一下是唯一信道。
- 只提供 debug 构建，从 [Releases](https://github.com/Youzix-Star/tietie/releases) 下载。没有上架任何应用商店。

v0.1 **不是**「贴贴网」的完成形态，只是它的数据链路基础。真正的「贴贴网」——沿人与人之间的贴贴关系传递信息——还在路线图里，当前代码不包含。

## 为什么是 HCE + reader mode

Android 从 9 开始弃用 Android Beam，从 10 开始彻底移除。系统不再提供 App 之间「碰一碰」传数据的公共接口，Nearby Share 也不是给第三方 App 用的点对点数据通道。

所以贴贴自己搭了一条公开 API 能做到的链路：

| 角色 | 做法 |
| --- | --- |
| 被动方（Card） | `HostApduService` 做 HCE，把手机模拟成一张 ISO-DEP 卡，等待读卡命令 |
| 主动方（Initiator） | `NfcAdapter.enableReaderMode()` 进入读卡模式，用 `IsoDep.transceive()` 发命令 |

卡片方在 `processCommandApdu()` 里应答，读卡方用 `transceive()` 驱动整个会话。一次会话里先推自己的数据、再取对方的数据，所以**同一次贴贴就能双向交换**，不用贴两次。APDU 格式、分块、CRC32 与状态机见 [docs/protocol.md](docs/protocol.md)。

## 两台手机怎么用

1. 在 [Releases](https://github.com/Youzix-Star/tietie/releases) 下载最新的 `tietie-vX.Y.Z.apk`，两台手机都安装（需要允许「安装未知来源应用」）。可以顺手用 Release 里的 `.sha256` 校验文件。
2. 两台手机都打开贴贴，并确认系统里 **NFC 已打开**、屏幕已解锁。
3. 各自在「我要传出的文字」文本框里写好想给对方的内容。内容可以留空——留空也会完成一次交换。
4. 选其中一台，点 **「去贴」**，它进入读卡等待（按钮变成「取消」）。
5. 另一台**不用点按钮**，保持贴贴页面在前台，它会作为 HCE 卡片被动应答。
6. 把两台手机**背靠背贴紧**，让两台手机的 NFC 天线区域对齐（多在机身背面中上部，不同机型位置不同；没反应就慢慢挪动找位置）。
7. 贴住片刻，直到点「去贴」的那台提示「交换成功 · 收到 N 字节」。另一台也会同时收到。双方收到内容会出现在「最近收到」和历史记录里。

如果失败或超时：移开、重新贴；等待中可点「取消」退出。锁屏、把 App 切到后台、关闭 NFC 都会导致失败。

## 功能与限制

**现在能做的**

- 一次贴贴双向交换 ≤ 16 KiB 的 UTF-8 文本。
- 不需要网络、蓝牙或服务器；安装包不申请 `INTERNET` 权限。
- 本地保存最近收到的内容（最多 20 条），可清空。
- 深色极简界面；所有构建共用同一把 debug 签名，CI 新产物可直接覆盖升级。

**现在还做不到 / 已知限制**

- 仅 Android 8.0（API 26）及以上；需要 NFC 且支持 HCE。iPhone 目前既不能安装，也不能作为卡片方。
- 两台手机都必须解锁、NFC 打开、贴贴 App 在前台；没有后台自动接收。
- 明文传输，**没有加密、没有身份认证、没有签名**；只适合面对面、可信的场景。
- 只传文本，不传文件、图片或链接预览；单次上限 16 KiB。
- 历史记录保存在应用私有的 SharedPreferences 里，不加密，上限 20 条。
- 不同厂商对 HCE、reader mode、省电与后台策略的处理有差异，NFC 天线位置和感应距离也不同；当前版本**尚未做多机型真机兼容性验证**，欢迎反馈实测结果。
- 目前只有 debug 构建，没有正式发布签名，也没有上架计划。

## 架构

```
手机 A（点「去贴」）                              手机 B（保持页面）
MainActivity                                      MainActivity + Store
  └─ NFC reader mode ── IsoDep.transceive ──▶  NfcCardService（HostApduService）
       Initiator ── APDU 命令 ────────────────▶      CardSession
       ◄───────── APDU 应答 + SW ───────────────────┘
Store（SharedPreferences）                        Store（SharedPreferences）
```

| 路径 | 作用 |
| --- | --- |
| [`app/src/main/java/.../protocol/`](app/src/main/java/io/github/youzixstar/tietie/protocol) | 纯 Java 协议核心：APDU 编解码、分块与 CRC32、卡片状态机、读卡流程；不依赖 Android，可在 JVM 上单测 |
| [`app/src/main/java/.../MainActivity.java`](app/src/main/java/io/github/youzixstar/tietie/MainActivity.java) | 深色界面、文本框、历史列表；NFC reader mode 与 `Initiator` 的驱动 |
| [`app/src/main/java/.../NfcCardService.java`](app/src/main/java/io/github/youzixstar/tietie/NfcCardService.java) | HCE 服务：`HostApduService` 驱动 `CardSession` |
| [`app/src/main/java/.../Store.java`](app/src/main/java/io/github/youzixstar/tietie/Store.java) | 出站文本与收到历史的本地持久化 |
| [`app/src/main/AndroidManifest.xml`](app/src/main/AndroidManifest.xml) | 唯一权限 `NFC`；声明 HCE 服务与 AID |
| [`docs/protocol.md`](docs/protocol.md) | TieTie Link v1 协议：AID、APDU、状态机、分块与校验 |

协议要点（细节以协议文档为准）：AID `F0544945544945`；读卡方与卡片方通过 `SELECT → BEGIN → DATA* → END → PULL* → BYE` 完成一次交换；payload 按 240 字节分块，每方向独立 CRC32；任一环节出错或中途断开，本次会话作废，重新贴即可。

## 构建与发布

**这个仓库只通过 GitHub Actions 构建。** 仓库不提交 APK，也不要求本地安装 Android SDK；所有分发用的 APK 都由 CI 从源码生成。

### 流水线

[`.github/workflows/build.yml`](.github/workflows/build.yml) 在以下情况触发：push 到 `main`、推送 `v*` tag、pull request、手动 `workflow_dispatch`。

`build` job 做这些事：

1. 安装 Temurin JDK 17 和 Android SDK（platform 35、build-tools 35.0.0）。
2. 运行 `./gradlew testDebugUnitTest assembleDebug --no-daemon --stacktrace`。
3. 把 `app/build/outputs/apk/debug/app-debug.apk` 作为 artifact `tietie-debug` 上传（保留 14 天）。

JVM 单测用假传输把 `Initiator` 与 `CardSession` 回环起来，覆盖协议编解码、状态机与异常路径；**NFC 射频行为无法在 CI 里验证**，只能在两台真机上测。

工具链：

| 项目 | 版本 |
| --- | --- |
| Android Gradle Plugin | 8.9.3 |
| Gradle | 8.11.1（wrapper 已入库，含 `gradle-wrapper.jar`） |
| JDK | 17（CI 使用 Temurin） |
| compileSdk / targetSdk | 35 / 35 |
| minSdk | 26（Android 8.0） |
| build-tools | 35.0.0 |
| 运行依赖 | 无（仅 Android framework，无 AndroidX、无第三方库） |
| 单元测试 | JUnit 4.13.2（仅 `testImplementation`） |

### 查看构建产物

打开 [Actions](https://github.com/Youzix-Star/tietie/actions) → 选择某次 `Build` 运行 → 页面底部 **Artifacts** → 下载 `tietie-debug`。PR 也可以看产物；PR 的 token 是只读的，来自 fork 的 PR 拿不到仓库写权限，也不会触发发布。

### 发版（打 tag → Release）

1. 把 [`app/build.gradle`](app/build.gradle) 里的 `versionName` 改成要发布的版本（例如 `0.1.0` → `0.2.0`），提交到 `main`。
2. 打 tag 并推送：

   ```bash
   git tag -a v0.1.0 -m "贴贴 v0.1.0"
   git push origin v0.1.0
   ```

3. 推送 `v*` tag 会触发 `Build` 工作流：`build` 通过后，`release` job 下载 `tietie-debug` artifact，把 APK 重命名为 `tietie-<tag>.apk`，生成 `tietie-<tag>.apk.sha256`，再用 `gh release create` 生成带自动发行说明的 Release。
4. 在 [Releases](https://github.com/Youzix-Star/tietie/releases) 查看。对同一个 tag 重跑工作流会覆盖已有 Release 的两个附件，不会重建 Release。

`release` job 只在 `refs/tags/v*` 上运行，并且单独申请 `contents: write`；工作流默认权限是 `contents: read`。

### 固定 debug 密钥（公开，不是秘密）

[`keystore/tietie-debug.jks`](keystore/tietie-debug.jks) 是**故意提交进仓库的公开 debug 密钥**（alias `tietie`，密码 `tietie`，RSA 2048，有效期约 100 年）。它让每次 CI 产出的 debug APK 使用同一张证书，新构建可以直接覆盖安装旧的 debug 版本；如果每次随机生成 debug key，升级就得先卸载。

它**不是**用于正式发布的密钥：文件和密码都在公开仓库里，任何人都能拿它签 APK。请不要把它当作身份凭据，也不要用它签名任何正式产物。将来如果需要正式签名，应在仓库之外生成密钥，通过 GitHub Secrets / 受保护环境注入；v0.1 没有配置 release 签名，也不构建 release 版本。更多说明见 [`keystore/README.md`](keystore/README.md)。

## 安全说明

- **只传你愿意给对方看的内容。** 传输是明文、无认证的：任何把手机贴上来、发对 APDU 的设备都能读走卡片方当前要发出的文本，读卡方也会把文本交给对方。不要传密码、验证码、私钥、证件或任何敏感信息。
- NFC 的距离短并不等于安全；它不能替代加密和身份校验。
- 贴贴不申请网络权限、不包含联网代码；收到的内容只保存在本机应用私有存储中，不加密，可手动清空。
- 固定 debug 密钥是公开的，任何人都能签出同包名的 APK。请只从本仓库的 [Releases](https://github.com/Youzix-Star/tietie/releases) 下载，并用随附的 `.sha256` 校验后再安装；不要安装来源不明的安装包。
- 当前版本不提供任何抗重放、防篡改或隐私保护承诺；这些是后续工作方向，不是已实现的功能。

## 路线图：贴贴网

v0.1 只铺了物理链路。接下来想在这条「碰一下」的链路上做 **贴贴网**——每个人带着自己的动态，在人与人相遇时交换、转发，让信息沿着贴贴关系一跳一跳地传下去。以下都还是规划，当前代码不包含：

- **动态 gossip**：每台手机维护自己的动态与见过的名片，贴一下时交换并合并。
- **传递路径**：记录信息从哪里来、经过谁，支持多跳传播与去重。
- **中继**：让暂时不直接相遇的人，通过中间人的手机接力传递。
- 配套的签名 / 会话密钥、更大 payload 的传输优化等，待数据链路稳定后再考虑。

## 验证状态

- 自动化：CI 每次构建都会编译 debug APK 并运行 JVM 协议回环单测（`testDebugUnitTest`）。
- 未验证：真机 NFC 行为、不同厂商与机型的兼容性、感应距离与传输耗时。项目目前没有声称经过多机型实测；如果你在两台手机上试过，欢迎在 [Issues](https://github.com/Youzix-Star/tietie/issues) 反馈机型、系统版本和结果。

## 参与

- 问题与建议：[Issues](https://github.com/Youzix-Star/tietie/issues)
- 只接受通过 GitHub Actions 构建的产物；请不要在 PR 里提交 APK 或签名密钥。

## License

[MIT](LICENSE) © 2026 Youzix-Star

运行时没有任何第三方依赖；JUnit 4.13.2 仅用于单元测试。
