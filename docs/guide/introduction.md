---
title: NekoShare 是什么
---

# NekoShare 是什么

NekoShare（早期叫 TieTie / 贴贴）是一台 Android 手机上的文件传输工具箱：两台设备靠近即可交换文字与文件，并把 NFC、声波、网页互传、动态二维码、局域网、互传联盟这些信道做成独立分栏。

- **不联网也能用**：除「检查更新」与「关于」外，所有传输都在本机、局域网或点对点连接内完成。
- **不注册、不上传**：没有账号、没有云端。
- **缺硬件也能装**：NFC、麦克风、相机、BLE、Wi-Fi Direct 都不是硬性要求；缺少对应硬件时只影响相应模式。
- **开源**：GPL-3.0，源码在 [Youzix-Star/tietie](https://github.com/Youzix-Star/tietie)。

## 七种传输模式

| 模式 | 信道 | 适合传什么 | 对方需要 |
| --- | --- | --- | --- |
| [NFC 贴贴](/guide/nfc) | ISO-DEP / HCE（NFC） | 短文字、任意大小文件（分片，多次贴贴续传） | NekoShare |
| [声波传输](/guide/audio) | 4-FSK 声波（扬声器 → 麦克风） | 小段文字、小文件 | NekoShare |
| [网页互传](/guide/web) | 本地 HTTP 服务 + 浏览器 | 同一 Wi-Fi 下的文件与文字 | 对方只需浏览器，无需安装 App |
| [动态二维码](/guide/qr) | 屏幕 → 相机 | 文字、中小文件 | NekoShare，或兼容光传输线格式 v3 的接收端 |
| [局域网](/guide/lan) | Wi-Fi 局域网 + LocalSend v2.2 | 同一 Wi-Fi 下的大文件与文字 | NekoShare 或官方 LocalSend |
| [互传联盟](/guide/mta) | BLE + Wi-Fi Direct + TLS | 与系统「互传」互通的文字与文件 | 支持互传联盟的手机系统「互传」（实验性） |
| [光通信（实验性）](/guide/light) | 手电筒 → 光敏传感器 | 最多 128 字节的短文字（极慢） | NekoShare，且接收端要有光敏传感器 |

> [!NOTE]
> 各模式的能力与限制不同：声波和二维码受「播放 / 拍摄时长」限制，NFC 受每次贴贴的 payload 上限限制，局域网与互传联盟走 Wi-Fi 带宽。拿不准就先去对应页面看适用场景。

## 通用能力

- **共用出件卡片**：各模式的发送页复用主页的文字 / 文件出件，文字内容、已选文件与发送进度在各模式间同步。
- **最近收到**：收到的文字与文件统一进入历史列表，可复制文字、打开或分享文件，也可一键清空。
- **速度 K 线**：传输信息卡片按约 200 ms 窗口采样瞬时速度，每秒汇总成一根蜡烛（开 / 高 / 低 / 收），红涨绿跌，平盘为十字线；可点按或拖动查看历史，保留最近 24 秒。
- **玻璃与深浅色**：界面基于 Jetpack Compose 与 Miuix；Android 13+ 使用 OS4 玻璃材质，旧系统自动退回纯色表面，Android 12 以下不启用 Monet 取色。
- **更新检查**：启动时可检查 GitHub Releases；「关于 → 检查更新」也可手动检查。

## 兼容性

| 项目 | 说明 |
| --- | --- |
| 系统版本 | Android 7.0（API 24）及以上，targetSdk 37 |
| 硬件 | NFC、麦克风、相机、BLE、Wi-Fi Direct 均为可选特性 |
| 与官方客户端互通 | LocalSend 协议 v2.2；光传输线格式 v3（decimen.app）；互传联盟 MTA / CatShare v1（实验性） |
| 浏览器互传 | 本地 HTTP 网页，Material Design 2 离线页面，任何现代浏览器均可访问 |
| 签名 | v0.5.6 起使用私有发布签名，只从 GitHub Releases 下载安装包 |

## 致谢

- 界面组件：[Miuix](https://github.com/Yukonga/miuix)
- 关于页与彩蛋：[yizhong-bang](https://github.com/Youzix-Star/yizhong-bang)
- 局域网协议：[LocalSend](https://github.com/localsend/localsend)
- 光传输线格式：[decimen-optical-transfer](https://github.com/bashalarmist/decimen-optical-transfer)
