package io.github.youzixstar.tietie.huaweishare

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Base error for the Huawei Share compatible protocol layer. */
open class HsException(message: String) : Exception(message)

class HsCancelledException(message: String) : HsException(message)

/** Cryptographic primitives used by the Huawei Share (HarmonyOS interconnection) protocol. */
internal object HsCrypto {
    private val random = SecureRandom()

    init {
        // Ensure SecureRandom is seeded before concurrent use.
        random.nextBytes(ByteArray(8))
    }

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }

    fun hexUpper(data: ByteArray): String = buildString(data.size * 2) {
        for (b in data) {
            val v = b.toInt() and 0xFF
            append("0123456789ABCDEF"[v ushr 4])
            append("0123456789ABCDEF"[v and 0x0F])
        }
    }

    fun hexLower(data: ByteArray): String = hexUpper(data).lowercase()

    fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    fun sha1(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-1").digest(data)

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun b64Encode(data: ByteArray): String = Base64.getEncoder().encodeToString(data)

    fun b64Decode(text: String): ByteArray? = try {
        Base64.getDecoder().decode(text)
    } catch (_: Exception) {
        null
    }

    // ------------------------------------------------------------------ identity fingerprints

    private val META_PREFIX_MASK = byteArrayOf(
        0x3b, 0x34, 0x1e, 0x28, 0x35, 0x2a, 0x7a, 0x17, 0x1f, 0x0e,
        0x1b, 0x05, 0x14, 0x15, 0x1e, 0x1f, 0x05, 0x13, 0x1e, 0x5a,
    )

    private fun deriveKeyFingerprint(publicDer: ByteArray): ByteArray {
        require(publicDer.size >= 16) { "public key DER too short" }
        return hmacSha256(publicDer.copyOfRange(0, 16), publicDer)
    }

    /** 16 ASCII hex characters identifying the device public key. */
    fun deviceHash(publicDer: ByteArray): String =
        hexUpper(deriveKeyFingerprint(publicDer).copyOfRange(0, 8))

    /** 12 ASCII hex characters used as DEVICE_ID in opening / logic handshakes. */
    fun identityV2(publicDer: ByteArray): String =
        hexUpper(deriveKeyFingerprint(publicDer).copyOfRange(0, 6))

    /** 64 lowercase hex characters used as META_NODE_ID on the sender side. */
    fun deriveNodeId(publicDer: ByteArray): String {
        val prefix = ByteArray(META_PREFIX_MASK.size) { i -> (META_PREFIX_MASK[i].toInt() xor 0x5a).toByte() }
        val msg = prefix + publicDer
        return hexLower(hmacSha256(publicDer.copyOfRange(0, 16), msg))
    }

    // ------------------------------------------------------------------ RSA keys

    fun generateRsaKeyPair(): java.security.KeyPair {
        val gen = KeyPairGenerator.getInstance("RSA")
        gen.initialize(2048, random)
        return gen.generateKeyPair()
    }

    fun publicKeyFromDer(der: ByteArray): PublicKey {
        val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der)) as java.security.interfaces.RSAPublicKey
        if (key.modulus.bitLength() != 2048) throw HsException("对端公钥必须是 RSA-2048")
        return key
    }

    fun privateKeyFromDer(der: ByteArray): PrivateKey =
        KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))

    fun privateKeyToPem(key: PrivateKey): String {
        val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(key.encoded)
        return "-----BEGIN PRIVATE KEY-----\n$body\n-----END PRIVATE KEY-----\n"
    }

    fun privateKeyFromPem(pem: String): PrivateKey? = try {
        val body = pem.lineSequence()
            .filter { !it.startsWith("-----") && it.isNotBlank() }
            .joinToString("")
        val der = Base64.getMimeDecoder().decode(body)
        val key = privateKeyFromDer(der)
        val rsa = key as java.security.interfaces.RSAPrivateKey
        if (rsa.modulus.bitLength() != 2048) null else key
    } catch (_: Exception) {
        null
    }

    // ------------------------------------------------------------------ AES-GCM (arbitrary nonce length)

    private const val R_HI: Long = -0x1F00000000000000L // 0xE100000000000000

    private data class GhashVal(val hi: Long, val lo: Long) {
        infix fun xor(other: GhashVal) = GhashVal(hi xor other.hi, lo xor other.lo)
    }

    private fun mulX(v: GhashVal): GhashVal {
        val lsb = v.lo and 1L
        var hi = v.hi ushr 1
        val lo = (v.lo ushr 1) or (v.hi shl 63)
        if (lsb != 0L) hi = hi xor R_HI
        return GhashVal(hi, lo)
    }

    private val shift8Reduction: Array<GhashVal> = Array(256) { b ->
        var hi = 0L
        var lo = 0L
        for (k in 0..7) {
            if (((b ushr k) and 1) != 0) {
                val s = 7 - k
                if (s == 0) {
                    hi = hi xor R_HI
                } else {
                    hi = hi xor (R_HI ushr s)
                    lo = lo xor (R_HI shl (64 - s))
                }
            }
        }
        GhashVal(hi, lo)
    }

    private class AesGcmKey(key: ByteArray) {
        private val cipher = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        }
        val h: GhashVal
        private val table: Array<GhashVal> = Array(256) { GhashVal(0, 0) }

        init {
            val hb = encrypt(ByteArray(16))
            h = GhashVal(readLong(hb, 0), readLong(hb, 8))
            for (idx in 0..255) {
                var acc = GhashVal(0, 0)
                var v = h
                for (j in 0..7) {
                    if (((idx ushr (7 - j)) and 1) != 0) acc = acc xor v
                    v = mulX(v)
                }
                table[idx] = acc
            }
        }

        fun encrypt(data: ByteArray): ByteArray {
            require(data.size % 16 == 0)
            if (data.isEmpty()) return ByteArray(0)
            return cipher.doFinal(data)
        }

        private fun shift8(v: GhashVal): GhashVal {
            val red = shift8Reduction[(v.lo and 0xFFL).toInt()]
            val hi = v.hi ushr 8
            val lo = (v.lo ushr 8) or (v.hi shl 56)
            return GhashVal(hi xor red.hi, lo xor red.lo)
        }

        fun multiplyH(value: GhashVal): GhashVal {
            var z = GhashVal(0, 0)
            // In the NIST right-shift representation the least significant byte carries
            // the highest powers of x, so bytes are folded from low to high.
            for (i in 0..15) {
                val byte = ((if (i >= 8) value.hi ushr ((i - 8) * 8) else value.lo ushr (i * 8)) and 0xFFL).toInt()
                z = shift8(z) xor table[byte]
            }
            return z
        }

        fun ghash(data: ByteArray): GhashVal {
            var z = GhashVal(0, 0)
            var off = 0
            while (off < data.size) {
                val block = ByteArray(16)
                val n = minOf(16, data.size - off)
                System.arraycopy(data, off, block, 0, n)
                val bv = GhashVal(readLong(block, 0), readLong(block, 8))
                z = multiplyH(z xor bv)
                off += 16
            }
            return z
        }
    }

    private val gcmKeys = object : LinkedHashMap<String, AesGcmKey>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AesGcmKey>?): Boolean = size > 16
    }

    private fun gcmKey(key: ByteArray): AesGcmKey {
        if (key.size != 16 && key.size != 32 && key.size != 24) throw HsException("AES 密钥长度非法")
        val cacheKey = hexLower(key)
        synchronized(gcmKeys) {
            gcmKeys[cacheKey]?.let { return it }
            val created = AesGcmKey(key.copyOf())
            gcmKeys[cacheKey] = created
            return created
        }
    }

    private fun readLong(data: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0..7) v = (v shl 8) or (data[off + i].toLong() and 0xFFL)
        return v
    }

    private fun writeLong(data: ByteArray, off: Int, v: Long) {
        for (i in 0..7) data[off + i] = (v ushr ((7 - i) * 8)).toByte()
    }

    private fun ghashInput(aad: ByteArray, ct: ByteArray): ByteArray {
        val aadPad = (16 - (aad.size % 16)) % 16
        val ctPad = (16 - (ct.size % 16)) % 16
        val out = ByteArray(aad.size + aadPad + ct.size + ctPad + 16)
        var off = 0
        System.arraycopy(aad, 0, out, off, aad.size); off += aad.size + aadPad
        System.arraycopy(ct, 0, out, off, ct.size); off += ct.size + ctPad
        writeLong(out, off, aad.size.toLong() * 8)
        writeLong(out, off + 8, ct.size.toLong() * 8)
        return out
    }

    private fun computeJ0(gk: AesGcmKey, nonce: ByteArray): ByteArray {
        if (nonce.size == 12) return nonce + byteArrayOf(0, 0, 0, 1)
        val pad = (16 - ((nonce.size + 8) % 16)) % 16
        val input = ByteArray(nonce.size + pad + 8)
        System.arraycopy(nonce, 0, input, 0, nonce.size)
        writeLong(input, input.size - 8, nonce.size.toLong() * 8)
        val g = gk.ghash(input)
        val b = ByteArray(16)
        writeLong(b, 0, g.hi); writeLong(b, 8, g.lo)
        return b
    }

    private fun gcmTag(gk: AesGcmKey, j0: ByteArray, aad: ByteArray, ct: ByteArray): ByteArray {
        val g = gk.ghash(ghashInput(aad, ct))
        val mask = gk.encrypt(j0)
        val tag = ByteArray(16)
        writeLong(tag, 0, g.hi xor readLong(mask, 0))
        writeLong(tag, 8, g.lo xor readLong(mask, 8))
        return tag
    }

    private fun gcmCtr(gk: AesGcmKey, j0: ByteArray, data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        if (data.isEmpty()) return out
        val counter = j0.copyOf()
        val blocks = (data.size + 15) / 16
        val ctrInput = ByteArray(blocks * 16)
        for (i in 0..blocks - 1) {
            inc32(counter)
            System.arraycopy(counter, 0, ctrInput, i * 16, 16)
        }
        val stream = gk.encrypt(ctrInput)
        for (i in data.indices) out[i] = (data[i].toInt() xor stream[i].toInt()).toByte()
        return out
    }

    fun aesGcmSeal(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        if (nonce.isEmpty() || nonce.size > 64) throw HsException("GCM nonce 长度非法")
        val gk = gcmKey(key)
        val j0 = computeJ0(gk, nonce)
        val ct = gcmCtr(gk, j0, plain)
        val tag = gcmTag(gk, j0, aad, ct)
        return ct + tag
    }

    fun aesGcmOpen(key: ByteArray, nonce: ByteArray, sealed: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        if (nonce.isEmpty() || nonce.size > 64) throw HsException("GCM nonce 长度非法")
        if (sealed.size < 16) throw HsException("密文被截断")
        val gk = gcmKey(key)
        val j0 = computeJ0(gk, nonce)
        val ct = sealed.copyOfRange(0, sealed.size - 16)
        val tag = sealed.copyOfRange(sealed.size - 16, sealed.size)
        val expected = gcmTag(gk, j0, aad, ct)
        if (!constantTimeEquals(tag, expected)) throw HsException("AES-GCM 校验失败")
        return gcmCtr(gk, j0, ct)
    }

    private fun inc32(counter: ByteArray) {
        val off = 12
        var v = ((counter[off].toInt() and 0xFF) shl 24) or
            ((counter[off + 1].toInt() and 0xFF) shl 16) or
            ((counter[off + 2].toInt() and 0xFF) shl 8) or
            (counter[off + 3].toInt() and 0xFF)
        v += 1
        counter[off] = (v ushr 24).toByte()
        counter[off + 1] = (v ushr 16).toByte()
        counter[off + 2] = (v ushr 8).toByte()
        counter[off + 3] = v.toByte()
    }

    // ------------------------------------------------------------------ ChaCha20-Poly1305 (RFC 8439)

    private fun rotl(v: Int, n: Int): Int = (v shl n) or (v ushr (32 - n))

    private fun chachaBlock(key: ByteArray, counter: Int, nonce: ByteArray): ByteArray {
        val state = IntArray(16)
        state[0] = 0x61707865
        state[1] = 0x3320646e
        state[2] = 0x79622d32
        state[3] = 0x6b206574
        for (i in 0..7) {
            state[4 + i] = (key[i * 4].toInt() and 0xFF) or
                ((key[i * 4 + 1].toInt() and 0xFF) shl 8) or
                ((key[i * 4 + 2].toInt() and 0xFF) shl 16) or
                ((key[i * 4 + 3].toInt() and 0xFF) shl 24)
        }
        state[12] = counter
        for (i in 0..2) {
            state[13 + i] = (nonce[i * 4].toInt() and 0xFF) or
                ((nonce[i * 4 + 1].toInt() and 0xFF) shl 8) or
                ((nonce[i * 4 + 2].toInt() and 0xFF) shl 16) or
                ((nonce[i * 4 + 3].toInt() and 0xFF) shl 24)
        }
        val x = state.copyOf()
        repeat(10) {
            quarter(x, 0, 4, 8, 12); quarter(x, 1, 5, 9, 13)
            quarter(x, 2, 6, 10, 14); quarter(x, 3, 7, 11, 15)
            quarter(x, 0, 5, 10, 15); quarter(x, 1, 6, 11, 12)
            quarter(x, 2, 7, 8, 13); quarter(x, 3, 4, 9, 14)
        }
        val out = ByteArray(64)
        for (i in 0..15) {
            val v = x[i] + state[i]
            out[i * 4] = v.toByte()
            out[i * 4 + 1] = (v ushr 8).toByte()
            out[i * 4 + 2] = (v ushr 16).toByte()
            out[i * 4 + 3] = (v ushr 24).toByte()
        }
        return out
    }

    private fun quarter(x: IntArray, a: Int, b: Int, c: Int, d: Int) {
        x[a] += x[b]; x[d] = rotl(x[d] xor x[a], 16)
        x[c] += x[d]; x[b] = rotl(x[b] xor x[c], 12)
        x[a] += x[b]; x[d] = rotl(x[d] xor x[a], 8)
        x[c] += x[d]; x[b] = rotl(x[b] xor x[c], 7)
    }

    private fun chachaXor(key: ByteArray, nonce: ByteArray, counterStart: Int, input: ByteArray): ByteArray {
        val out = ByteArray(input.size)
        var counter = counterStart
        var off = 0
        while (off < input.size) {
            val block = chachaBlock(key, counter, nonce)
            val n = minOf(64, input.size - off)
            for (i in 0..n - 1) out[off + i] = (input[off + i].toInt() xor block[i].toInt()).toByte()
            off += n
            counter += 1
        }
        return out
    }

    private fun leToBigInt(bytes: ByteArray, off: Int, len: Int): BigInteger {
        val be = ByteArray(len)
        for (i in 0..len - 1) be[len - 1 - i] = bytes[off + i]
        return BigInteger(1, be)
    }

    private fun bigIntToLe(value: BigInteger, size: Int): ByteArray {
        val be = value.toByteArray()
        val out = ByteArray(size)
        for (i in 0..size - 1) {
            val idx = be.size - 1 - i
            out[i] = if (idx >= 0) be[idx] else 0
        }
        return out
    }

    private val polyP: BigInteger = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5))

    private fun poly1305(key: ByteArray, data: ByteArray): ByteArray {
        val rBytes = key.copyOfRange(0, 16)
        rBytes[3] = (rBytes[3].toInt() and 15).toByte()
        rBytes[7] = (rBytes[7].toInt() and 15).toByte()
        rBytes[11] = (rBytes[11].toInt() and 15).toByte()
        rBytes[15] = (rBytes[15].toInt() and 15).toByte()
        rBytes[4] = (rBytes[4].toInt() and 0xFC).toByte()
        rBytes[8] = (rBytes[8].toInt() and 0xFC).toByte()
        rBytes[12] = (rBytes[12].toInt() and 0xFC).toByte()
        val r = leToBigInt(rBytes, 0, 16)
        val s = leToBigInt(key, 16, 16)
        var acc = BigInteger.ZERO
        var off = 0
        while (off < data.size) {
            val n = minOf(16, data.size - off)
            var block = leToBigInt(data, off, n)
            block = block.add(BigInteger.ONE.shiftLeft(8 * n))
            acc = acc.add(block).multiply(r).mod(polyP)
            off += n
        }
        val tag = acc.add(s).mod(BigInteger.ONE.shiftLeft(128))
        return bigIntToLe(tag, 16)
    }

    fun chachaSeal(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        if (key.size != 32 || nonce.size != 12) throw HsException("ChaCha20 参数非法")
        val otk = chachaBlock(key, 0, nonce).copyOfRange(0, 32)
        val ct = chachaXor(key, nonce, 1, plain)
        val padA = (16 - (aad.size % 16)) % 16
        val padC = (16 - (ct.size % 16)) % 16
        val macData = ByteArray(aad.size + padA + ct.size + padC + 16)
        var off = 0
        System.arraycopy(aad, 0, macData, off, aad.size); off += aad.size + padA
        System.arraycopy(ct, 0, macData, off, ct.size); off += ct.size + padC
        writeLe64(macData, off, aad.size.toLong())
        writeLe64(macData, off + 8, ct.size.toLong())
        val tag = poly1305(otk, macData)
        return ct + tag
    }

    fun chachaOpen(key: ByteArray, nonce: ByteArray, sealed: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        if (key.size != 32 || nonce.size != 12) throw HsException("ChaCha20 参数非法")
        if (sealed.size < 16) throw HsException("密文被截断")
        val ct = sealed.copyOfRange(0, sealed.size - 16)
        val tag = sealed.copyOfRange(sealed.size - 16, sealed.size)
        val otk = chachaBlock(key, 0, nonce).copyOfRange(0, 32)
        val padA = (16 - (aad.size % 16)) % 16
        val padC = (16 - (ct.size % 16)) % 16
        val macData = ByteArray(aad.size + padA + ct.size + padC + 16)
        var off = 0
        System.arraycopy(aad, 0, macData, off, aad.size); off += aad.size + padA
        System.arraycopy(ct, 0, macData, off, ct.size); off += ct.size + padC
        writeLe64(macData, off, aad.size.toLong())
        writeLe64(macData, off + 8, ct.size.toLong())
        val expected = poly1305(otk, macData)
        if (!constantTimeEquals(tag, expected)) throw HsException("ChaCha20-Poly1305 校验失败")
        return chachaXor(key, nonce, 1, ct)
    }

    private fun writeLe64(data: ByteArray, off: Int, v: Long) {
        for (i in 0..7) data[off + i] = (v ushr (i * 8)).toByte()
    }

    // ------------------------------------------------------------------ RSA-OAEP (SHA-256, MGF1 SHA-1 / SHA-256)

    private fun leftPad(value: ByteArray, size: Int): ByteArray {
        if (value.size == size) return value
        if (value.size > size) return value.copyOfRange(value.size - size, value.size)
        val out = ByteArray(size)
        System.arraycopy(value, 0, out, size - value.size, value.size)
        return out
    }

    private fun rawRsa(opMode: Int, key: java.security.Key, block: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
        cipher.init(opMode, key)
        val out = cipher.doFinal(block)
        val bits = ((key as? java.security.interfaces.RSAPublicKey)?.modulus
            ?: (key as java.security.interfaces.RSAPrivateKey).modulus).bitLength()
        val size = (bits + 7) / 8
        return leftPad(out, size)
    }

    private fun mgf1(seed: ByteArray, length: Int, sha1: Boolean): ByteArray {
        val out = ByteArray(length)
        var off = 0
        var counter = 0
        while (off < length) {
            val md = MessageDigest.getInstance(if (sha1) "SHA-1" else "SHA-256")
            md.update(seed)
            md.update(
                byteArrayOf(
                    (counter ushr 24).toByte(),
                    (counter ushr 16).toByte(),
                    (counter ushr 8).toByte(),
                    counter.toByte(),
                ),
            )
            val digest = md.digest()
            val n = minOf(digest.size, length - off)
            System.arraycopy(digest, 0, out, off, n)
            off += n
            counter += 1
        }
        return out
    }

    fun oaepEncrypt(publicKey: PublicKey, message: ByteArray, mgfSha1: Boolean): ByteArray {
        val k = (publicKey as java.security.interfaces.RSAPublicKey).modulus.bitLength() / 8
        val hLen = 32
        val lHash = sha256(ByteArray(0))
        if (message.size > k - 2 * hLen - 2) throw HsException("RSA 明文过长")
        val dbLen = k - hLen - 1
        val db = ByteArray(dbLen)
        System.arraycopy(lHash, 0, db, 0, hLen)
        val psLen = dbLen - hLen - message.size - 1
        db[hLen + psLen] = 1
        System.arraycopy(message, 0, db, hLen + psLen + 1, message.size)
        val seed = randomBytes(hLen)
        val dbMask = mgf1(seed, dbLen, mgfSha1)
        for (i in 0 until dbLen) db[i] = (db[i].toInt() xor dbMask[i].toInt()).toByte()
        val seedMask = mgf1(db, hLen, mgfSha1)
        val maskedSeed = ByteArray(hLen) { i -> (seed[i].toInt() xor seedMask[i].toInt()).toByte() }
        val em = ByteArray(k)
        em[0] = 0
        System.arraycopy(maskedSeed, 0, em, 1, hLen)
        System.arraycopy(db, 0, em, 1 + hLen, dbLen)
        return rawRsa(Cipher.ENCRYPT_MODE, publicKey, em)
    }

    fun oaepDecrypt(privateKey: PrivateKey, ciphertext: ByteArray, mgfSha1: Boolean): ByteArray {
        val k = (privateKey as java.security.interfaces.RSAPrivateKey).modulus.bitLength() / 8
        if (ciphertext.size != k) throw HsException("RSA 密文长度异常")
        val hLen = 32
        val em = rawRsa(Cipher.DECRYPT_MODE, privateKey, ciphertext)
        if (em.isEmpty() || em[0].toInt() != 0) throw HsException("RSA-OAEP 格式错误")
        val maskedSeed = em.copyOfRange(1, 1 + hLen)
        val maskedDb = em.copyOfRange(1 + hLen, k)
        val seedMask = mgf1(maskedDb, hLen, mgfSha1)
        val seed = ByteArray(hLen) { i -> (maskedSeed[i].toInt() xor seedMask[i].toInt()).toByte() }
        val dbMask = mgf1(seed, maskedDb.size, mgfSha1)
        val db = ByteArray(maskedDb.size) { i -> (maskedDb[i].toInt() xor dbMask[i].toInt()).toByte() }
        val lHash = sha256(ByteArray(0))
        var diff = 0
        for (i in 0 until hLen) diff = diff or (db[i].toInt() xor lHash[i].toInt())
        if (diff != 0) throw HsException("RSA-OAEP 校验失败")
        var idx = hLen
        while (idx < db.size && db[idx].toInt() == 0) idx++
        if (idx >= db.size || db[idx].toInt() != 1) throw HsException("RSA-OAEP 填充非法")
        return db.copyOfRange(idx + 1, db.size)
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }
}
