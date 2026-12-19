# keystore/

仓库不保存任何签名密钥。这里只保留一份公开的签名轮换链 `tietie-lineage.bin`。

## 发布签名

GitHub Actions 通过仓库 Secrets 注入私有发布签名，以及用于签名轮换的旧公开密钥：

| Secret | 说明 |
| --- | --- |
| `TIETIE_KEYSTORE_BASE64` | 私有发布密钥库的 Base64 内容 |
| `TIETIE_KEYSTORE_PASSWORD` | 私有密钥库密码 |
| `TIETIE_KEY_ALIAS` | 私有密钥别名 |
| `TIETIE_KEY_PASSWORD` | 私有密钥密码 |
| `TIETIE_LEGACY_KEYSTORE_BASE64` | 旧公开调试密钥库的 Base64（仅作轮换祖先，已公开） |
| `TIETIE_LEGACY_STORE_PASSWORD` | 旧密钥库密码 |
| `TIETIE_LEGACY_KEY_ALIAS` | 旧密钥别名 |
| `TIETIE_LEGACY_KEY_PASSWORD` | 旧密钥密码 |

工作流构建后会再用 `apksigner` 以旧密钥为祖先、新密钥为当前签名者重新签名，并附带
`tietie-lineage.bin`，使 v0.5.5 及更早版本（旧公开签名）和 v0.5.6（纯私有签名）都能直接覆盖升级。
校验步骤会打印并断言 v3 签名与轮换链同时包含旧、新两张证书。

`tietie-lineage.bin` 由 `apksigner rotate` 生成，只包含两张证书和旧密钥对轮换的签名，不是私钥。

本地构建不带这些环境变量时，release 为未签名包，debug 使用系统默认 debug 签名。

## 注意

- 不要提交 `.jks`、`.keystore`、密码或 Base64 内容到仓库。
- 备份好私有密钥库与密码；丢失后无法发布可覆盖升级的新版本。
- 升级时保持 `tietie-lineage.bin` 不变；`apksigner verify` 与 `apksigner lineage --print-certs` 应同时列出旧、新证书。
