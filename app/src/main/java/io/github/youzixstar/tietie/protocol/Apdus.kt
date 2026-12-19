package io.github.youzixstar.tietie.protocol

/**
 * Encoding and decoding of the short APDUs used by TieTie Link v1.
 *
 * Command shape: `CLA INS P1 P2 Lc [data]`. Response shape: `[data] SW1 SW2`.
 */
object Apdus {

    const val SELECT_CLA = 0x00
    const val SELECT_INS = 0xA4
    const val SELECT_P1 = 0x04
    const val SELECT_P2 = 0x00

    /** Standard SELECT by AID, without an Le byte. */
    fun selectAid(aid: ByteArray): ByteArray {
        require(aid.isNotEmpty() && aid.size <= 255) { "AID must be 1..255 bytes" }
        val out = ByteArray(5 + aid.size)
        out[0] = SELECT_CLA.toByte()
        out[1] = SELECT_INS.toByte()
        out[2] = SELECT_P1.toByte()
        out[3] = SELECT_P2.toByte()
        out[4] = aid.size.toByte()
        aid.copyInto(out, 5)
        return out
    }

    /** Builds a proprietary command; always includes Lc (0 for no data). */
    fun command(ins: Int, p1: Int, p2: Int, data: ByteArray?): ByteArray {
        val length = data?.size ?: 0
        require(length <= 255) { "short APDU data is limited to 255 bytes" }
        val out = ByteArray(5 + length)
        out[0] = Protocol.CLA_PROPRIETARY.toByte()
        out[1] = ins.toByte()
        out[2] = p1.toByte()
        out[3] = p2.toByte()
        out[4] = length.toByte()
        if (length > 0) {
            data!!.copyInto(out, 5)
        }
        return out
    }

    /** Builds a command whose P1P2 carry a 16-bit big-endian sequence number. */
    fun commandWithSequence(ins: Int, sequence: Int, data: ByteArray?): ByteArray {
        require(sequence in 0..0xFFFF) { "sequence out of range: $sequence" }
        return command(ins, (sequence ushr 8) and 0xFF, sequence and 0xFF, data)
    }

    /** Parses a command APDU (4-byte header without Lc is also accepted). */
    fun parse(commandApdu: ByteArray): ParsedCommand {
        require(commandApdu.size >= 4) { "APDU header is incomplete" }
        val cla = commandApdu[0].toInt() and 0xFF
        val ins = commandApdu[1].toInt() and 0xFF
        val p1 = commandApdu[2].toInt() and 0xFF
        val p2 = commandApdu[3].toInt() and 0xFF

        var data = ByteArray(0)
        if (commandApdu.size >= 5) {
            val lc = commandApdu[4].toInt() and 0xFF
            require(commandApdu.size >= 5 + lc) { "APDU data is truncated" }
            data = commandApdu.copyOfRange(5, 5 + lc)
        }
        return ParsedCommand(cla, ins, p1, p2, data)
    }

    /** Status word of a response (`data + SW1 SW2`). */
    fun sw(response: ByteArray): Int {
        require(response.size >= 2) { "response is incomplete" }
        return ((response[response.size - 2].toInt() and 0xFF) shl 8) or
            (response[response.size - 1].toInt() and 0xFF)
    }

    /** Response data without its trailing status word. */
    fun data(response: ByteArray): ByteArray {
        require(response.size >= 2) { "response is incomplete" }
        return response.copyOfRange(0, response.size - 2)
    }

    /** Appends a trailing status word to response data. */
    fun withSw(data: ByteArray?, sw: Int): ByteArray {
        val length = data?.size ?: 0
        val out = ByteArray(length + 2)
        if (length > 0) {
            data!!.copyInto(out, 0)
        }
        out[length] = ((sw ushr 8) and 0xFF).toByte()
        out[length + 1] = (sw and 0xFF).toByte()
        return out
    }

    /** Uppercase hex string of [bytes] without separators ("" for empty input). */
    fun hex(bytes: ByteArray?): String {
        if (bytes == null) return "null"
        if (bytes.isEmpty()) return ""
        val digits = "0123456789ABCDEF"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val value = bytes[i].toInt() and 0xFF
            out[i * 2] = digits[value ushr 4]
            out[i * 2 + 1] = digits[value and 0x0F]
        }
        return String(out)
    }

    /** Decoded command header and data. */
    data class ParsedCommand(
        val cla: Int,
        val ins: Int,
        val p1: Int,
        val p2: Int,
        val data: ByteArray,
    )
}
