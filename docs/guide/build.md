---
title: 构建与发布
---

# 构建与发布

## 本地构建

需要 JDK 21 与 Android SDK：`compileSdk` 37（minor API 2）、`buildToolsVersion 37.0.0`。

```bash
# JVM 单元测试
./gradlew :app:testDebugUnitTest

# 构建 Debug APK
./gradlew :app:assembleDebug

# 构建 Release APK（需要下面的签名环境变量，否则输出未签名包）
./gradlew :app:assembleRelease
```

Release 签名只从环境变量读取，仓库不保存密钥：

| 变量 | 说明 |
| --- | --- |
| `TIETIE_KEYSTORE_PATH` | 发布 keystore 路径 |
| `TIETIE_KEYSTORE_PASSWORD` | keystore 密码 |
| `TIETIE_KEY_ALIAS` | 密钥别名 |
| `TIETIE_KEY_PASSWORD` | 密钥密码 |

## CI 与发布

`.github/workflows/build.yml` 在推送到 `main`、推送 `v*` 标签、Pull Request 和手动触发时运行：

1. **build job**：配置 JDK 21、Android SDK platform 37.2 与 build-tools 37.0.0，注入发布签名 Secrets，运行 `testDebugUnitTest assembleRelease assembleDebug`，校验 Release 签名证书 SHA-256，并上传 debug / release APK artifact。
2. **release job**（仅 `v*` 标签）：下载 Release APK，重命名为 `NekoShare-<tag>.apk`，生成 `.sha256`，用 `gh release create` 创建或更新 GitHub Release。

## 版本号规则

- 当前版本在 `app/build.gradle.kts` 的 `versionCode` / `versionName`。
- `0.9.9` 之后在上一版本末尾追加一段：`0.9.9` → `0.9.9.1` → `0.9.9.2`…；多段版本同理，`v0.9.9.9.9.9` 之后是 `v0.9.9.9.9.9.1`、`v0.9.9.9.9.9.2`，
  不要把最后一段当作十进制数加一：写成 `v0.9.9.9.9.9.10` 时按段比较会被判定为比 `v0.9.9.9.9.9` 更新，与补丁递增顺序不符。
- `1.0.0` 预留给重大版本，不自动跳到 `1.0.0`。
- 发版时同步更新 `CHANGELOG.md`，并推送对应 `vX.Y.Z` 标签触发 Release 构建。

## 文档站

本站在 `docs/` 下用 [VitePress](https://vitepress.dev/) 构建，通过 GitHub Actions 部署到 GitHub Pages：

- 站点地址：`https://youzix-star.github.io/tietie/`
- `base` 为 `/tietie/`，与仓库名对应；本地预览时路径同样带此前缀。
- 推送到 `main` 且改动 `docs/**` 或 `.github/workflows/docs.yml` 时触发 `docs.yml`：`npm ci` → `npm run docs:build` → 上传 `docs/.vitepress/dist` → 由 `actions/deploy-pages` 部署。

本地预览文档：

```bash
cd docs
npm ci
npm run docs:dev      # 开发服务器
npm run docs:build    # 构建到 docs/.vitepress/dist
npm run docs:preview  # 预览构建产物
```

## 项目结构

```
app/src/main/java/io/github/youzixstar/tietie/
├── audio/        # 4-FSK 声波传输
├── light/        # 手电筒与光敏传感器光通信（实验性）
├── webshare/     # 本地 HTTP 服务器与网页互传
├── qrxfer/       # 动态二维码（光传输线格式 v3）
├── lansend/      # LocalSend 协议 v2.2（mDNS + mTLS + HTTP）
├── mutualshare/  # 互传联盟 MTA / CatShare v1
├── protocol/     # NFC TieTie Link v1 链路与文件分片
├── hotspot/      # 一碰搭热点（本地热点 + NFC 邀请 + 自动连网）
├── ui/           # Compose + Miuix 界面
├── MainActivity.kt
├── Store.kt
└── ...
app/src/main/assets/web/index.html  # 网页互传的 Material Design 2 离线页面
docs/             # VitePress 文档站（本页所在位置）
```

协议参考：[TieTie Link v1](/reference/protocol) 与 [TieTie Audio v1](/reference/audio-protocol)。

## 许可

项目基于 GPL-3.0 发布，源码与协议说明均以仓库为准；引用或再分发请遵守许可证。
