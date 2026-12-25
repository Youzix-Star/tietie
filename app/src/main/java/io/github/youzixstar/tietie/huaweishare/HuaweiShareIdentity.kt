package io.github.youzixstar.tietie.huaweishare

import java.io.File
import java.security.PrivateKey
import java.security.PublicKey
import java.security.interfaces.RSAPrivateKey

/** Persistent RSA-2048 identity used by the Huawei Share compatible protocol. */
class HuaweiShareIdentity(
    val privateKey: PrivateKey,
    val publicKey: PublicKey,
    val publicDer: ByteArray,
) {
    /** 16 ASCII hex chars; the protocol carries these raw bytes as `device_hash`. */
    val deviceHash: String = HsCrypto.deviceHash(publicDer)
    val deviceHashBytes: ByteArray = deviceHash.toByteArray(Charsets.US_ASCII)

    /** 12 ASCII hex chars used as DEVICE_ID. */
    val identity: String = HsCrypto.identityV2(publicDer)

    /** 64 lowercase hex chars used as sender META_NODE_ID. */
    val nodeId: String = HsCrypto.deriveNodeId(publicDer)

    /** Node id the receiver side advertises (hash of the device hash bytes). */
    val receiverNodeId: String = HsCrypto.hexLower(HsCrypto.sha256(deviceHashBytes))

    val isRsa2048: Boolean
        get() = (privateKey as? RSAPrivateKey)?.modulus?.bitLength() == 2048

    companion object {
        private const val TAG = "HS_IDENTITY"

        fun loadOrCreate(file: File): HuaweiShareIdentity {
            if (file.isFile) {
                val text = runCatching { file.readText() }.getOrNull()
                val key = text?.let { HsCrypto.privateKeyFromPem(it) }
                if (key != null) return fromPrivate(key)
                if (!text.isNullOrEmpty()) {
                    runCatching {
                        val backup = File(file.parentFile, file.name + ".bad")
                        if (backup.exists()) backup.delete()
                        file.renameTo(backup)
                    }
                }
            }
            val pair = HsCrypto.generateRsaKeyPair()
            val pem = HsCrypto.privateKeyToPem(pair.private)
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, file.name + ".tmp")
                tmp.writeText(pem)
                if (file.exists()) file.delete()
                if (!tmp.renameTo(file)) {
                    file.writeText(pem)
                    tmp.delete()
                }
            }
            return fromPrivate(pair.private)
        }

        fun fromPrivate(privateKey: PrivateKey): HuaweiShareIdentity {
            val rsa = privateKey as? java.security.interfaces.RSAPrivateCrtKey
                ?: throw HsException("身份密钥缺少 CRT 参数")
            if (rsa.modulus.bitLength() != 2048) throw HsException("身份密钥必须是 RSA-2048")
            val kf = java.security.KeyFactory.getInstance("RSA")
            val publicKey = kf.generatePublic(java.security.spec.RSAPublicKeySpec(rsa.modulus, rsa.publicExponent))
            val der = publicKey.encoded
            if (der.size < 16) throw HsException("身份公钥编码异常")
            return HuaweiShareIdentity(privateKey, publicKey, der)
        }
    }
}
