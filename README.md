# 📲 贴贴（TieTie）喵～

两台安卓手机背靠背贴一下，交换一段文字或一个文件喵～

这就是我绞尽脑汁写出来的 **README.md**

[![Build](https://github.com/Youzix-Star/tietie/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/Youzix-Star/tietie/actions/workflows/build.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

## 📥 下载

从 [Releases](https://github.com/Youzix-Star/tietie/releases/latest) 下载最新的 `tietie-vX.Y.Z.apk`，两台手机都装上（允许「安装未知来源应用」就行）。Release 里还附了 `.sha256`，不放心可以顺手校验一下。

只支持 **Android 13 及以上**，手机要有 NFC，iPhone 装不了喵。

## 🐾 怎么贴

1. 两台手机都打开贴贴，**NFC 打开**、屏幕解锁，App 留在前台。
2. 选这次要传的东西：
   - **文字**：最多 16 KiB，可以留空。
   - **文件**：单个文件最大 512 MiB，按 32 KiB 分片，一次贴不完整就再贴一次，自动续传。
3. 其中一台点底部 **「去贴」**，另一台什么都不用点。
4. 把两台手机背面贴紧（NFC 天线大多在机身上半部分，没反应就慢慢挪一挪）。
5. 贴住一会儿，两台都会收到对方发来的东西。文件收完会出现在「最近收到」，可以直接打开或分享。

> 传文件时每贴一次前进一片；没传完会在状态栏提示「再贴一次继续」，进度会自动接上。
> 失败或超时：移开再贴一次就好，取消按「取消」。锁屏、切后台、关 NFC 都会失败。

## 💳 钱包又抢 NFC 了？

如果提示「对方钱包抢了 NFC（6A82）」或「对方手机在模拟门禁卡」，不是贴贴坏了，是对方的系统钱包 / 门禁卡 / 安全元件先把 NFC 占了，改一下就行：

- **钱包**：取消门禁卡、公交卡的默认卡，或者直接停用。
- **系统 NFC**：默认钱包改成「使用 HCE 钱包」；「触碰付款」里把默认应用切到钱包之外。
- **快速分享**：设置 → Google → 快速分享，关掉「轻触分享」。

澎湃和 ColorOS 的叫法不太一样，弹窗里会写清楚，状态栏的「解决方法」和「NFC 设置」也能再看一遍、直接跳过去。

## 🛠 这是怎么实现的

Android Beam 早就没了，贴贴就用公开 API 自己搭了一条：一边用 `HostApduService` 做 HCE 当卡片，另一边开 reader mode 用 `IsoDep` 读卡，一次贴贴就能双向交换。协议细节见 [docs/protocol.md](docs/protocol.md)。

权限只有 `NFC` 和 `INTERNET`，`INTERNET` 只用来在启动时查一下 GitHub Release 有没有新版本；传输本身不联网、不蓝牙、没有服务器。

界面是 Kotlin + Jetpack Compose + Miuix OS4 glass，关于页和音符盒彩蛋搬自 [yizhong-bang](https://github.com/Youzix-Star/yizhong-bang)。所有 APK 都由 GitHub Actions 从源码构建，仓库不提交 APK，也没有上架任何应用商店。

## 📝 更新日志

详见 [CHANGELOG.md](CHANGELOG.md)

## 📦 相关仓库

- [yizhong-bang](https://github.com/Youzix-Star/yizhong-bang) — 关于页、贡献者墙和音符盒彩蛋的老家
- [Miuix](https://github.com/Yukonga/miuix) — OS4 glass 界面组件与导航动画
- [astrbot_plugin_FileList](https://github.com/Youzix-Star/astrbot_plugin_FileList) — 这份 README 的排版参考

> [!CAUTION]
> 贴贴是明文传输，没有加密也没有身份校验，只适合面对面、信得过的场景。不要把密码、验证码、私钥、证件发给别人喵。
> 另外 APK 用的是仓库里公开的调试签名密钥，任何人都能重签，请只从 GitHub Releases 下载。

---

**如果对你有帮助，欢迎 ⭐ Star！**
