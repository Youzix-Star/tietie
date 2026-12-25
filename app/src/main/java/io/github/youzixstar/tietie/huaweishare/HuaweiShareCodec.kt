package io.github.youzixstar.tietie.huaweishare

/** Varint / TLV reader used by the HarmonyOS interconnection protocol. */
internal class HsReader(private val data: ByteArray, var pos: Int = 0) {
    val remaining: Int get() = data.size - pos

    fun varint(): Long {
        var acc = 0L
        var shift = 0
        while (shift < 28) {
            if (pos >= data.size) throw HsException("数据不完整")
            val b = data[pos++].toInt() and 0xFF
            acc = acc or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 != 0) return acc
            shift += 7
        }
        throw HsException("varint 过长")
    }

    fun take(size: Int): ByteArray {
        if (size < 0 || size > remaining) throw HsException("数据不完整")
        val out = data.copyOfRange(pos, pos + size)
        pos += size
        return out
    }

    fun byte(): Int {
        if (pos >= data.size) throw HsException("数据不完整")
        return data[pos++].toInt() and 0xFF
    }
}

internal object HsTlv {
    fun encode(tag: Long, value: ByteArray): ByteArray =
        HsVarInt.encode(tag) + HsVarInt.encode(value.size.toLong()) + value

    fun encode(tag: Long, text: String): ByteArray = encode(tag, text.toByteArray(Charsets.UTF_8))

    fun encode(tag: Long, value: Long): ByteArray = encode(tag, value.toString().toByteArray(Charsets.UTF_8))

    fun list(data: ByteArray): List<Pair<Long, ByteArray>> {
        val r = HsReader(data)
        val out = ArrayList<Pair<Long, ByteArray>>()
        while (r.remaining > 0) {
            if (out.size >= 64) throw HsException("TLV 数量过多")
            val tag = r.varint()
            val size = r.varint()
            if (size > r.remaining) throw HsException("TLV 长度越界")
            out.add(tag to r.take(size.toInt()))
        }
        return out
    }

    fun find(data: ByteArray, tag: Long): ByteArray? = list(data).firstOrNull { it.first == tag }?.second

    fun requireSingle(data: ByteArray, expected: Long): ByteArray {
        val r = HsReader(data)
        val tag = r.varint()
        val size = r.varint()
        if (tag != expected || size > r.remaining) throw HsException("TLV 标签不匹配")
        val value = r.take(size.toInt())
        if (r.remaining != 0) throw HsException("TLV 尾部多余数据")
        return value
    }
}

internal object HsVarInt {
    private const val MAX = (1L shl 28) - 1

    fun encode(value: Long): ByteArray {
        if (value < 0 || value > MAX) throw HsException("varint 超出范围")
        val out = ArrayList<Byte>(4)
        var v = value
        while (v >= 128) {
            out.add((v and 0x7F).toByte())
            v = v ushr 7
        }
        out.add((v or 0x80).toByte())
        return out.toByteArray()
    }
}

internal class HsChannelHeader(
    val magic: Int,
    val sub: Int,
    val sequence: Long,
    val flags: Int,
    val length: Int,
)

internal class HsDfileHeader(
    val kind: Int,
    val flags: Int,
    val session: Int,
    val transaction: Int,
    val size: Int,
)

internal data class HsManifestEntry(val id: Int, val size: Long, val name: String)

internal data class HsOffer(
    val sendType: Int,
    val count: Int,
    val folders: Int,
    val total: Long,
    val tag3: Int,
    val tag6: Int,
)

internal enum class HsCipher { CLEAR, AES128_GCM, CHACHA20_POLY1305 }

internal class HsSettingsProfile(
    val encryptHeaders: Boolean,
    val mtu: Int,
    val connectionType: Int,
    val version: Int,
    val abmCapability: Int,
    val capability: Int,
    val dataFrameSize: Int,
    val capsCheck: Int,
    val tail: Pair<Int, Int>,
    val exactTail: Boolean = false,
    val exactName: String = "unknown",
) {
    fun encode(): ByteArray {
        val payload = ByteArray(if (exactTail) 103 else 100)
        HsCodec.putBe16(payload, 0, mtu)
        HsCodec.putBe16(payload, 2, connectionType)
        HsCodec.putBe32(payload, 4, version)
        HsCodec.putBe32(payload, 8, abmCapability)
        HsCodec.putBe32(payload, 12, capability)
        HsCodec.putBe32(payload, 16, dataFrameSize)
        HsCodec.putBe32(payload, 20, capsCheck)
        if (exactTail) {
            val nb = exactName.toByteArray(Charsets.UTF_8)
            System.arraycopy(nb, 0, payload, 24, minOf(nb.size, 65))
            payload[89] = if (encryptHeaders) 1 else 0
            payload[90] = 0
            HsCodec.putLe32(payload, 91, 1)
            HsCodec.putLe32(payload, 95, 10)
            HsCodec.putLe32(payload, 99, HsCodec.OUR_CIPHER_CAPS)
        } else {
            payload[91] = if (encryptHeaders) 1 else 0
            HsCodec.putBe32(payload, 92, tail.first)
            HsCodec.putBe32(payload, 96, tail.second)
        }
        val out = ByteArray(8 + payload.size)
        out[0] = 8
        out[1] = 0
        HsCodec.putBe16(out, 2, 0)
        HsCodec.putBe16(out, 4, 0)
        HsCodec.putBe16(out, 6, payload.size)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    companion object {
        fun receiver(encryptHeaders: Boolean, mtu: Int = 1472, dataFrameSize: Int = 65485): HsSettingsProfile =
            HsSettingsProfile(
                encryptHeaders = encryptHeaders,
                mtu = mtu,
                connectionType = 2,
                version = 1,
                abmCapability = 0,
                capability = 0,
                dataFrameSize = dataFrameSize,
                capsCheck = if (encryptHeaders) 0x100 else 0,
                tail = 0 to HsCodec.OUR_CIPHER_CAPS,
            )

        fun senderBaseline(mtu: Int = 1472, dataFrameSize: Int): HsSettingsProfile =
            HsSettingsProfile(
                encryptHeaders = true,
                mtu = mtu,
                connectionType = 2,
                version = 1,
                abmCapability = 0,
                capability = 0,
                dataFrameSize = dataFrameSize,
                capsCheck = 0x144,
                tail = 0 to 1,
            )

        fun phoneExact(dataFrameSize: Int): HsSettingsProfile =
            HsSettingsProfile(
                encryptHeaders = true,
                mtu = 1472,
                connectionType = 2,
                version = 1,
                abmCapability = 0,
                capability = 0x40,
                dataFrameSize = dataFrameSize,
                capsCheck = 0x36C,
                tail = 1 to 10,
                exactTail = true,
                exactName = "unknown",
            )
    }
}

internal object HsCodec {
    const val MAGIC = 0xBABEFACE.toInt()
    const val FRAME_HEADER = 24
    const val MODULE_ENVELOPE = 9
    const val MODULE_CHANNEL = 21
    const val FRAME_MAX = 65536
    const val FRAME_ENVELOPE_MAX = 16 * 1024 * 1024
    const val FRAME_MAGIC_WORD = MAGIC

    const val PEER_META_FRAME = 0xFFFF0002.toInt()
    const val PEER_META_ACK_FRAME = 0xFFFF0008.toInt()
    const val CHANNEL_BYTES = 0xFFFF0004.toInt()
    val PEER_META_ACK_JSON: ByteArray = "META_DEVICE_INFO_ACK\u0000".toByteArray(Charsets.UTF_8)

    const val CIPHER_CLEAR = 0x1
    const val CIPHER_CHACHA = 0x2
    const val CIPHER_AES = 0x4
    const val OUR_CIPHER_CAPS = CIPHER_CLEAR or CIPHER_CHACHA or CIPHER_AES

    const val DFILE_MAX_CONTENT = 65535 - 50
    const val MAX_MANIFEST_ENTRIES = 4096
    const val BATCH_BYTES = 256 * 1024

    val DFILE_AAD: ByteArray = ByteArray(64) { 'A'.code.toByte() }

    fun putBe16(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v ushr 8).toByte()
        dst[off + 1] = v.toByte()
    }

    fun putBe32(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v ushr 24).toByte()
        dst[off + 1] = (v ushr 16).toByte()
        dst[off + 2] = (v ushr 8).toByte()
        dst[off + 3] = v.toByte()
    }

    fun be16(data: ByteArray, off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)

    fun be32(data: ByteArray, off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 24) or ((data[off + 1].toInt() and 0xFF) shl 16) or
            ((data[off + 2].toInt() and 0xFF) shl 8) or (data[off + 3].toInt() and 0xFF)

    fun le32(data: ByteArray, off: Int): Int =
        (data[off].toInt() and 0xFF) or ((data[off + 1].toInt() and 0xFF) shl 8) or
            ((data[off + 2].toInt() and 0xFF) shl 16) or ((data[off + 3].toInt() and 0xFF) shl 24)

    fun le64(data: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or (data[off + i].toLong() and 0xFFL)
        return v
    }

    fun putLe32(dst: ByteArray, off: Int, v: Int) {
        dst[off] = v.toByte()
        dst[off + 1] = (v ushr 8).toByte()
        dst[off + 2] = (v ushr 16).toByte()
        dst[off + 3] = (v ushr 24).toByte()
    }

    fun putLe64(dst: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) dst[off + i] = (v ushr (i * 8)).toByte()
    }

    // ------------------------------------------------------------------ generic wire frames

    fun encodeFrame(module: Int, sequence: Long, flags: Int, payload: ByteArray, lenient: Boolean = false): ByteArray {
        val limit = if (lenient || module == MODULE_ENVELOPE || module == MODULE_CHANNEL) FRAME_ENVELOPE_MAX else FRAME_MAX
        if (payload.size > limit) throw HsException("帧负载过大")
        val out = ByteArray(FRAME_HEADER + payload.size)
        putLe32(out, 0, MAGIC)
        putLe32(out, 4, module)
        putLe64(out, 8, sequence)
        putLe32(out, 16, flags)
        putLe32(out, 20, payload.size)
        System.arraycopy(payload, 0, out, FRAME_HEADER, payload.size)
        return out
    }

    fun frameModule(frame: ByteArray): Int {
        if (frame.size < FRAME_HEADER) throw HsException("帧不完整")
        return le32(frame, 4)
    }

    fun frameFlags(frame: ByteArray): Int {
        if (frame.size < FRAME_HEADER) throw HsException("帧不完整")
        return le32(frame, 16)
    }

    fun frameSequence(frame: ByteArray): Long {
        if (frame.size < FRAME_HEADER) throw HsException("帧不完整")
        return le64(frame, 8)
    }

    fun framePayload(frame: ByteArray): ByteArray {
        if (frame.size < FRAME_HEADER) throw HsException("帧不完整")
        val len = le32(frame, 20)
        if (len < 0 || len != frame.size - FRAME_HEADER) throw HsException("帧长度不一致")
        return frame.copyOfRange(FRAME_HEADER, frame.size)
    }

    /** Validates a frame header and returns the expected total size (header + payload). */
    fun frameTotalSize(data: ByteArray, off: Int = 0): Int {
        if (data.size - off < FRAME_HEADER) throw HsException("帧不完整")
        if (le32(data, off) != MAGIC) throw HsException("帧魔数错误")
        val module = le32(data, off + 4)
        val len = le32(data, off + 20)
        if (len < 0 || len > FRAME_ENVELOPE_MAX) throw HsException("帧长度非法")
        if (module != MODULE_ENVELOPE && len > FRAME_MAX) throw HsException("帧过大")
        return FRAME_HEADER + len
    }

    // ------------------------------------------------------------------ envelope (module 9)

    private fun buildEnvelope(deviceHash: ByteArray, mode: Int, metadata: ByteArray, body: ByteArray): ByteArray {
        if (deviceHash.size != 16) throw HsException("device_hash 必须为 16 字节")
        val out = ArrayList<Byte>(16 + 16 + metadata.size + body.size)
        out.addAll(deviceHash.toList())
        out.addAll(HsVarInt.encode(1).toList())
        out.addAll(HsVarInt.encode(101).toList())
        out.addAll(HsVarInt.encode(mode.toLong()).toList())
        out.addAll(HsVarInt.encode(metadata.size.toLong()).toList())
        out.addAll(metadata.toList())
        out.addAll(HsVarInt.encode(body.size.toLong()).toList())
        out.addAll(body.toList())
        return out.toByteArray()
    }

    fun sealHandshakeEnvelope(deviceHash: ByteArray, payload: ByteArray, sequence: Long): ByteArray =
        encodeFrame(MODULE_ENVELOPE, sequence, 0, buildEnvelope(deviceHash, 0, ByteArray(0), payload))

    fun sealEncryptedEnvelopePayload(deviceHash: ByteArray, key: ByteArray, body: ByteArray): ByteArray {
        val nonce = HsCrypto.randomBytes(16)
        val metadata = HsTlv.encode(1, nonce)
        val ct = HsCrypto.aesGcmSeal(key, nonce, body)
        return buildEnvelope(deviceHash, 2, metadata, ct)
    }

    fun sealEncryptedFrame(deviceHash: ByteArray, key: ByteArray, body: ByteArray, sequence: Long): ByteArray =
        encodeFrame(MODULE_ENVELOPE, sequence, 0, sealEncryptedEnvelopePayload(deviceHash, key, body))

    class Envelope(val mode: Int, val metadata: ByteArray, val body: ByteArray)

    fun openEnvelopePayload(payload: ByteArray): Envelope {
        if (payload.size < 16) throw HsException("信封不完整")
        val r = HsReader(payload, 16)
        val magic = r.varint()
        val version = r.varint()
        val mode = r.varint()
        val metaLen = r.varint()
        if (magic != 1L || version != 101L) throw HsException("信封头非法")
        if (metaLen > r.remaining) throw HsException("信封元数据越界")
        val metadata = r.take(metaLen.toInt())
        val bodyLen = r.varint()
        if (bodyLen > r.remaining) throw HsException("信封正文越界")
        val body = r.take(bodyLen.toInt())
        return Envelope(mode.toInt(), metadata, body)
    }

    fun openEnvelope(frame: ByteArray): Envelope {
        if (frame.size < FRAME_HEADER + 16) throw HsException("信封帧不完整")
        if (frameModule(frame) != MODULE_ENVELOPE) throw HsException("不是信封帧")
        return openEnvelopePayload(frame.copyOfRange(FRAME_HEADER, frame.size))
    }

    fun envelopeMode(frame: ByteArray): Int? {
        if (frame.size < FRAME_HEADER + 16) return null
        if (frameModule(frame) != MODULE_ENVELOPE) return null
        return try {
            val r = HsReader(frame, FRAME_HEADER + 16)
            if (r.varint() != 1L || r.varint() != 101L) return null
            r.varint().toInt()
        } catch (_: Exception) {
            null
        }
    }

    fun openChannelFrame(frame: ByteArray, key: ByteArray): Pair<Int, ByteArray> {
        val env = openEnvelope(frame)
        if (env.mode != 2) throw HsException("控制帧 mode 非加密")
        val nonce = HsTlv.requireSingle(env.metadata, 1)
        if (nonce.size != 12 && nonce.size != 16) throw HsException("控制帧 nonce 长度非法")
        val plain = HsCrypto.aesGcmOpen(key, nonce, env.body)
        return env.mode to plain
    }

    fun openEncryptedEnvelopePayload(payload: ByteArray, key: ByteArray): ByteArray {
        val env = openEnvelopePayload(payload)
        if (env.mode != 2) throw HsException("信封 mode 非加密")
        val nonce = HsTlv.requireSingle(env.metadata, 1)
        return HsCrypto.aesGcmOpen(key, nonce, env.body)
    }

    // ------------------------------------------------------------------ channel frames (module 21)

    fun sealChannelFrame(key: ByteArray, header: HsChannelHeader, plain: ByteArray, outerSequence: Long): ByteArray {
        val nonce = HsCrypto.randomBytes(12)
        val sealed = HsCrypto.aesGcmSeal(key, nonce, plain)
        val payload = nonce + sealed
        val inner = ByteArray(FRAME_HEADER + payload.size)
        putLe32(inner, 0, header.magic)
        putLe32(inner, 4, header.sub)
        putLe64(inner, 8, header.sequence)
        putLe32(inner, 16, header.flags)
        putLe32(inner, 20, payload.size)
        System.arraycopy(payload, 0, inner, FRAME_HEADER, payload.size)
        return encodeFrame(MODULE_CHANNEL, outerSequence, 0, inner, lenient = true)
    }

    fun parseChannelFrame(frame: ByteArray, key: ByteArray): Pair<HsChannelHeader, ByteArray> {
        if (frame.size < FRAME_HEADER * 2 + 28) throw HsException("通道帧不完整")
        if (frameModule(frame) != MODULE_CHANNEL) throw HsException("不是通道帧")
        val innerLen = le32(frame, 20)
        if (innerLen != frame.size - FRAME_HEADER) throw HsException("外层通道帧长度不一致")
        val inner = frame.copyOfRange(FRAME_HEADER, frame.size)
        if (inner.size < FRAME_HEADER + 12 + 16) throw HsException("内部通道帧不完整")
        val header = HsChannelHeader(
            magic = le32(inner, 0),
            sub = le32(inner, 4),
            sequence = le64(inner, 8),
            flags = le32(inner, 16),
            length = le32(inner, 20),
        )
        if (header.length != inner.size - FRAME_HEADER) throw HsException("内部通道帧长度不一致")
        val nonce = inner.copyOfRange(FRAME_HEADER, FRAME_HEADER + 12)
        val sealed = inner.copyOfRange(FRAME_HEADER + 12, inner.size)
        val plain = HsCrypto.aesGcmOpen(key, nonce, sealed)
        return header to plain
    }

    fun decodeChannelHeaderless(frame: ByteArray, key: ByteArray): ByteArray {
        if (frame.size < FRAME_HEADER + 12 + 16) throw HsException("通道帧不完整")
        if (frameModule(frame) != MODULE_CHANNEL) throw HsException("不是通道帧")
        val nonce = frame.copyOfRange(FRAME_HEADER, FRAME_HEADER + 12)
        val sealed = frame.copyOfRange(FRAME_HEADER + 12, frame.size)
        return HsCrypto.aesGcmOpen(key, nonce, sealed)
    }

    // ------------------------------------------------------------------ DFile layer

    fun assembleDfilePacket(kind: Int, flags: Int, session: Int, transaction: Int, payload: ByteArray): ByteArray {
        if (kind !in 1..31) throw HsException("DFile kind 非法")
        if (payload.size > 0xFFFF) throw HsException("DFile 负载过长")
        val out = ByteArray(8 + payload.size)
        out[0] = kind.toByte()
        out[1] = flags.toByte()
        putBe16(out, 2, session)
        putBe16(out, 4, transaction)
        putBe16(out, 6, payload.size)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    fun parseDfileHeader(data: ByteArray): HsDfileHeader {
        if (data.size < 8) throw HsException("DFile 帧不完整")
        val kind = data[0].toInt() and 0xFF
        val flags = data[1].toInt() and 0xFF
        val session = be16(data, 2)
        val transaction = be16(data, 4)
        val size = be16(data, 6)
        if (kind !in 1..31) throw HsException("DFile kind 非法")
        return HsDfileHeader(kind, flags, session, transaction, size)
    }

    fun parseDfilePacket(data: ByteArray): Pair<HsDfileHeader, ByteArray> {
        val header = parseDfileHeader(data)
        if (data.size < 8 + header.size) throw HsException("DFile 负载不完整")
        return header to data.copyOfRange(8, 8 + header.size)
    }

    fun negotiateCipher(peerCaps: Int?, apple: Boolean): HsCipher = when {
        peerCaps == null -> if (apple) HsCipher.CHACHA20_POLY1305 else HsCipher.AES128_GCM
        (peerCaps and CIPHER_AES) != 0 -> HsCipher.AES128_GCM
        (peerCaps and CIPHER_CHACHA) != 0 -> HsCipher.CHACHA20_POLY1305
        else -> HsCipher.CLEAR
    }

    fun settingsCipherCaps(payload: ByteArray): Int? {
        val from = payload.size - 4
        if (from < 0) return null
        return if (payload.size >= 103) le32(payload, from) else be32(payload, from)
    }

    private fun aeadSeal(cipher: HsCipher, key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray =
        when (cipher) {
            HsCipher.CLEAR -> plain
            HsCipher.AES128_GCM -> HsCrypto.aesGcmSeal(key.copyOfRange(0, 16), nonce, plain, aad)
            HsCipher.CHACHA20_POLY1305 -> HsCrypto.chachaSeal(key.copyOfRange(0, 32), nonce, plain, aad)
        }

    private fun aeadOpen(cipher: HsCipher, key: ByteArray, nonce: ByteArray, sealed: ByteArray, aad: ByteArray): ByteArray =
        when (cipher) {
            HsCipher.CLEAR -> sealed
            HsCipher.AES128_GCM -> HsCrypto.aesGcmOpen(key.copyOfRange(0, 16), nonce, sealed, aad)
            HsCipher.CHACHA20_POLY1305 -> HsCrypto.chachaOpen(key.copyOfRange(0, 32), nonce, sealed, aad)
        }

    private fun dfileStampMicros(): Long = System.currentTimeMillis() * 1000L

    fun sealDfileControl(cipher: HsCipher, key: ByteArray, packet: ByteArray): ByteArray {
        val header = parseDfileHeader(packet)
        if (packet.size != 8 + header.size) throw HsException("DFile 帧长度不一致")
        if (cipher == HsCipher.CLEAR) return packet
        val nonce = HsCrypto.randomBytes(12)
        val plain = ByteArray(8 + packet.size)
        putBe64(plain, 0, dfileStampMicros())
        System.arraycopy(packet, 0, plain, 8, packet.size)
        val sealed = aeadSeal(cipher, key, nonce, plain, DFILE_AAD)
        val body = sealed + nonce
        val out = ByteArray(8 + body.size)
        out[0] = header.kind.toByte()
        out[1] = header.flags.toByte()
        putBe16(out, 2, header.session)
        putBe16(out, 4, header.transaction)
        putBe16(out, 6, body.size)
        System.arraycopy(body, 0, out, 8, body.size)
        return out
    }

    fun openDfileControl(cipher: HsCipher, key: ByteArray, header: HsDfileHeader, payload: ByteArray): ByteArray {
        if (payload.size != header.size) throw HsException("DFile 块长度不一致")
        if (cipher == HsCipher.CLEAR) {
            val packet = assembleDfilePacket(header.kind, header.flags, header.session, header.transaction, payload)
            val inner = parseDfileHeader(packet)
            if (inner.kind != header.kind || inner.flags != header.flags ||
                inner.session != header.session || inner.transaction != header.transaction
            ) throw HsException("DFile 明文块头部不一致")
            return packet
        }
        if (payload.size < 44) throw HsException("DFile 加密块不完整")
        val sealed = payload.copyOfRange(0, payload.size - 12)
        val nonce = payload.copyOfRange(payload.size - 12, payload.size)
        val plain = aeadOpen(cipher, key, nonce, sealed, DFILE_AAD)
        if (plain.size < 16) throw HsException("DFile 明文过短")
        val innerPacket = plain.copyOfRange(8, plain.size)
        val inner = parseDfileHeader(innerPacket)
        if (inner.kind != header.kind || inner.flags != header.flags ||
            inner.session != header.session || inner.transaction != header.transaction ||
            inner.size != plain.size - 16
        ) throw HsException("DFile 解密块头部不一致")
        return innerPacket
    }

    fun buildDataBlock(
        cipher: HsCipher,
        key: ByteArray,
        content: ByteArray,
        sequence: Int,
        flags: Int,
        fileId: Int,
        transaction: Int,
    ): ByteArray {
        if (content.isEmpty() || content.size > DFILE_MAX_CONTENT) throw HsException("数据块大小非法")
        if (flags != 0 && flags != 1 && flags != 3) throw HsException("数据块 flags 非法")
        if (fileId <= 0) throw HsException("文件 id 非法")
        val nonce = HsCrypto.randomBytes(12)
        val plain = ByteArray(8 + content.size)
        putBe16(plain, 0, fileId)
        putBe32(plain, 2, sequence)
        putBe16(plain, 6, transaction)
        System.arraycopy(content, 0, plain, 8, content.size)
        val sealed = aeadSeal(cipher, key, nonce, plain, DFILE_AAD)
        val payload = ByteArray(6 + sealed.size + 12)
        putBe16(payload, 0, fileId)
        putBe32(payload, 2, sequence)
        System.arraycopy(sealed, 0, payload, 6, sealed.size)
        System.arraycopy(nonce, 0, payload, 6 + sealed.size, 12)
        return assembleDfilePacket(4, flags, 0, transaction, payload)
    }

    class DataChunk(val fileId: Int, val sequence: Int, val content: ByteArray)

    fun parseDataChunk(cipher: HsCipher, key: ByteArray, payload: ByteArray): DataChunk {
        if (payload.size < 6 + 16 + 12) throw HsException("数据块不完整")
        val fileId = be16(payload, 0)
        val sequence = be32(payload, 2)
        val rest = payload.copyOfRange(6, payload.size)
        val sealed = rest.copyOfRange(0, rest.size - 12)
        val nonce = rest.copyOfRange(rest.size - 12, rest.size)
        val plain = aeadOpen(cipher, key, nonce, sealed, DFILE_AAD)
        if (plain.size < 8) throw HsException("数据块明文过短")
        return DataChunk(fileId, sequence, plain.copyOfRange(8, plain.size))
    }

    // ------------------------------------------------------------------ manifest (kind 1 / ACK kind 2)

    fun buildManifestFrames(entries: List<HsManifestEntry>, transaction: Int): List<ByteArray> {
        if (entries.isEmpty() || entries.size > MAX_MANIFEST_ENTRIES) throw HsException("清单条目数量非法")
        val frames = ArrayList<ByteArray>()
        val count = entries.size
        var payload = ArrayList<Byte>()
        payload.add(((count ushr 8) and 0xFF).toByte())
        payload.add((count and 0xFF).toByte())
        var inFrame = 0
        for (entry in entries) {
            if (entry.id <= 0 || entry.name.isEmpty()) throw HsException("清单条目非法")
            val nameBytes = entry.name.toByteArray(Charsets.UTF_8)
            if (nameBytes.size > 255) throw HsException("文件名过长")
            val unit = ByteArray(12 + nameBytes.size)
            putBe16(unit, 0, entry.id)
            putBe64(unit, 2, entry.size)
            putBe16(unit, 10, nameBytes.size)
            System.arraycopy(nameBytes, 0, unit, 12, nameBytes.size)
            if (payload.size + unit.size > 1423 && inFrame > 0) {
                frames.add(assembleDfilePacket(1, 0, 0, transaction, payload.toByteArray()))
                payload = ArrayList()
                payload.add(((count ushr 8) and 0xFF).toByte())
                payload.add((count and 0xFF).toByte())
                inFrame = 0
            }
            if (payload.size + unit.size > 1423) throw HsException("清单条目超出单帧容量")
            for (b in unit) payload.add(b)
            inFrame++
        }
        if (inFrame > 0) frames.add(assembleDfilePacket(1, 0, 0, transaction, payload.toByteArray()))
        return frames
    }

    private fun putBe64(dst: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) dst[off + i] = (v ushr ((7 - i) * 8)).toByte()
    }

    fun be64(data: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (data[off + i].toLong() and 0xFFL)
        return v
    }

    fun mergeManifest(
        expected: MutableList<HsManifestEntry>,
        empty: MutableList<HsManifestEntry>,
        data: ByteArray,
    ): Int {
        if (data.size < 2) return 0
        val seen = HashSet<Int>()
        for (e in expected) seen.add(e.id)
        for (e in empty) seen.add(e.id)
        var offset = 2
        var added = 0
        while (offset + 12 <= data.size) {
            val id = be16(data, offset)
            val size = be64(data, offset + 2)
            val nlen = be16(data, offset + 10)
            offset += 12
            if (offset + nlen > data.size) break
            val name = String(data, offset, nlen, Charsets.UTF_8)
            offset += nlen
            if (!seen.add(id)) continue
            if (size == 0L) {
                empty.add(HsManifestEntry(id, 0, name))
                continue
            }
            if (name.trim().isEmpty()) continue
            if (expected.size + empty.size >= MAX_MANIFEST_ENTRIES) break
            expected.add(HsManifestEntry(id, size, name))
            added++
        }
        return added
    }

    fun manifestIdsPayload(ids: List<Int>): ByteArray {
        val out = ByteArray(ids.size * 2)
        for ((i, id) in ids.withIndex()) putBe16(out, i * 2, id)
        return out
    }

    fun parseManifestIds(data: ByteArray): List<Int> {
        if (data.size < 8) throw HsException("清单 ACK 过短")
        val body = data.copyOfRange(8, data.size)
        if (body.size % 2 != 0) throw HsException("清单 ACK 长度异常")
        val out = ArrayList<Int>(body.size / 2)
        var i = 0
        while (i < body.size) {
            out.add(be16(body, i))
            i += 2
        }
        return out
    }

    // ------------------------------------------------------------------ byte channel frames (0xBABEFACE)

    fun sealBytesFrame(key: ByteArray, plain: ByteArray, sequence: Int): ByteArray {
        val nonce = ByteArray(12)
        putLe32(nonce, 0, sequence)
        val rnd = HsCrypto.randomBytes(8)
        System.arraycopy(rnd, 0, nonce, 4, 8)
        val sealed = HsCrypto.aesGcmSeal(key, nonce, plain)
        val payloadSize = 12 + sealed.size
        val out = ByteArray(16 + payloadSize)
        putLe32(out, 0, MAGIC)
        putLe32(out, 4, sequence)
        putLe32(out, 8, 0)
        putLe32(out, 12, payloadSize)
        System.arraycopy(nonce, 0, out, 16, 12)
        System.arraycopy(sealed, 0, out, 28, sealed.size)
        return out
    }

    fun openBytesFrame(key: ByteArray, frame: ByteArray): Pair<Int, ByteArray> {
        if (frame.size < 16 + 12 + 16) throw HsException("字节帧不完整")
        if (le32(frame, 0) != MAGIC) throw HsException("字节帧魔数错误")
        val seq = le32(frame, 4)
        val size = le32(frame, 12)
        if (size != frame.size - 16) throw HsException("字节帧长度不一致")
        val nonce = frame.copyOfRange(16, 28)
        val sealed = frame.copyOfRange(28, frame.size)
        return seq to HsCrypto.aesGcmOpen(key, nonce, sealed)
    }

    // ------------------------------------------------------------------ offer

    private val GALLERY_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "dng", "tif", "tiff", "avif",
        "mp4", "mov", "mkv", "avi", "3gp", "m4v", "webm", "flv", "wmv", "mpg", "mpeg", "ts",
    )

    private fun extOf(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val dot = base.lastIndexOf('.')
        return if (dot > 0) base.substring(dot + 1).lowercase() else ""
    }

    fun shareBatchCategory(names: List<String>, folders: Int): String {
        if (folders > 0) return "4"
        val allGallery = names.isNotEmpty() && names.all { extOf(it) in GALLERY_EXTENSIONS }
        return if (allGallery) "0" else "3"
    }

    fun fileTypeHistogram(names: List<String>, tablet: Boolean): String {
        val counts = sortedMapOf<String, Int>()
        for (n in names) {
            val ext = extOf(n)
            counts[ext] = (counts[ext] ?: 0) + 1
        }
        return if (!tablet) {
            counts.entries.joinToString(",", "{", "}") { (ext, c) -> "\"$ext\":$c" }
        } else {
            counts.entries.joinToString(", ", "{  ", "}") { (ext, c) ->
                if (ext.isEmpty()) "\"\": $c" else "\".$ext\" : $c"
            }
        }
    }

    fun buildOffer(names: List<String>, total: Long, displayName: String, folders: Int, tablet: Boolean): ByteArray {
        if (names.isEmpty()) throw HsException("没有可发送的文件")
        val count = names.size
        val fields = ArrayList<Byte>()
        val sendType = shareBatchCategory(names, folders)
        val histogram = fileTypeHistogram(names, tablet)
        val pairs = listOf(
            1L to sendType,
            2L to displayName,
            3L to count.toString(),
            4L to total.toString(),
            5L to folders.toString(),
            6L to count.toString(),
            7L to histogram,
            16L to (if (tablet) "1" else "0"),
        )
        for ((tag, value) in pairs) fields.addAll(HsTlv.encode(tag, value).toList())
        return HsTlv.encode(7, fields.toByteArray())
    }

    fun parseOffer(tlv: ByteArray): HsOffer {
        var sendType = 0
        var folders = 0
        var total = 0L
        var tag3 = 0
        var tag6 = 0
        for ((tag, value) in HsTlv.list(tlv)) {
            val text = String(value, Charsets.UTF_8)
            val num = text.toLongOrNull() ?: 0L
            when (tag) {
                1L -> sendType = num.toInt()
                3L -> tag3 = num.toInt()
                4L -> total = num
                5L -> folders = num.toInt()
                6L -> tag6 = num.toInt()
            }
        }
        return HsOffer(sendType, maxOf(tag3, tag6), folders, total, tag3, tag6)
    }

    fun localIpv4(peerIp: String): String {
        return try {
            java.net.DatagramSocket().use { socket ->
                socket.connect(java.net.InetSocketAddress(peerIp, 9))
                socket.localAddress.hostAddress ?: ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun isPrivateIpv4(ip: String): Boolean {
        val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        return parts[0] == 10 ||
            (parts[0] == 172 && parts[1] in 16..31) ||
            (parts[0] == 192 && parts[1] == 168) ||
            (parts[0] == 169 && parts[1] == 254) ||
            parts[0] == 127
    }
}
