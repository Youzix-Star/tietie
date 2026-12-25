# 📲 NekoShare

两台 Android 手机贴一下，交换文字或文件。没有 NFC 时可用 4-FSK 声波传输文字/文件、用动态二维码（屏幕对相机）传输数据，或在同一 Wi-Fi 下用局域网与 LocalSend、互传联盟或内置 HTTP 网页互传（对方不用装 App），还能用「更多」页的实验性光通信用手电筒对着光敏传感器发短文字（受传感器采样限制，不保证可用）。

这就是我绞尽脑汁写出来的**README.md**

## 下载

[Releases](https://github.com/Youzix-Star/tietie/releases/latest)

## 文档

完整使用指南、各传输模式说明与协议参考：[NekoShare 文档站](https://youzix-star.github.io/tietie/)（VitePress + GitHub Pages，源码在 [docs/](docs/)）

## 更新日志

详见 [CHANGELOG.md](CHANGELOG.md)

## 许可证

[GPL-3.0](LICENSE)

## 相关仓库

[yizhong-bang](https://github.com/Youzix-Star/yizhong-bang)
关于页和彩蛋搬自这里

[Miuix](https://github.com/Yukonga/miuix)
界面用的 OS4 glass 组件库

[decimen-optical-transfer](https://github.com/bashalarmistalt/decimen-optical-transfer)
动态二维码传输兼容其光传输线格式 v3（喷泉码 + DCF2 容器），两端可互通

[LocalSend](https://github.com/localsend/localsend)
局域网传输实现其协议 v2.2（组播发现 + HTTP 收发 + 自签证书 mTLS），与官方客户端互通

> [!CAUTION]
> APK 使用私有发布密钥签名（v0.5.6 起），只从 Releases 下载。支持 Android 7.0（API 24）及以上。

---

**如果对你有帮助，欢迎 ⭐ Star！**
