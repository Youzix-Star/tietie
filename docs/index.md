---
layout: home

hero:
  name: NekoShare
  text: 贴一下，传过去
  tagline: 一台 Android 手机上的「非常规」文件传输工具箱。NFC、声波、网页互传、动态二维码、局域网与互传联盟，总有一种信道能把文件送过去。
  image:
    src: /logo.png
    alt: NekoShare
  actions:
    - theme: brand
      text: 快速开始
      link: /guide/getting-started
    - theme: alt
      text: 传输模式一览
      link: /guide/introduction
    - theme: alt
      text: 下载 APK
      link: https://github.com/Youzix-Star/tietie/releases/latest

features:
  - icon: 📲
    title: NFC 贴贴
    details: 两台手机背对背碰一下，用 HCE + ISO-DEP 自己搭链路交换文字与文件分片。一次贴贴一个来回，大文件可多次贴贴续传。
    link: /guide/nfc
    linkText: 了解 NFC 贴贴
  - icon: 🔊
    title: 声波传输
    details: 4-FSK 调制，1200–2100 Hz 四种音调，400 bit/s 链路速率，带 ACK / NAK 确认音与 CRC32 校验。扬声器对着麦克风就能传小段文字。
    link: /guide/audio
    linkText: 了解声波传输
  - icon: 🌐
    title: 网页互传（HTTP Server）
    details: 手机本地启动 HTTP 服务，同一 Wi-Fi 下对方用浏览器打开 Material Design 2 离线网页即可上传下载文件与文字，无需安装 App。
    link: /guide/web
    linkText: 了解网页互传
  - icon: 🔳
    title: 动态二维码
    details: 屏幕循环播放二维码流，相机逐帧解调。喷泉码抗丢帧，兼容光传输线格式 v3，无需网络与配对。
    link: /guide/qr
    linkText: 了解动态二维码
  - icon: 📡
    title: 局域网传输
    details: 实现 LocalSend 协议 v2.2：组播发现、自签证书 mTLS、HTTP 收发，与官方 LocalSend 客户端在同一 Wi-Fi 下互通。
    link: /guide/lan
    linkText: 了解局域网传输
  - icon: 🤝
    title: 互传联盟
    details: 独立实现 MTA / CatShare v1 协议：BLE 发现 + GATT 交换凭据、Wi-Fi Direct 直连、WSS 控制 + HTTPS 分块 ZIP 下载，尝试与系统「互传」互通。
    link: /guide/mta
    linkText: 了解互传联盟
---

## 不按常理出牌的信道

没有互联网、没有账号、没有云端。NekoShare 把各种「土法」与「极客」传输都做成了独立分栏：

- 距离最近？用 **NFC 贴贴** 或 **互传联盟**。
- 没有 NFC？用 **声波** 让扬声器说给麦克风听。
- 对方不想装 App？用 **网页互传**，浏览器打开就能传。
- 只想用相机看一眼？用 **动态二维码**。
- 两台设备在同一个 Wi-Fi？用 **局域网**，还能和 LocalSend 互通。
- 想选个顺手的？先去 [传输模式一览](/guide/introduction) 看看各自适合什么。
