package io.github.youzixstar.tietie.mutualshare

import android.annotation.SuppressLint
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import io.github.youzixstar.tietie.lansend.LocalSendIdentity

/**
 * MTA credential protection: P-256 ECDH shared secret (32 bytes) used
 * directly as an AES-256-CTR key with the fixed ASCII IV "0102030405060708".
 * Only ssid / psk / mac are encrypted; the sender appends its ephemeral
 * public key (base64 X.509 SPKI) as `"key"`.
 */
object MtaCrypto {
    private val CTR_IV = "0102030405060708".toByteArray(Charsets.US_ASCII)

    fun generateP256KeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        return generator.generateKeyPair()
    }

    fun publicKeyBase64(key: PublicKey): String = MtaBase64.encode(key.encoded)

    fun publicKeyFromBase64(encoded: String): PublicKey? = try {
        val der = MtaBase64.decode(encoded) ?: return null
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
    } catch (_: Exception) {
        null
    }

    fun ecdh(privateKey: PrivateKey, peerPublicKey: PublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(peerPublicKey, true)
        return agreement.generateSecret()
    }

    /** AES-CTR is symmetric: encryption and decryption use the same operation. */
    fun aesCtr(key: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.copyOf(32), "AES"), IvParameterSpec(CTR_IV))
        return cipher.doFinal(data)
    }

    /**
     * Encrypts ssid / psk / mac for the device whose DeviceInfo advertised
     * [peerKeyBase64]. Returns a copy carrying our ephemeral public key.
     */
    fun encryptP2pInfo(info: MtaP2pInfo, peerKeyBase64: String): MtaP2pInfo {
        val peer = publicKeyFromBase64(peerKeyBase64)
            ?: throw IllegalArgumentException("invalid peer P-256 public key")
        val ephemeral = generateP256KeyPair()
        val shared = ecdh(ephemeral.private, peer)
        fun enc(value: String): String =
            MtaBase64.encode(aesCtr(shared, value.toByteArray(Charsets.UTF_8)))
        return info.copy(
            ssid = enc(info.ssid),
            psk = enc(info.psk),
            mac = enc(info.mac),
            key = publicKeyBase64(ephemeral.public),
        )
    }

    /** Decrypts a P2pInfo that carries `"key"`, using our P-256 private key. */
    fun decryptP2pInfo(info: MtaP2pInfo, ownPrivateKey: PrivateKey): MtaP2pInfo {
        val peerKey = info.key?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("P2pInfo has no key")
        val peer = publicKeyFromBase64(peerKey)
            ?: throw IllegalArgumentException("invalid peer P-256 public key")
        val shared = ecdh(ownPrivateKey, peer)
        fun dec(value: String): String {
            val bytes = MtaBase64.decode(value) ?: throw IllegalArgumentException("invalid base64")
            return String(aesCtr(shared, bytes), Charsets.UTF_8)
        }
        return MtaP2pInfo(
            id = info.id,
            ssid = dec(info.ssid),
            psk = dec(info.psk),
            mac = dec(info.mac),
            port = info.port,
            freq = info.freq,
            key = null,
        )
    }

    fun sha1(data: ByteArray): ByteArray =
        java.security.MessageDigest.getInstance("SHA-1").digest(data)

    fun sha256(data: ByteArray): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(data)

    fun hexLower(bytes: ByteArray): String =
        bytes.joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xFF) }

    fun hexUpper(bytes: ByteArray): String =
        bytes.joinToString("") { String.format(Locale.US, "%02X", it.toInt() and 0xFF) }
}

/**
 * Self-signed TLS for the MTA WSS/HTTPS channel. Peer phones accept any
 * certificate inside the P2P link, and we do the same on the client side.
 * The certificate is generated once by the existing LocalSend identity
 * helper; MTA uses its own directory so clearing one identity cannot break
 * the other protocol.
 */
object MtaTls {
    private const val KEYSTORE_PASSWORD = "tietie-mta"

    fun identity(dir: File): LocalSendIdentity = LocalSendIdentity.loadOrCreate(dir)

    fun serverContext(identity: LocalSendIdentity): SSLContext {
        val keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(null, null)
        keyStore.setKeyEntry(
            "mta-server",
            identity.privateKey,
            KEYSTORE_PASSWORD.toCharArray(),
            arrayOf(identity.certificate),
        )
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, KEYSTORE_PASSWORD.toCharArray())
        val context = SSLContext.getInstance("TLS")
        context.init(kmf.keyManagers, null, SecureRandom())
        return context
    }

    // MTA/CatShare 自签证书模型，链路安全由 BLE 阶段交换的 ECDH 密钥保障。
    @SuppressLint("CustomX509TrustManager")
    fun clientContext(): SSLContext {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        return context
    }
}
