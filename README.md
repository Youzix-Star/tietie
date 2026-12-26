# 📲 NekoShare

两台 Android 手机贴一下就能交换文字与文件。还支持声波、动态二维码、LocalSend（兼容官方客户端）、网页互传（对方用浏览器即可）以及实验性互传联盟；「更多」页还有「Wi-Fi Direct」直连、「一碰搭热点」（NFC 传热点配置自动连 Wi-Fi 打开网页互传）和实验性的手电筒光通信（仅短文字，不保证可用）。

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
LocalSend 实现其协议 v2.2（组播发现、HTTPS/mTLS、链接分享与反向下载、`#编号` 手动连接），与官方客户端互通

> [!CAUTION]
> APK 使用私有发布密钥签名（v0.5.6 起），只从 Releases 下载。支持 Android 7.0（API 24）及以上。

---

**如果对你有帮助，欢迎 ⭐ Star！**
