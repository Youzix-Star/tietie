package io.github.youzixstar.tietie.light

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToLong

/**
 * Optical modem for NekoShare's flashlight-to-light-sensor link.
 *
 * Manchester coded OOK: every bit occupies two equal halves,
 * 1 = ON then OFF and 0 = OFF then ON (torch level on sender,
 * brightness level on receiver). Each bit has a mid-bit edge and
 * stays DC balanced, so the receiver can recover the clock.
 *
 * Air frame (MSB first for every byte):
 * preamble AA AA AA (24 alternating bits for clock lock)
 * sync     7E
 * length   1 byte (payload size, 1..MAX_FRAME_PAYLOAD)
 * payload  length bytes
 * crc16    2 bytes (CRC-16/CCITT-FALSE over payload)
 */
object LightModem {

    /** Duration of one Manchester half-bit. One data bit takes twice this. */
    const val HALF_BIT_MS = 80L

    /** Dark gap between repeated frames so the receiver drops lock and re-syncs. */
    const val FRAME_GAP_MS = 1100L

    const val PREAMBLE_BYTE = 0xAA
    const val SYNC_BYTE = 0x7E
    const val PREAMBLE_BYTES = 3

    fun encodeAirFrame(payload: ByteArray): ByteArray {
        require(payload.isNotEmpty() && payload.size <= LightProtocol.MAX_FRAME_PAYLOAD) {
            "invalid light payload size: " + payload.size
        }
        val head = PREAMBLE_BYTES + 2
        val out = ByteArray(head + payload.size + 2)
        repeat(PREAMBLE_BYTES) { out[it] = PREAMBLE_BYTE.toByte() }
        out[PREAMBLE_BYTES] = SYNC_BYTE.toByte()
        out[PREAMBLE_BYTES + 1] = (payload.size and 0xFF).toByte()
        payload.copyInto(out, head)
        val crc = LightProtocol.crc16(payload)
        out[head + payload.size] = ((crc ushr 8) and 0xFF).toByte()
        out[head + payload.size + 1] = (crc and 0xFF).toByte()
        return out
    }

    /**
     * Expands an air frame into Manchester half-bit levels.
     * true means torch ON (bright), false means OFF (dark).
     */
    fun encodeLevels(frame: ByteArray): BooleanArray {
        val out = BooleanArray(frame.size * 8 * 2)
        var index = 0
        for (byte in frame) {
            for (bit in 7 downTo 0) {
                val one = ((byte.toInt() shr bit) and 1) == 1
                if (one) {
                    out[index++] = true
                    out[index++] = false
                } else {
                    out[index++] = false
                    out[index++] = true
                }
            }
        }
        return out
    }

    /** Decodes a validated payload back out of an air frame, or null when malformed. */
    fun decodeAirFrame(frame: ByteArray): ByteArray? {
        val head = PREAMBLE_BYTES + 2
        if (frame.size < head + 2) return null
        if ((frame[PREAMBLE_BYTES].toInt() and 0xFF) != SYNC_BYTE) return null
        val len = frame[PREAMBLE_BYTES + 1].toInt() and 0xFF
        if (len !in 1..LightProtocol.MAX_FRAME_PAYLOAD) return null
        if (frame.size != head + len + 2) return null
        val payload = frame.copyOfRange(head, head + len)
        val crc = ((frame[head + len].toInt() and 0xFF) shl 8) or
            (frame[head + len + 1].toInt() and 0xFF)
        return if (crc == LightProtocol.crc16(payload)) payload else null
    }
}
