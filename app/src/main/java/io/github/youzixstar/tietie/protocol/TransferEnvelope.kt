package io.github.youzixstar.tietie.protocol

/**
 * Application envelope carried inside one TieTie Link v1 payload.
 *
 * The link layer exchanges one opaque payload (up to [Protocol.MAX_PAYLOAD]
 * bytes) per direction per tap. This envelope multiplexes three kinds of
 * application data on top of it:
 *
 * - `NONE`: no user content, only an acknowledgement for the reverse direction.
 * - `TEXT`: a UTF-8 text message (up to the app's 16 KiB text limit).
 * - `FILE`: one chunk of a file transfer (at most [MAX_FILE_CHUNK] bytes).
 * - `HOTSPOT`: a local-only Wi-Fi hotspot invite (kind 3), consumed by the app
 *   to auto-join the peer's hotspot instead of being saved as text.
 *
 * Every envelope also carries an acknowledgement (`ack`): the sender tells the
 * peer how many bytes of the peer's current file transfer it has already
 * written. Both sides exchange an envelope in the same tap, so file chunks
 * advance one chunk per tap while acknowledgements reconcile lost or rejected
 * chunks on the next tap.
 *
 * Wire layout (big-endian):
 * ```
 * 0..3    magic "TTE1"
 * 4       kind (0 NONE, 1 TEXT, 2 FILE, 3 HOTSPOT)
 * 5       version (1)
 * 6..13   ack.transferId (int64)
 * 14..21  ack.offset (int64, >= 0)
 * 22..    kind-specific payload
 *   TEXT: UTF-8 bytes
 *   FILE: transferId(8) totalSize(8) offset(8) nameLen(2) name(nameLen) chunkData(...)
 *   HOTSPOT: see [encodeHotspot] (fixed 7-byte header + 4 variable UTF-8 fields)
 * ```
 */
object TransferEnvelope {

    const val VERSION = 1
    const val KIND_NONE = 0
    const val KIND_TEXT = 1
    const val KIND_FILE = 2
    const val KIND_HOTSPOT = 3

    const val HEADER_SIZE = 22
    const val FILE_META_SIZE = 26
    const val MAX_NAME_BYTES = 255

    const val HOTSPOT_META_SIZE = 7
    const val MAX_SSID_BYTES = 64
    const val MAX_PSK_BYTES = 63
    const val MIN_PSK_BYTES = 8
    const val MAX_HOST_NAME_BYTES = 64
    const val MAX_IP_HINT_BYTES = 45

    enum class HotspotSecurity(val wireCode: Int) {
        OPEN(0),
        WPA2(1),
        WPA3(2),
        ;

        companion object {
            fun fromWireCode(code: Int): HotspotSecurity? = entries.firstOrNull { it.wireCode == code }
        }
    }

    /**
     * Largest file chunk carried by one envelope: the 64 KiB protocol payload
     * minus envelope/file headers and the longest allowed file name.
     */
    const val MAX_FILE_CHUNK = Protocol.MAX_PAYLOAD - HEADER_SIZE - FILE_META_SIZE - MAX_NAME_BYTES

    private val MAGIC = byteArrayOf(0x54, 0x54, 0x45, 0x31) // "TTE1"

    data class Ack(val transferId: Long, val offset: Long)

    sealed interface Payload {
        data object None : Payload
        data class Text(val text: String) : Payload
        data class FileChunk(
            val transferId: Long,
            val name: String,
            val totalSize: Long,
            val offset: Long,
            val data: ByteArray,
        ) : Payload

        data class HotspotInvite(
            val ssid: String,
            val passphrase: String,
            val security: HotspotSecurity,
            val port: Int,
            val hostName: String = "",
            val hostIpHint: String = "",
        ) : Payload
    }

    data class Envelope(val ack: Ack, val payload: Payload)

    fun encode(envelope: Envelope): ByteArray {
        val ack = envelope.ack
        require(ack.offset >= 0) { "ack offset is negative" }

        val kind: Int
        val body: ByteArray
        when (val payload = envelope.payload) {
            Payload.None -> {
                kind = KIND_NONE
                body = ByteArray(0)
            }

            is Payload.Text -> {
                val textBytes = payload.text.toByteArray(Charsets.UTF_8)
                require(HEADER_SIZE + textBytes.size <= Protocol.MAX_PAYLOAD) {
                    "text payload is too large"
                }
                kind = KIND_TEXT
                body = textBytes
            }

            is Payload.FileChunk -> {
                val nameBytes = payload.name.toByteArray(Charsets.UTF_8)
                require(nameBytes.isNotEmpty() && nameBytes.size <= MAX_NAME_BYTES) {
                    "invalid file name"
                }
                require(payload.totalSize > 0) { "file size must be positive" }
                require(payload.offset >= 0 && payload.offset <= payload.totalSize) {
                    "invalid file offset"
                }
                require(payload.data.isNotEmpty()) { "empty file chunk" }
                require(payload.data.size <= MAX_FILE_CHUNK) { "file chunk is too large" }
                require(payload.offset + payload.data.size <= payload.totalSize) {
                    "file chunk exceeds file size"
                }

                val out = ByteArray(FILE_META_SIZE + nameBytes.size + payload.data.size)
                putLong(out, 0, payload.transferId)
                putLong(out, 8, payload.totalSize)
                putLong(out, 16, payload.offset)
                out[24] = ((nameBytes.size ushr 8) and 0xFF).toByte()
                out[25] = (nameBytes.size and 0xFF).toByte()
                nameBytes.copyInto(out, 26)
                payload.data.copyInto(out, 26 + nameBytes.size)
                kind = KIND_FILE
                body = out
            }

            is Payload.HotspotInvite -> {
                kind = KIND_HOTSPOT
                body = encodeHotspot(payload)
            }
        }

        val total = HEADER_SIZE + body.size
        require(total <= Protocol.MAX_PAYLOAD) { "envelope exceeds protocol payload limit" }
        val out = ByteArray(total)
        MAGIC.copyInto(out, 0)
        out[4] = kind.toByte()
        out[5] = VERSION.toByte()
        putLong(out, 6, ack.transferId)
        putLong(out, 14, ack.offset)
        body.copyInto(out, HEADER_SIZE)
        return out
    }

    /** True when [bytes] start with the TieTie envelope magic. */
    fun looksLikeEnvelope(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == MAGIC[0] &&
            bytes[1] == MAGIC[1] &&
            bytes[2] == MAGIC[2] &&
            bytes[3] == MAGIC[3]

    /**
     * Decodes an envelope, or returns `null` when [bytes] is not a valid
     * envelope. Callers should use [looksLikeEnvelope] to distinguish legacy
     * plain-text payloads from corrupted envelopes.
     */
    fun decodeOrNull(bytes: ByteArray): Envelope? {
        if (bytes.size < HEADER_SIZE || !looksLikeEnvelope(bytes)) return null
        val kind = bytes[4].toInt() and 0xFF
        val version = bytes[5].toInt() and 0xFF
        if (version != VERSION) return null
        val ackId = getLong(bytes, 6)
        val ackOffset = getLong(bytes, 14)
        if (ackOffset < 0) return null
        val ack = Ack(ackId, ackOffset)

        return when (kind) {
            KIND_NONE -> {
                if (bytes.size != HEADER_SIZE) return null
                Envelope(ack, Payload.None)
            }

            KIND_TEXT -> {
                val text = String(bytes, HEADER_SIZE, bytes.size - HEADER_SIZE, Charsets.UTF_8)
                Envelope(ack, Payload.Text(text))
            }

            KIND_FILE -> decodeFile(ack, bytes)

            KIND_HOTSPOT -> decodeHotspot(ack, bytes)

            else -> null
        }
    }

    private fun encodeHotspot(invite: Payload.HotspotInvite): ByteArray {
        val ssidBytes = invite.ssid.toByteArray(Charsets.UTF_8)
        val pskBytes = invite.passphrase.toByteArray(Charsets.UTF_8)
        val nameBytes = invite.hostName.toByteArray(Charsets.UTF_8)
        val ipBytes = invite.hostIpHint.toByteArray(Charsets.UTF_8)
        require(ssidBytes.size in 1..MAX_SSID_BYTES) { "invalid hotspot ssid length" }
        require(pskBytes.size <= MAX_PSK_BYTES) { "hotspot passphrase too long" }
        require(invite.security == HotspotSecurity.OPEN || pskBytes.size >= MIN_PSK_BYTES) {
            "secured hotspot passphrase must be at least $MIN_PSK_BYTES bytes"
        }
        require(invite.port in 1..65535) { "invalid hotspot http port" }
        require(nameBytes.size <= MAX_HOST_NAME_BYTES) { "hotspot host name too long" }
        require(ipBytes.size <= MAX_IP_HINT_BYTES) { "hotspot ip hint too long" }

        val out = ByteArray(HOTSPOT_META_SIZE + ssidBytes.size + pskBytes.size + nameBytes.size + ipBytes.size)
        out[0] = ssidBytes.size.toByte()
        out[1] = pskBytes.size.toByte()
        out[2] = invite.security.wireCode.toByte()
        out[3] = ((invite.port ushr 8) and 0xFF).toByte()
        out[4] = (invite.port and 0xFF).toByte()
        out[5] = nameBytes.size.toByte()
        out[6] = ipBytes.size.toByte()
        var pos = HOTSPOT_META_SIZE
        ssidBytes.copyInto(out, pos); pos += ssidBytes.size
        pskBytes.copyInto(out, pos); pos += pskBytes.size
        nameBytes.copyInto(out, pos); pos += nameBytes.size
        ipBytes.copyInto(out, pos)
        return out
    }

    private fun decodeHotspot(ack: Ack, bytes: ByteArray): Envelope? {
        val base = HEADER_SIZE
        if (bytes.size < base + HOTSPOT_META_SIZE) return null
        val ssidLen = bytes[base].toInt() and 0xFF
        val pskLen = bytes[base + 1].toInt() and 0xFF
        val security = HotspotSecurity.fromWireCode(bytes[base + 2].toInt() and 0xFF) ?: return null
        val port = ((bytes[base + 3].toInt() and 0xFF) shl 8) or (bytes[base + 4].toInt() and 0xFF)
        val nameLen = bytes[base + 5].toInt() and 0xFF
        val ipLen = bytes[base + 6].toInt() and 0xFF

        val expectedSize = base + HOTSPOT_META_SIZE + ssidLen + pskLen + nameLen + ipLen
        if (bytes.size != expectedSize) return null
        if (ssidLen !in 1..MAX_SSID_BYTES || pskLen > MAX_PSK_BYTES) return null
        if (security != HotspotSecurity.OPEN && pskLen < MIN_PSK_BYTES) return null
        if (port !in 1..65535 || nameLen > MAX_HOST_NAME_BYTES || ipLen > MAX_IP_HINT_BYTES) return null

        var pos = base + HOTSPOT_META_SIZE
        val ssid = String(bytes, pos, ssidLen, Charsets.UTF_8); pos += ssidLen
        val psk = String(bytes, pos, pskLen, Charsets.UTF_8); pos += pskLen
        val hostName = String(bytes, pos, nameLen, Charsets.UTF_8); pos += nameLen
        val ipHint = String(bytes, pos, ipLen, Charsets.UTF_8)
        if (ssid.isEmpty()) return null
        return Envelope(ack, Payload.HotspotInvite(ssid, psk, security, port, hostName, ipHint))
    }

    private fun decodeFile(ack: Ack, bytes: ByteArray): Envelope? {
        val base = HEADER_SIZE
        if (bytes.size < base + FILE_META_SIZE) return null
        val transferId = getLong(bytes, base)
        val totalSize = getLong(bytes, base + 8)
        val offset = getLong(bytes, base + 16)
        val nameLength = ((bytes[base + 24].toInt() and 0xFF) shl 8) or
            (bytes[base + 25].toInt() and 0xFF)
        if (nameLength !in 1..MAX_NAME_BYTES) return null
        val dataStart = base + FILE_META_SIZE + nameLength
        if (dataStart > bytes.size) return null
        val dataLength = bytes.size - dataStart
        if (totalSize <= 0 || offset < 0 || offset > totalSize) return null
        if (dataLength == 0 || dataLength > MAX_FILE_CHUNK) return null
        if (offset + dataLength > totalSize) return null
        val name = String(bytes, base + FILE_META_SIZE, nameLength, Charsets.UTF_8)
        if (name.isEmpty()) return null
        val data = bytes.copyOfRange(dataStart, bytes.size)
        return Envelope(ack, Payload.FileChunk(transferId, name, totalSize, offset, data))
    }

    private fun putLong(buffer: ByteArray, offset: Int, value: Long) {
        buffer[offset] = (value ushr 56).toByte()
        buffer[offset + 1] = (value ushr 48).toByte()
        buffer[offset + 2] = (value ushr 40).toByte()
        buffer[offset + 3] = (value ushr 32).toByte()
        buffer[offset + 4] = (value ushr 24).toByte()
        buffer[offset + 5] = (value ushr 16).toByte()
        buffer[offset + 6] = (value ushr 8).toByte()
        buffer[offset + 7] = value.toByte()
    }

    private fun getLong(buffer: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (buffer[offset + i].toLong() and 0xFF)
        }
        return value
    }
}
