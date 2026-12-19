# keystore/

`tietie-debug.jks` 是**公开的签名密钥**，故意提交进仓库：

| 项目 | 值 |
| --- | --- |
| 文件 | `tietie-debug.jks`（PKCS12） |
| Alias | `tietie` |
| Store password / Key password | `tietie` / `tietie` |
| 密钥 | RSA 2048，SHA256withRSA，有效期约 100 年 |

## 为什么提交它

GitHub Actions 每次构建都用这把固定的 key 给 debug 与 release APK 签名（v0.2.0 起两者共用
同一配置），签名证书一致，新构建的 APK 可以直接覆盖安装旧版本，不需要卸载。若用随机生成的
key，每次 CI 产物签名都不同，升级会失败。

## 它不是秘密

- 密码和文件都在公开仓库里，任何人都能用它签出「看起来一样」的 APK。
- 它**不能**用于正式身份发布、上架或任何需要身份保证的场景。
- 需要正式身份签名时，应在仓库之外单独保管密钥，通过 GitHub Secrets / 受保护环境注入；
  当前版本（v0.2.0）仍使用这把公开密钥签名所有构建。
- 安装 APK 时请只从本仓库的 Releases 下载，并用 Release 附带的 `.sha256` 校验。
