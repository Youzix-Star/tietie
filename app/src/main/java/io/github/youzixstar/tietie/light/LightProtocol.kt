package io.github.youzixstar.tietie.light

/**
 * Framing carried over the slow flashlight / ambient-light link.
 *
 * ```
 * link frame: sessionId(2) | seq(2) | body(...)
 * body:       type(1) | id(4) | totalBytes(2) | offset(2) | utf8 data
 * ```
 *
 * All integers are big-endian. The link is one-way (no acknowledgement), so
 * the sender keeps cycling every frame of the message; the receiver accepts
 * each sequence number once and ignores repeats.
 */
object LightProtocol {

    /** Air frame payload cap; kept small so one frame stays short on air. */
    const val MAX_FRAME_PAYLOAD = 20

    const val LINK_HEADER_SIZE = 4
    const val MAX_BODY = MAX_FRAME_PAYLOAD - LINK_HEADER_SIZE

    const val TYPE_TEXT = 1

    /** type(1) + id(4) + totalBytes(2) + offset(2). */
    const val MSG_HEADER_SIZE = 9
    const val MAX_TEXT_CHUNK = MAX_BODY - MSG_HEADER_SIZE

    /** The optical link is deliberately limited to short messages. */
    const val MAX_TEXT_BYTES = 128

    data class LinkFrame(
        val sessionId: Int,
        val seq: Int,
        val body: ByteArray,
    )

    data class TextChunk(
        val id: Int,
        val totalBytes: Int,
        val offset: Int,
        val data: ByteArray,
    )

    fun encodeLinkFrame(sessionId: Int, seq: Int, body: ByteArray): ByteArray {
        require(sessionId in 1..0xFFFF) { "invalid session id: $sessionId" }
        require(seq in 0..0xFFFF) { "invalid seq: $seq" }
        require(body.isNotEmpty() && body.size <= MAX_BODY) { "invalid body size: ${body.size}" }
        val out = ByteArray(LINK_HEADER_SIZE + body.size)
        putU16(out, 0, sessionId)
        putU16(out, 2, seq)
        body.copyInto(out, LINK_HEADER_SIZE)
        return out
    }

    fun decodeLinkFrame(bytes: ByteArray): LinkFrame? {
        if (bytes.size <= LINK_HEADER_SIZE || bytes.size > MAX_FRAME_PAYLOAD) return null
        val sessionId = getU16(bytes, 0)
        if (sessionId == 0) return null
        return LinkFrame(
            sessionId = sessionId,
            seq = getU16(bytes, 2),
            body = bytes.copyOfRange(LINK_HEADER_SIZE, bytes.size),
        )
    }

    fun encodeTextChunk(id: Int, totalBytes: Int, offset: Int, data: ByteArray): ByteArray {
        require(data.isNotEmpty() && data.size <= MAX_TEXT_CHUNK) { "invalid text chunk size" }
        require(totalBytes in 1..MAX_TEXT_BYTES) { "invalid text length: $totalBytes" }
        require(offset >= 0 && offset + data.size <= totalBytes) { "invalid text offset" }
        val out = ByteArray(MSG_HEADER_SIZE + data.size)
        out[0] = TYPE_TEXT.toByte()
        putInt(out, 1, id)
        putU16(out, 5, totalBytes)
        putU16(out, 7, offset)
        data.copyInto(out, MSG_HEADER_SIZE)
        return out
    }

    fun decodeBody(body: ByteArray): TextChunk? {
        if (body.size <= MSG_HEADER_SIZE) return null
        if ((body[0].toInt() and 0xFF) != TYPE_TEXT) return null
        val total = getU16(body, 5)
        val offset = getU16(body, 7)
        if (total !in 1..MAX_TEXT_BYTES) return null
        val data = body.copyOfRange(MSG_HEADER_SIZE, body.size)
        if (offset < 0 || offset + data.size > total) return null
        return TextChunk(
            id = getInt(body, 1),
            totalBytes = total,
            offset = offset,
            data = data,
        )
    }

    /** CRC-16/CCITT-FALSE over the payload bytes. */
    fun crc16(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        var crc = 0xFFFF
        for (i in 0 until length) {
            crc = crc xor ((bytes[offset + i].toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) {
                    ((crc shl 1) xor 0x1021) and 0xFFFF
                } else {
                    (crc shl 1) and 0xFFFF
                }
            }
        }
        return crc and 0xFFFF
    }

    fun putU16(buffer: ByteArray, offset: Int, value: Int) {
        buffer[offset] = ((value ushr 8) and 0xFF).toByte()
        buffer[offset + 1] = (value and 0xFF).toByte()
    }

    fun getU16(buffer: ByteArray, offset: Int): Int =
        ((buffer[offset].toInt() and 0xFF) shl 8) or (buffer[offset + 1].toInt() and 0xFF)

    fun putInt(buffer: ByteArray, offset: Int, value: Int) {
        buffer[offset] = (value ushr 24).toByte()
        buffer[offset + 1] = (value ushr 16).toByte()
        buffer[offset + 2] = (value ushr 8).toByte()
        buffer[offset + 3] = value.toByte()
    }

    fun getInt(buffer: ByteArray, offset: Int): Int =
        ((buffer[offset].toInt() and 0xFF) shl 24) or
            ((buffer[offset + 1].toInt() and 0xFF) shl 16) or
            ((buffer[offset + 2].toInt() and 0xFF) shl 8) or
            (buffer[offset + 3].toInt() and 0xFF)
}
