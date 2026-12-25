package io.github.youzixstar.tietie.mutualshare

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.Random
import java.util.zip.CRC32

/**
 * Wire-format constants, models and codecs for the Mutual Transfer Alliance
 * (MTA / CatShare) v1 sharing protocol used by Xiaomi, OPPO, vivo, OnePlus,
 * realme and other Chinese Android vendors.
 *
 * Clean-room Kotlin implementation written from the publicly documented
 * protocol behaviour (BLE service data, GATT JSON documents, WSS control
 * frames and HTTPS chunked ZIP downloads). No vendor APK code is used.
 */
object Mta {
    const val ADV_SERVICE_UUID = "00003331-0000-1000-8000-8123456789"
    const val GATT_SERVICE_UUID = "00009955-0000-1000-8000-00805f9b34fb"
    const val CHAR_STATUS_UUID = "00009954-0000-1000-8000-00805f9b34fb"
    const val CHAR_P2P_UUID = "00009953-0000-1000-8000-00805f9b34fb"

    const val NAME_FRAME_UUID = "00000100-0000-1000-8000-00805f9b34fb"
    const val NAME_FRAME_UUID_CATSHARE = "0000ffff-0000-1000-8000-00805f9b34fb"
    private const val SIG_BASE_SUFFIX = "-0000-1000-8000-00805f9b34fb"

    /** Brand id we advertise; 0x00 means "vendor not declared" (third-party default). */
    const val DEFAULT_BRAND = 0x00

    /** bit0 = 5GHz capable, bit1 = ECDH + AES/CTR credential encryption capable. */
    const val DEFAULT_FLAGS = 0x03

    const val PROTOCOL_VERSION = 1
    const val THREAD_LIMIT = 5

    const val STATUS_OK = 1
    const val STATUS_INCOMPLETE = 2
    const val STATUS_TERMINATED = 3

    const val REASON_USER_REFUSE = "user refuse"
    const val REASON_USER_INTERRUPT = "user interrupt"
    const val REASON_NO_RESPONSE = "no response"

    fun serviceDataUuid(flags: Int, brand: Int): String =
        String.format(Locale.US, "0000%04x", ((flags and 0xFF) shl 8) or (brand and 0xFF)) +
            "-0000-1000-8000-00805f9b34fb"

    /** Java `Random(now).nextLong()` as a decimal string (may be negative). */
    fun newTaskId(now: Long = System.currentTimeMillis()): String =
        Random(now).nextLong().toString()

    fun isAllHex(value: String, length: Int): Boolean =
        value.length == length && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    /** Device-level id: 16 lowercase hex characters (first half broadcast, last half in the name frame). */
    fun deviceIdPrefix(deviceId: String): ByteArray {
        val clean = deviceId.lowercase(Locale.US)
        require(isAllHex(clean, 16)) { "device id must be 16 hex chars" }
        return clean.take(6).toByteArray(Charsets.US_ASCII)
    }

    fun deviceIdSuffix(deviceId: String): ByteArray {
        val clean = deviceId.lowercase(Locale.US)
        require(isAllHex(clean, 16)) { "device id must be 16 hex chars" }
        return clean.takeLast(10).toByteArray(Charsets.US_ASCII)
    }

    /** Truncates a UTF-8 string to at most [max] bytes without splitting a code point. */
    fun utf8Truncate(text: String, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val chars = Character.charCount(cp)
            val bytes = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
            if (out.size() + bytes.size > max) break
            out.write(bytes)
            i += chars
        }
        return out.toByteArray()
    }

    /** 27-byte BLE scan-response name frame: 10 hex suffix + 15-byte name + 0x00 + 0x01. */
    fun buildNameFrame(deviceId: String, name: String): ByteArray {
        val out = ByteArray(27)
        deviceIdSuffix(deviceId).copyInto(out, 0)
        utf8Truncate(name, 15).copyInto(out, 10)
        out[25] = 0
        out[26] = 1
        return out
    }

    data class MainAdv(val flags: Int, val brand: Int, val prefix: String)

    fun parseMainAdv(uuid: String, value: ByteArray): MainAdv? {
        val lower = uuid.lowercase(Locale.US)
        if (lower == NAME_FRAME_UUID || lower == NAME_FRAME_UUID_CATSHARE) return null
        if (!lower.endsWith(SIG_BASE_SUFFIX) || !lower.startsWith("0000") || lower.length != 36) return null
        if (value.size != 6) return null
        val hex = lower.substring(4, 8)
        val code = hex.toIntOrNull(16) ?: return null
        val flags = (code ushr 8) and 0xFF
        val brand = code and 0xFF
        val prefix = String(value, Charsets.US_ASCII)
        if (!isAllHex(prefix, 6)) return null
        return MainAdv(flags, brand, prefix)
    }

    data class NameFrame(val prefix: String, val name: String)

    fun parseNameFrame(value: ByteArray): NameFrame? {
        if (value.size != 27) return null
        val onlyPrefix = value.copyOfRange(0, 10).all { b ->
            val c = (b.toInt() and 0xFF).toChar()
            c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' || c == '\u0000'
        }
        val prefix = if (onlyPrefix) String(value, 0, 10, Charsets.US_ASCII) else ""
        val nameBytes = value.copyOfRange(10, 25)
        val end = nameBytes.indexOf(0).let { if (it < 0) nameBytes.size else it }
        val name = String(nameBytes, 0, end, Charsets.UTF_8).trim()
        return NameFrame(prefix, name)
    }

    fun isAdvServiceUuid(uuid: String): Boolean =
        uuid.equals(ADV_SERVICE_UUID, ignoreCase = true)
}

// ---------------------------------------------------------------------------
// JSON documents exchanged over BLE GATT and WebSocket
// ---------------------------------------------------------------------------

data class MtaDeviceInfo(
    val state: Int = 0,
    val mac: String,
    val key: String? = null,
) {
    fun toJson(): String = buildJsonObject {
        put("state", state)
        put("mac", mac)
        if (!key.isNullOrEmpty()) put("key", key)
    }.toString()

    companion object {
        fun parse(text: String): MtaDeviceInfo? = parseObject(parseJsonObject(text))
        fun parseObject(obj: JsonObject?): MtaDeviceInfo? {
            obj ?: return null
            val mac = obj["mac"]?.stringOrNull() ?: return null
            return MtaDeviceInfo(
                state = obj["state"]?.intOrNullValue() ?: 0,
                mac = mac,
                key = obj["key"]?.stringOrNull()?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

data class MtaP2pInfo(
    val id: String,
    val ssid: String,
    val psk: String,
    val mac: String,
    val port: Int,
    val freq: Int = 0,
    val key: String? = null,
) {
    fun toJson(): String = buildJsonObject {
        put("id", id)
        put("ssid", ssid)
        put("psk", psk)
        put("mac", mac)
        put("port", port)
        if (freq > 0) put("freq", freq)
        if (!key.isNullOrEmpty()) put("key", key)
    }.toString()

    companion object {
        fun parse(text: String): MtaP2pInfo? = parseObject(parseJsonObject(text))
        fun parseObject(obj: JsonObject?): MtaP2pInfo? {
            obj ?: return null
            // Some vendors pad the GATT value with a binary preamble; callers normally
            // slice from the first '{'. Fields are still validated here.
            val ssid = obj["ssid"]?.stringOrNull() ?: return null
            val psk = obj["psk"]?.stringOrNull() ?: ""
            val mac = obj["mac"]?.stringOrNull() ?: ""
            val id = obj["id"]?.stringOrNull() ?: ""
            val port = obj["port"]?.intOrNullValue() ?: return null
            if (port !in 1..65535) return null
            val freq = obj["freq"]?.intOrNullValue() ?: 0
            return MtaP2pInfo(
                id = id,
                ssid = ssid,
                psk = psk,
                mac = mac,
                port = port,
                freq = freq,
                key = obj["key"]?.stringOrNull()?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

data class MtaFileEntry(
    val name: String,
    val mimeType: String = "*/*",
    val size: Long = 0,
)

data class MtaSendRequest(
    val taskId: String,
    val senderId: String,
    val senderName: String,
    val fileName: String,
    val fileCount: Int,
    val totalSize: Long,
    val mimeType: String = "*/*",
    val files: List<MtaFileEntry> = emptyList(),
    val catShareText: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("id", taskId)
        put("taskId", taskId)
        put("senderId", senderId)
        put("senderName", senderName)
        put("fileName", fileName)
        put("mimeType", mimeType)
        put("fileCount", fileCount)
        put("totalSize", totalSize)
        if (files.isNotEmpty()) {
            putJsonArray("file") {
                files.forEach { entry ->
                    add(buildJsonObject {
                        put("name", entry.name)
                        put("mimeType", entry.mimeType)
                        put("size", entry.size)
                    })
                }
            }
        }
        if (catShareText != null) put("catShareText", catShareText)
    }

    companion object {
        fun parse(obj: JsonObject): MtaSendRequest {
            val taskId = obj["taskId"]?.stringOrNull()?.takeIf { it.isNotEmpty() }
                ?: obj["id"]?.stringOrNull()
                ?: ""
            val files = obj["file"]?.let { element ->
                runCatching {
                    element.jsonArray.mapNotNull { item ->
                        val fo = item as? JsonObject ?: return@mapNotNull null
                        MtaFileEntry(
                            name = fo["name"]?.stringOrNull() ?: "",
                            mimeType = fo["mimeType"]?.stringOrNull() ?: "*/*",
                            size = fo["size"]?.longOrNullValue() ?: 0L,
                        )
                    }
                }.getOrDefault(emptyList())
            }.orEmpty()
            return MtaSendRequest(
                taskId = taskId,
                senderId = obj["senderId"]?.stringOrNull() ?: "",
                senderName = obj["senderName"]?.stringOrNull() ?: "Unknown",
                fileName = obj["fileName"]?.stringOrNull() ?: "",
                fileCount = obj["fileCount"]?.intOrNullValue() ?: 1,
                totalSize = obj["totalSize"]?.longOrNullValue() ?: 0L,
                mimeType = obj["mimeType"]?.stringOrNull() ?: "*/*",
                files = files,
                catShareText = obj["catShareText"]?.stringOrNull(),
            )
        }
    }
}

data class MtaStatus(
    val taskId: String,
    val type: Int,
    val reason: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("taskId", taskId)
        put("id", taskId)
        put("type", type)
        if (type == Mta.STATUS_TERMINATED && !reason.isNullOrEmpty()) put("reason", reason)
    }

    companion object {
        fun parse(obj: JsonObject): MtaStatus {
            val taskId = obj["taskId"]?.stringOrNull()?.takeIf { it.isNotEmpty() }
                ?: obj["id"]?.stringOrNull()
                ?: ""
            return MtaStatus(
                taskId = taskId,
                type = obj["type"]?.intOrNullValue() ?: 0,
                reason = obj["reason"]?.stringOrNull(),
            )
        }
    }
}

fun parseJsonObject(text: String): JsonObject? {
    var slice = text.trim()
    val start = slice.indexOf('{')
    if (start > 0) slice = slice.substring(start)
    val end = slice.lastIndexOf('}')
    if (end < 0) return null
    slice = slice.substring(0, end + 1)
    return runCatching { Json.parseToJsonElement(slice) as? JsonObject }.getOrNull()
}

private fun JsonElement.stringOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonElement.intOrNullValue(): Int? =
    (this as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

private fun JsonElement.longOrNullValue(): Long? =
    (this as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

// ---------------------------------------------------------------------------
// WSS text frames: type:id:name?json
// ---------------------------------------------------------------------------

data class MtaWsMessage(
    val type: String,
    val id: Int,
    val name: String,
    val payload: JsonObject? = null,
) {
    fun serialize(): String {
        val head = "$type:$id:$name"
        val body = payload?.toString()
        return if (body.isNullOrEmpty()) head else "$head?$body"
    }

    fun ack(payload: JsonObject? = null): MtaWsMessage =
        MtaWsMessage(TYPE_ACK, id, name, payload)

    companion object {
        const val TYPE_ACTION = "action"
        const val TYPE_ACK = "ack"

        const val NAME_VERSION = "versionNegotiation"
        const val NAME_SEND_REQUEST = "sendRequest"
        const val NAME_STATUS = "status"

        private val PATTERN = Regex("^(\\w+):(\\d+):(\\w+)(?:\\?(.*))?$", RegexOption.DOT_MATCHES_ALL)

        fun versionAction(seq: Int, version: Int = Mta.PROTOCOL_VERSION): MtaWsMessage =
            MtaWsMessage(
                TYPE_ACTION,
                seq,
                NAME_VERSION,
                buildJsonObject {
                    put("version", version)
                    putJsonArray("versions") { add(JsonPrimitive(version)) }
                },
            )

        fun sendRequestAction(seq: Int, request: MtaSendRequest): MtaWsMessage =
            MtaWsMessage(TYPE_ACTION, seq, NAME_SEND_REQUEST, request.toJson())

        fun statusAction(seq: Int, status: MtaStatus): MtaWsMessage =
            MtaWsMessage(TYPE_ACTION, seq, NAME_STATUS, status.toJson())

        fun parse(text: String): MtaWsMessage? {
            val match = PATTERN.matchEntire(text.trim()) ?: return null
            val type = match.groupValues[1]
            val id = match.groupValues[2].toIntOrNull() ?: return null
            val name = match.groupValues[3]
            val body = match.groupValues.getOrNull(4).orEmpty()
            val payload = if (body.isEmpty()) null else runCatching {
                Json.parseToJsonElement(body) as? JsonObject
            }.getOrNull()
            return MtaWsMessage(type, id, name, payload)
        }
    }
}

/** Atomic 1..9999 frame sequence shared by both directions (mirrors the vendor counter). */
class MtaFrameSeq(start: Int = 1) {
    private var value: Int = start.coerceIn(1, 9999)
    @Synchronized
    fun next(): Int {
        val current = value
        value = if (current >= 9999) 1 else current + 1
        return current
    }
}

// ---------------------------------------------------------------------------
// Crypto helpers: base64, P-256 ECDH, AES-256-CTR credential envelope
// ---------------------------------------------------------------------------

object MtaBase64 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size + 2) / 3 * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else -1
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else -1
            out.append(ALPHABET[b0 ushr 2])
            out.append(ALPHABET[((b0 and 0x03) shl 4) or (if (b1 >= 0) b1 ushr 4 else 0)])
            out.append(if (b1 >= 0) ALPHABET[((b1 and 0x0F) shl 2) or (if (b2 >= 0) b2 ushr 6 else 0)] else '=')
            out.append(if (b2 >= 0) ALPHABET[b2 and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    fun decode(text: String): ByteArray? {
        val clean = text.filterNot { it.isWhitespace() }
        if (clean.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (c in clean) {
            if (c == '=') break
            val v = ALPHABET.indexOf(c)
            if (v < 0) return null
            buffer = (buffer shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer ushr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}

object MtaZlib {
    /** Standard CRC-32 (IEEE 802.3), same polynomial as ZIP. */
    fun crc32(data: ByteArray, off: Int = 0, len: Int = data.size - off): Long {
        val crc = CRC32()
        crc.update(data, off, len)
        return crc.value
    }
}

object MtaZip {
    private const val SIG_LOCAL = 0x04034b50
    private const val SIG_CENTRAL = 0x02014b50
    private const val SIG_END = 0x06054b50
    private const val FLAG_UTF8 = 0x0800

    data class Source(
        val name: String,
        val size: Long,
        val crc: Long,
        val open: () -> InputStream,
    )

    /**
     * Writes a ZIP_STORED archive with entries named "1/<basename>", "2/<basename>" ...
     * (the MTA vendor receiver expects the numeric folder + basename layout).
     */
    fun write(output: java.io.OutputStream, sources: List<Source>) {
        val central = ByteArrayOutputStream()
        var offset = 0L
        sources.forEachIndexed { index, source ->
            val baseName = source.name.substringAfterLast('/').substringAfterLast('\\')
                .ifEmpty { "file_${index + 1}" }
            val entryName = "${index + 1}/$baseName"
            val nameBytes = entryName.toByteArray(Charsets.UTF_8)
            val local = ByteArrayOutputStream()
            local.le32(SIG_LOCAL)
            local.le16(20)
            local.le16(FLAG_UTF8)
            local.le16(0) // STORED
            local.le16(0)
            local.le16(0)
            local.le32(source.crc.toInt())
            local.le32(source.size.toInt())
            local.le32(source.size.toInt())
            local.le16(nameBytes.size)
            local.le16(0)
            local.write(nameBytes)
            output.write(local.toByteArray())
            var written = 0L
            source.open().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    written += n
                }
            }
            if (written != source.size) {
                throw IllegalStateException("file size changed while packing: ${source.name}")
            }
            offset += local.size().toLong() + source.size

            central.le32(SIG_CENTRAL)
            central.le16(20)
            central.le16(20)
            central.le16(FLAG_UTF8)
            central.le16(0)
            central.le16(0)
            central.le16(0)
            central.le32(source.crc.toInt())
            central.le32(source.size.toInt())
            central.le32(source.size.toInt())
            central.le16(nameBytes.size)
            central.le16(0)
            central.le16(0)
            central.le16(0)
            central.le16(0)
            central.le32(0)
            central.le32((offset - source.size - local.size()).toInt())
            central.write(nameBytes)
        }
        val centralBytes = central.toByteArray()
        output.write(centralBytes)
        val end = ByteArrayOutputStream()
        end.le32(SIG_END)
        end.le16(0)
        end.le16(0)
        end.le16(sources.size)
        end.le16(sources.size)
        end.le32(centralBytes.size)
        end.le32((offset).toInt())
        end.le16(0)
        output.write(end.toByteArray())
        output.flush()
    }

    /** Packs small in-memory files; convenient for text shares and tests. */
    fun packInMemory(files: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        write(out, files.map { (name, bytes) ->
            Source(name, bytes.size.toLong(), MtaZlib.crc32(bytes)) { bytes.inputStream() }
        })
        return out.toByteArray()
    }

    data class Extracted(val name: String, val bytes: Long)

    /**
     * Streams entries out of a ZIP archive. Entry names are reduced to their
     * basename (and sanitised by the caller before persisting) to prevent path
     * traversal from malicious archives.
     */
    fun unpack(input: InputStream, onEntry: (baseName: String, input: InputStream) -> Long): List<Extracted> {
        val result = ArrayList<Extracted>()
        java.util.zip.ZipInputStream(input).use { zip ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val baseName = entry.name.replace('\\', '/').substringAfterLast('/')
                    .trim().ifEmpty { "file" }
                var total = onEntry(baseName, NonClosingInputStream(zip))
                while (true) {
                    val n = zip.read(buffer)
                    if (n <= 0) break
                    total += n
                }
                zip.closeEntry()
                result.add(Extracted(baseName, total))
            }
        }
        return result
    }

    private fun ByteArrayOutputStream.le16(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.le32(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
        write((value ushr 16) and 0xFF)
        write((value ushr 24) and 0xFF)
    }

    private class NonClosingInputStream(private val delegate: InputStream) : InputStream() {
        override fun read(): Int = delegate.read()
        override fun read(b: ByteArray): Int = delegate.read(b)
        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
        override fun close() = Unit
    }
}

fun JsonObject.toPrettyString(): String = toString()
