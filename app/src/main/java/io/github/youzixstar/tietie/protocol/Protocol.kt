package io.github.youzixstar.tietie.protocol

import java.util.zip.CRC32

/**
 * Wire-level constants and helpers for TieTie Link v1.
 *
 * Two Android phones exchange one payload each over a single NFC tap: the
 * reader runs [Initiator], the card runs [CardSession] behind a
 * `HostApduService`.
 */
object Protocol {

    /** ISO-DEP application identifier: `F0` followed by ASCII "TIETIE". */
    val AID: ByteArray = byteArrayOf(0xF0.toByte(), 0x54, 0x49, 0x45, 0x54, 0x49, 0x45)

    /** Bytes per DATA/PULL chunk. Small enough for a short APDU. */
    const val CHUNK_SIZE = 240

    /** Largest payload either side may send. */
    const val MAX_PAYLOAD = 65535

    /** Proprietary CLA used by every command except SELECT. */
    const val CLA_PROPRIETARY = 0x80

    const val INS_BEGIN = 0x10
    const val INS_DATA = 0x11
    const val INS_END = 0x12
    const val INS_PULL = 0x13
    const val INS_BYE = 0x14

    const val SW_OK = 0x9000
    const val SW_GENERIC = 0x6F00
    const val SW_BAD_STATE = 0x6F01
    const val SW_BAD_SEQUENCE = 0x6F02
    const val SW_BAD_LENGTH = 0x6F03
    const val SW_BAD_CRC = 0x6F04
    const val SW_TOO_LARGE = 0x6F05
    const val SW_UNSUPPORTED = 0x6F06

    /** CRC32 (IEEE 802.3) over the whole payload. */
    fun crc32(data: ByteArray): Int = CRC32().apply { update(data) }.value.toInt()

    /** Number of [CHUNK_SIZE]-byte chunks needed for a payload. */
    fun chunkCount(payloadLength: Int): Int {
        require(payloadLength >= 0) { "payload length is negative: $payloadLength" }
        return (payloadLength + CHUNK_SIZE - 1) / CHUNK_SIZE
    }

    /** A two-byte status word. */
    fun statusWord(sw: Int): ByteArray =
        byteArrayOf(((sw ushr 8) and 0xFF).toByte(), (sw and 0xFF).toByte())

    /** Writes the low 32 bits of [value] as big-endian bytes. */
    fun putUInt32(buffer: ByteArray, offset: Int, value: Long) {
        buffer[offset] = ((value ushr 24) and 0xFF).toByte()
        buffer[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        buffer[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        buffer[offset + 3] = (value and 0xFF).toByte()
    }

    /** Reads four big-endian bytes as an unsigned 32-bit value. */
    fun getUInt32(buffer: ByteArray, offset: Int): Long =
        ((buffer[offset].toLong() and 0xFF) shl 24) or
            ((buffer[offset + 1].toLong() and 0xFF) shl 16) or
            ((buffer[offset + 2].toLong() and 0xFF) shl 8) or
            (buffer[offset + 3].toLong() and 0xFF)
}
