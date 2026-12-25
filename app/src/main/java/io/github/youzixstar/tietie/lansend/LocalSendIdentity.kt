package io.github.youzixstar.tietie.lansend

import android.annotation.SuppressLint
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Self-signed device identity in LocalSend's format: RSA-2048 key plus an
 * X.509 certificate whose uppercase-hex SHA-256 of the DER is the fingerprint.
 *
 * LocalSend v2.2 uses this certificate both for HTTPS server identity and for
 * mTLS client authentication (receivers accept any valid self-signed peer
 * certificate and pin the fingerprint).
 */
class LocalSendIdentity private constructor(
    val certDer: ByteArray,
    val keyDer: ByteArray,
) {
    val certificate: X509Certificate =
        CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate

    val privateKey: PrivateKey =
        KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyDer))

    val publicKey: PublicKey = certificate.publicKey

    val fingerprint: String = sha256Hex(certDer)

    fun save(dir: File): Boolean = try {
        if (!dir.exists() && !dir.mkdirs()) {
            false
        } else {
            File(dir, CERT_FILE).writeBytes(certDer)
            File(dir, KEY_FILE).writeBytes(keyDer)
            true
        }
    } catch (_: Exception) {
        false
    }

    companion object {
        private const val CERT_FILE = "lansend-cert.der"
        private const val KEY_FILE = "lansend-key.der"

        fun loadOrCreate(dir: File): LocalSendIdentity = load(dir) ?: generate().also { it.save(dir) }

        fun load(dir: File): LocalSendIdentity? {
            return try {
                val certFile = File(dir, CERT_FILE)
                val keyFile = File(dir, KEY_FILE)
                if (!certFile.isFile || !keyFile.isFile) return null
                val identity = LocalSendIdentity(certFile.readBytes(), keyFile.readBytes())
                val priv = identity.privateKey as? RSAPrivateCrtKey
                val pub = identity.publicKey as? RSAPublicKey
                if (priv != null && pub != null && priv.modulus != pub.modulus) return null
                identity.certificate.verify(identity.publicKey)
                identity
            } catch (_: Exception) {
                null
            }
        }

        fun generate(): LocalSendIdentity {
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(2048)
            val pair = generator.generateKeyPair()
            val now = System.currentTimeMillis()
            val notBefore = now - DAY_MS
            val notAfter = now + 10L * 365L * DAY_MS
            val certDer = buildCertificate(pair.public.encoded, pair.private, notBefore, notAfter)
            return LocalSendIdentity(certDer, pair.private.encoded)
        }

        private const val DAY_MS = 24L * 60L * 60L * 1000L

        /** SHA256withRSAEncryption AlgorithmIdentifier (RFC 4055). */
        private val ALGORITHM_ID = byteArrayOf(
            0x30, 0x0D, 0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(),
            0x0D, 0x01, 0x01, 0x0B, 0x05, 0x00,
        )

        private fun buildCertificate(
            spkiDer: ByteArray,
            privateKey: PrivateKey,
            notBefore: Long,
            notAfter: Long,
        ): ByteArray {
            // v3: [0] EXPLICIT INTEGER 2
            val version = tlv(0xA0, tlv(0x02, byteArrayOf(0x02)))
            val serial = tlv(0x02, BigInteger(63, SecureRandom()).add(BigInteger.ONE).toByteArray())
            val name = name()
            val validity = seq(time(notBefore), time(notAfter))
            val tbs = seq(version, serial, ALGORITHM_ID, name, validity, name, spkiDer)
            val signer = Signature.getInstance("SHA256withRSA")
            signer.initSign(privateKey)
            signer.update(tbs)
            val signature = tlv(0x03, byteArrayOf(0x00) + signer.sign())
            return seq(tbs, ALGORITHM_ID, signature)
        }

        private fun name(): ByteArray {
            // CN=LocalSend User (OID 2.5.4.3)
            val cnOid = tlv(0x06, byteArrayOf(0x55, 0x04, 0x03))
            val cnValue = tlv(0x0C, "LocalSend User".toByteArray(Charsets.UTF_8))
            val rdn = tlv(0x31, seq(cnOid, cnValue))
            return seq(rdn)
        }

        private fun time(millis: Long): ByteArray {
            val date = Date(millis)
            val year = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { time = date }
                .get(Calendar.YEAR)
            return if (year in 1950..2049) {
                tlv(0x17, formatTime(date, "yyMMddHHmmss'Z'"))
            } else {
                tlv(0x18, formatTime(date, "yyyyMMddHHmmss'Z'"))
            }
        }

        private fun formatTime(date: Date, pattern: String): ByteArray {
            val format = SimpleDateFormat(pattern, Locale.US)
            format.timeZone = TimeZone.getTimeZone("UTC")
            return format.format(date).toByteArray(Charsets.US_ASCII)
        }

        private fun seq(vararg parts: ByteArray): ByteArray {
            val content = ByteArrayOutputStream()
            for (part in parts) content.write(part)
            return tlv(0x30, content.toByteArray())
        }

        private fun tlv(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val length = content.size
            if (length < 128) {
                out.write(length)
            } else {
                var value = length
                val bytes = ArrayList<Byte>()
                while (value > 0) {
                    bytes.add(0, (value and 0xFF).toByte())
                    value = value shr 8
                }
                out.write(0x80 or bytes.size)
                for (b in bytes) out.write(b.toInt())
            }
            out.write(content)
            return out.toByteArray()
        }
    }
}

fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { String.format(Locale.US, "%02X", it.toInt() and 0xFF) }

/** TLS factories for LocalSend's self-signed, mutually authenticated HTTPS. */
object LocalSendTls {
    private val CERT_FINGERPRINT = Regex("^[0-9A-Fa-f]{64}$")
    private const val KEYSTORE_PASSWORD = "tietie-lansend"

    fun isCertFingerprint(value: String?): Boolean = value != null && CERT_FINGERPRINT.matches(value)

    private fun keyManagers(identity: LocalSendIdentity) = run {
        val keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(null, null)
        keyStore.setKeyEntry(
            "key",
            identity.privateKey,
            KEYSTORE_PASSWORD.toCharArray(),
            arrayOf(identity.certificate),
        )
        KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, KEYSTORE_PASSWORD.toCharArray())
        }.keyManagers
    }

    // LocalSend 自签证书模型：校验自签签名与有效期，并通过 SHA-256 指纹钉扎服务端身份。
    @SuppressLint("CustomX509TrustManager")
    fun sslSocketFactory(identity: LocalSendIdentity, expectedFingerprint: String?): SSLSocketFactory {
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                verifySelfSigned(chain)
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val cert = verifySelfSigned(chain)
                if (isCertFingerprint(expectedFingerprint)) {
                    val actual = sha256Hex(cert.encoded)
                    if (!actual.equals(expectedFingerprint, ignoreCase = true)) {
                        throw CertificateException("证书指纹不匹配")
                    }
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS")
        context.init(keyManagers(identity), arrayOf<TrustManager>(trust), SecureRandom())
        return context.socketFactory
    }

    /**
     * HTTPS server socket factory with upstream's self-signed mTLS model: our
     * certificate identifies the server, and clients are asked for (not forced
     * to present, so browsers without certificates still work) a client cert.
     */
    @SuppressLint("CustomX509TrustManager")
    fun serverSocketFactory(identity: LocalSendIdentity): javax.net.ssl.SSLServerSocketFactory {
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                verifySelfSigned(chain)
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                verifySelfSigned(chain)
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS")
        context.init(keyManagers(identity), arrayOf<TrustManager>(trust), SecureRandom())
        return context.serverSocketFactory
    }

    private fun verifySelfSigned(chain: Array<out X509Certificate>?): X509Certificate {
        val cert = chain?.firstOrNull() ?: throw CertificateException("空证书")
        cert.checkValidity()
        try {
            cert.verify(cert.publicKey)
        } catch (_: Exception) {
            throw CertificateException("证书签名无效")
        }
        return cert
    }
}
