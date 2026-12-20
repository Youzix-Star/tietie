package io.github.youzixstar.tietie.audio

import io.github.youzixstar.tietie.protocol.TransferEnvelope

/**
 * Application framing carried inside an audio modem frame.
 *
 * Each modem frame carries a small link header and one message chunk:
 *
 * ```
 * link frame:  sessionId(4) | seq(4) | body(...)
 * body:        type(1) | id(8) | payload
 *   TEXT(1):   totalBytes(2) | offset(2) | utf8 data
 *   FILE(2):   totalSize(8) | offset(8) | nameLen(1) | name | data
 * ```
 *
 * All integers are big-endian. The link layer acknowledges every frame, so a
 * sender only advances [seq] after the receiver has stored the chunk; a
 * repeated frame is acknowledged again but delivered only once.
 */
object AudioProtocol {

    const val LINK_HEADER_SIZE = 8

    /** Largest body carried by one modem frame. */
    const val MAX_BODY = AudioModem.MAX_FRAME_PAYLOAD - LINK_HEADER_SIZE

    /** Maximum link-frame payload (session + seq + body). */
    const val MAX_FRAME_PAYLOAD = AudioModem.MAX_FRAME_PAYLOAD

    const val TYPE_TEXT = 1
    const val TYPE_FILE = 2

    /** type(1) + id(8). */
    const val MSG_BASE_HEADER = 9

    /** totalBytes(2) + offset(2). */
    const val TEXT_META_SIZE = 4

    /** totalSize(8) + offset(8) + nameLen(1). */
    const val FILE_META_SIZE = 17

    const val MAX_TEXT_CHUNK = MAX_BODY - MSG_BASE_HEADER - TEXT_META_SIZE

    fun maxFileChunk(nameBytes: Int): Int =
        MAX_BODY - MSG_BASE_HEADER - FILE_META_SIZE - nameBytes

    /** Matches `Store.MAX_TEXT_BYTES`. */
    const val MAX_TEXT_BYTES = 16 * 1024
    const val MAX_NAME_BYTES = 255

    data class LinkFrame(
        val sessionId: Int,
        val seq: Int,
        val body: ByteArray,
    )

    sealed interface MessageChunk {
        data class Text(
            val id: Long,
            val totalBytes: Int,
            val offset: Int,
            val data: ByteArray,
        ) : MessageChunk

        data class File(
            val id: Long,
            val name: String,
            val totalSize: Long,
            val offset: Long,
            val data: ByteArray,
        ) : MessageChunk
    }

    fun encodeLinkFrame(sessionId: Int, seq: Int, body: ByteArray): ByteArray {
        require(body.isNotEmpty() && body.size <= MAX_BODY) { "invalid body size: ${body.size}" }
        val out = ByteArray(LINK_HEADER_SIZE + body.size)
        putInt(out, 0, sessionId)
        putInt(out, 4, seq)
        body.copyInto(out, LINK_HEADER_SIZE)
        return out
    }

    fun decodeLinkFrame(bytes: ByteArray): LinkFrame? {
        if (bytes.size < LINK_HEADER_SIZE + 1 || bytes.size > MAX_FRAME_PAYLOAD) return null
        return LinkFrame(
            sessionId = getInt(bytes, 0),
            seq = getInt(bytes, 4),
            body = bytes.copyOfRange(LINK_HEADER_SIZE, bytes.size),
        )
    }

    fun encodeTextChunk(id: Long, totalBytes: Int, offset: Int, data: ByteArray): ByteArray {
        require(data.isNotEmpty() && data.size <= MAX_TEXT_CHUNK) { "invalid text chunk size" }
        require(totalBytes in 1..MAX_TEXT_BYTES) { "invalid text length: $totalBytes" }
        require(offset >= 0 && offset + data.size <= totalBytes) { "invalid text offset" }
        val out = ByteArray(MSG_BASE_HEADER + TEXT_META_SIZE + data.size)
        out[0] = TYPE_TEXT.toByte()
        putLong(out, 1, id)
        putU16(out, 9, totalBytes)
        putU16(out, 11, offset)
        data.copyInto(out, 13)
        return out
    }

    fun encodeFileChunk(
        id: Long,
        name: String,
        totalSize: Long,
        offset: Long,
        data: ByteArray,
    ): ByteArray {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        require(nameBytes.isNotEmpty() && nameBytes.size <= MAX_NAME_BYTES) { "invalid file name" }
        require(data.isNotEmpty() && data.size <= maxFileChunk(nameBytes.size)) {
            "invalid file chunk size: ${data.size}"
        }
        require(totalSize > 0 && offset >= 0 && offset + data.size <= totalSize) {
            "invalid file offset"
        }
        val out = ByteArray(MSG_BASE_HEADER + FILE_META_SIZE + nameBytes.size + data.size)
        out[0] = TYPE_FILE.toByte()
        putLong(out, 1, id)
        putLong(out, 9, totalSize)
        putLong(out, 17, offset)
        out[25] = (nameBytes.size and 0xFF).toByte()
        nameBytes.copyInto(out, 26)
        data.copyInto(out, 26 + nameBytes.size)
        return out
    }

    fun decodeBody(body: ByteArray): MessageChunk? {
        if (body.size <= MSG_BASE_HEADER) return null
        val type = body[0].toInt() and 0xFF
        val id = getLong(body, 1)
        return when (type) {
            TYPE_TEXT -> {
                if (body.size < MSG_BASE_HEADER + TEXT_META_SIZE + 1) return null
                val total = getU16(body, 9)
                val offset = getU16(body, 11)
                val dataStart = MSG_BASE_HEADER + TEXT_META_SIZE
                val data = body.copyOfRange(dataStart, body.size)
                if (total !in 1..MAX_TEXT_BYTES) return null
                if (offset < 0 || offset + data.size > total) return null
                MessageChunk.Text(id, total, offset, data)
            }

            TYPE_FILE -> {
                if (body.size < MSG_BASE_HEADER + FILE_META_SIZE + 1) return null
                val totalSize = getLong(body, 9)
                val offset = getLong(body, 17)
                val nameLen = body[25].toInt() and 0xFF
                if (nameLen !in 1..MAX_NAME_BYTES) return null
                val dataStart = 26 + nameLen
                if (body.size <= dataStart) return null
                val name = String(body, 26, nameLen, Charsets.UTF_8)
                if (name.isEmpty()) return null
                val data = body.copyOfRange(dataStart, body.size)
                if (totalSize <= 0 || offset < 0 || offset + data.size > totalSize) return null
                MessageChunk.File(id, name, totalSize, offset, data)
            }

            else -> null
        }
    }

    /** Converts a decoded file chunk into the assembler's chunk type. */
    fun toFileChunk(chunk: MessageChunk.File): TransferEnvelope.Payload.FileChunk =
        TransferEnvelope.Payload.FileChunk(
            transferId = chunk.id,
            name = chunk.name,
            totalSize = chunk.totalSize,
            offset = chunk.offset,
            data = chunk.data,
        )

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

    fun putLong(buffer: ByteArray, offset: Int, value: Long) {
        buffer[offset] = (value ushr 56).toByte()
        buffer[offset + 1] = (value ushr 48).toByte()
        buffer[offset + 2] = (value ushr 40).toByte()
        buffer[offset + 3] = (value ushr 32).toByte()
        buffer[offset + 4] = (value ushr 24).toByte()
        buffer[offset + 5] = (value ushr 16).toByte()
        buffer[offset + 6] = (value ushr 8).toByte()
        buffer[offset + 7] = value.toByte()
    }

    fun getLong(buffer: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (buffer[offset + i].toLong() and 0xFF)
        }
        return value
    }
}
