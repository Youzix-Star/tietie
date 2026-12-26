---
title: NekoShare 是什么
---

# NekoShare 是什么

NekoShare（原名 TieTie / 贴贴）是一款 Android 离线传输工具箱，支持近距离和局域网内互传文字与文件。

- **不依赖外网**：除「检查更新」外，所有传输都在本机、局域网或点对点连接内完成。
- **无账号、无云端**：不注册、不上传。
- **硬件全可选**：缺少 NFC、麦克风、相机或蓝牙只影响对应模式，不影响安装和其他功能。
- **开源**：GPL-3.0，源码位于 [Youzix-Star/tietie](https://github.com/Youzix-Star/tietie)。

## 八种传输模式

| 模式 | 入口 | 信道 | 适合传什么 | 对方需要 |
| --- | --- | --- | --- | --- |
| [NFC 贴贴](/guide/nfc) | 底栏「NFC」 | NFC（HCE / ISO-DEP） | 文字、分片文件 | NekoShare |
| [网页互传](/guide/web) | 底栏「网页」 | 本地 HTTP + 浏览器 | 同 Wi-Fi 文件与文字 | 仅需浏览器 |
| [LocalSend](/guide/lan) | 底栏「LocalSend」 | LocalSend v2.2 | 同 Wi-Fi 大文件 | NekoShare 或 LocalSend |
| [Wi-Fi Direct](/guide/p2p) | 「更多」页 | Wi-Fi Direct 直连 | 无路由器时的大文件 | NekoShare |
| [声波传输](/guide/audio) | 「更多」页 | 4-FSK 声波 | 短文字、小文件 | NekoShare |
| [动态二维码](/guide/qr) | 「更多」页 | 屏幕 → 相机 | 文字、中小文件 | NekoShare 或兼容接收端 |
| [互传联盟（实验性）](/guide/mta) | 「更多」页 | BLE + Wi-Fi Direct + TLS | 与系统「互传」互通 | 支持 MTA 的系统互传（实验性） |
| [光通信](/guide/light) | 「更多」页 | 手电筒 → 光敏传感器 | 超短文字（≤128 字节） | NekoShare（实验性） |

> [!NOTE]
> 拿不准用哪种：贴得近选 **NFC**，同一 Wi-Fi 传大文件选 **局域网**，对方不装 App 选 **网页互传**。

## 通用能力

- **共用出件**：各发送页共享文字与已选文件，切换模式不用重选。
- **最近收到**：收到的内容统一进入历史列表，可复制文字、打开或分享文件。
- **速度 K 线**：按秒汇总传输速率，点按可查看每秒数值。
- **玻璃与主题**：基于 Compose + Miuix；Android 13+ 使用玻璃材质，低版本退回纯色，支持深浅色与 Monet 取色（Android 12+）。

## 兼容性

| 项目 | 说明 |
| --- | --- |
| 系统版本 | Android 7.0（API 24）及以上，targetSdk 37 |
| 外部协议兼容 | LocalSend v2.2、光传输线格式 v3、MTA / CatShare v1（实验性） |
| 发布签名 | v0.5.6 起使用私有发布密钥，仅通过 GitHub Releases 分发 |

## 致谢

- 界面组件：[Miuix](https://github.com/Yukonga/miuix)
- 关于页与彩蛋：[yizhong-bang](https://github.com/Youzix-Star/yizhong-bang)
- 局域网协议：[LocalSend](https://github.com/localsend/localsend)
- 光传输线格式：[decimen-optical-transfer](https://github.com/bashalarmist/decimen-optical-transfer)
