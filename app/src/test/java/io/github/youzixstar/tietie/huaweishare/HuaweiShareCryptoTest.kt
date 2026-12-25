package io.github.youzixstar.tietie.huaweishare

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.spec.MGF1ParameterSpec
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

class HuaweiShareCryptoTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun hex(s: String): ByteArray {
        val clean = s.filter { !it.isWhitespace() }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun bytes(range: IntRange) = ByteArray(range.count()) { (range.first + it).toByte() }

    @Test
    fun aesGcmMatchesKnownVectorsWith12ByteNonce() {
        val empty = HsCrypto.aesGcmSeal(ByteArray(16), ByteArray(12), ByteArray(0))
        assertEquals("58e2fccefa7e3061367f1d57a4e7455a", HsCrypto.hexLower(empty))

        val key = bytes(0..15)
        val nonce = bytes(0..11)
        val sealed = HsCrypto.aesGcmSeal(key, nonce, "hello world".toByteArray(), "aad-data".toByteArray())
        assertEquals("fb09cba2093b803b39be051055e5b7a2e3ec765a51b52c13bfd32c", HsCrypto.hexLower(sealed))
        assertArrayEquals("hello world".toByteArray(), HsCrypto.aesGcmOpen(key, nonce, sealed, "aad-data".toByteArray()))
        assertThrows(HsException::class.java) {
            HsCrypto.aesGcmOpen(key, nonce, sealed, "aad-datb".toByteArray())
        }
    }

    @Test
    fun aesGcmMatchesKnownVectorsWith16ByteNonce() {
        val empty = HsCrypto.aesGcmSeal(bytes(0..15), bytes(0..15), ByteArray(0))
        assertEquals("106bbb741ebe4517d893f9dec72b4c8f", HsCrypto.hexLower(empty))

        val key256 = bytes(0..31)
        val nonce = bytes(0..15)
        val sealed = HsCrypto.aesGcmSeal(key256, nonce, "hello 16-byte nonce".toByteArray(), ByteArray(64) { 'A'.code.toByte() })
        assertEquals("0f09cc1a56c47b1eb09da25d308442dc3ad00e58c3d3f3e43c6e6cbd1ff8c9536bb11a", HsCrypto.hexLower(sealed))
        assertArrayEquals(
            "hello 16-byte nonce".toByteArray(),
            HsCrypto.aesGcmOpen(key256, nonce, sealed, ByteArray(64) { 'A'.code.toByte() }),
        )

        val longSealed = HsCrypto.aesGcmSeal(bytes(0..15), nonce, bytes(0..99))
        assertEquals(
            "aaa9919d9d87cfc4f9b11d658872a6f054f0aeb0dd4cdb773f38cafef988f56f6ea092e2a9fe86476e9566259d97e8015f33e3806faa193abb93a8b2b3b45c7d9d128070d33d5348c9b049a8b4cb2c3336a8010f20c8e883fbee05611ea8ed14aca2879853686486f0dc4319f88715fd2ccf64d5",
            HsCrypto.hexLower(longSealed),
        )
        assertArrayEquals(bytes(0..99), HsCrypto.aesGcmOpen(bytes(0..15), nonce, longSealed))
    }

    @Test
    fun aesGcmDetectsTamperedCiphertextAndTag() {
        val key = bytes(0..15)
        val nonce = bytes(0..15)
        val sealed = HsCrypto.aesGcmSeal(key, nonce, "payload".toByteArray(), "aad".toByteArray())
        for (i in sealed.indices) {
            val bad = sealed.copyOf()
            bad[i] = (bad[i].toInt() xor 1).toByte()
            assertThrows(HsException::class.java) {
                HsCrypto.aesGcmOpen(key, nonce, bad, "aad".toByteArray())
            }
        }
        // The cached key must keep working after failures.
        assertArrayEquals("payload".toByteArray(), HsCrypto.aesGcmOpen(key, nonce, sealed, "aad".toByteArray()))
    }

    @Test
    fun chacha20Poly1305MatchesRfc8439Vector() {
        val key = bytes(0..31)
        val nonce = bytes(0..11)
        val aad = hex("50515253c0c1c2c3c4c5c6c7")
        val plain = "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it."
            .toByteArray()
        val expected = hex(
            "c59a6c694c648521d9e71fb4fd737a0fac1dd789711bcb9992ff4ae516acc74f" +
                "9fa04395c63988a10d123fbe45ddaf4011f1c510dd47defd77caf97eff3abeb9" +
                "1714c5ed8a7a49c9b07f3d9c7e13aed1aeb62212091f844b7c32dc2eab086ccc" +
                "2eac099699f9509bc4379797c0f497e99d4162e15469e41c31f8b42083089dabdb39",
        )
        val sealed = HsCrypto.chachaSeal(key, nonce, plain, aad)
        assertArrayEquals(expected, sealed)
        assertArrayEquals(plain, HsCrypto.chachaOpen(key, nonce, sealed, aad))

        val bad = sealed.copyOf()
        bad[bad.size - 1] = (bad[bad.size - 1].toInt() xor 0x80).toByte()
        assertThrows(HsException::class.java) { HsCrypto.chachaOpen(key, nonce, bad, aad) }
    }

    @Test
    fun rsaOaepRoundTripsBothMgfVariants() {
        val pair = HsCrypto.generateRsaKeyPair()
        val msg = HsCrypto.randomBytes(32)
        for (sha1 in listOf(true, false)) {
            val ct = HsCrypto.oaepEncrypt(pair.public, msg, sha1)
            assertEquals(256, ct.size)
            assertArrayEquals(msg, HsCrypto.oaepDecrypt(pair.private, ct, sha1))
            assertThrows(HsException::class.java) {
                HsCrypto.oaepDecrypt(pair.private, ct.copyOf().also { it[10] = (it[10].toInt() xor 1).toByte() }, sha1)
            }
        }
    }

    @Test
    fun rsaOaepInteroperatesWithJdkCipher() {
        val pair = HsCrypto.generateRsaKeyPair()
        val msg = HsCrypto.randomBytes(48)
        for (mgf in listOf(MGF1ParameterSpec.SHA1, MGF1ParameterSpec.SHA256)) {
            val spec = OAEPParameterSpec("SHA-256", "MGF1", mgf, PSource.PSpecified.DEFAULT)
            val enc = Cipher.getInstance("RSA/ECB/OAEPPadding")
            enc.init(Cipher.ENCRYPT_MODE, pair.public, spec)
            val jdkCt = enc.doFinal(msg)
            val sha1 = mgf == MGF1ParameterSpec.SHA1
            assertArrayEquals(msg, HsCrypto.oaepDecrypt(pair.private, jdkCt, sha1))

            val ourCt = HsCrypto.oaepEncrypt(pair.public, msg, sha1)
            val dec = Cipher.getInstance("RSA/ECB/OAEPPadding")
            dec.init(Cipher.DECRYPT_MODE, pair.private, spec)
            assertArrayEquals(msg, dec.doFinal(ourCt))
        }
    }

    @Test
    fun identityPersistsAndDerivesStableFingerprints() {
        val file = tmp.root.resolve("identity.pem")
        val a = HuaweiShareIdentity.loadOrCreate(file)
        assertTrue(file.exists())
        assertTrue(a.publicDer.size in 260..294)
        assertEquals(16, a.deviceHashBytes.size)
        assertEquals(16, a.deviceHash.length)
        assertEquals(12, a.identity.length)
        assertEquals(64, a.nodeId.length)
        assertEquals(64, a.receiverNodeId.length)
        assertFalse(a.deviceHash == a.identity)

        val b = HuaweiShareIdentity.loadOrCreate(file)
        assertArrayEquals(a.publicDer, b.publicDer)
        assertTrue(file.readText().startsWith("-----BEGIN PRIVATE KEY-----"))
        assertEquals(a.deviceHash, b.deviceHash)
        assertEquals(a.nodeId, b.nodeId)

        val c = HuaweiShareIdentity.loadOrCreate(tmp.root.resolve("other.pem"))
        assertFalse(a.deviceHash == c.deviceHash)
        assertFalse(a.nodeId == c.nodeId)
    }

    @Test
    fun corruptIdentityIsBackedUpAndReplaced() {
        val file = tmp.root.resolve("corrupt.pem")
        file.writeText("not a pem")
        val id = HuaweiShareIdentity.loadOrCreate(file)
        assertNotNull(id)
        assertTrue(file.exists())
        assertTrue(tmp.root.listFiles()!!.any { it.name.startsWith("corrupt.pem.bad") })
    }
}
