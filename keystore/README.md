# keystore/

仓库不再保存任何签名密钥，旧的公开调试签名已在 v0.5.6 移除。

## 发布签名

GitHub Actions 通过仓库 Secrets 注入私有发布签名，工作流会在构建前解码到 runner 临时目录：

| Secret | 说明 |
| --- | --- |
| `TIETIE_KEYSTORE_BASE64` | PKCS12 密钥库的 Base64 内容 |
| `TIETIE_KEYSTORE_PASSWORD` | 密钥库密码 |
| `TIETIE_KEY_ALIAS` | 密钥别名 |
| `TIETIE_KEY_PASSWORD` | 密钥密码 |

本地构建不带这些环境变量时，release 为未签名包，debug 使用系统默认 debug 签名。

## 注意

- 不要提交 `.jks`、`.keystore`、密码或 Base64 内容到仓库。
- 备份好密钥库与密码；丢失后无法发布可覆盖升级的新版本。
- 更换签名后，旧版本必须卸载重装。
