package io.github.youzixstar.tietie.lansend

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** LocalSend protocol version we speak (v2.x wire format is compatible). */
const val LS_PROTOCOL_VERSION = "2.2"

/** LocalSend's default HTTP server port and UDP multicast port. */
const val LS_DEFAULT_PORT = 53317

/** LocalSend's default IPv4 multicast group. */
const val LS_MULTICAST_GROUP = "224.0.0.167"

/** Largest text message LocalSend accepts inline in a prepare-upload preview. */
const val LS_MAX_MESSAGE_BYTES = 16 * 1024

val LocalSendJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    isLenient = true
    coerceInputValues = true
}

/**
 * Device description used by LocalSend v2 announcements, register requests and
 * prepare-upload requests. Responses omit [port]/[protocol], so both carry
 * defaults when decoding them. [announce] is only set on multicast announcements.
 */
@Serializable
data class LocalSendDeviceInfo(
    val alias: String,
    val version: String = LS_PROTOCOL_VERSION,
    val deviceModel: String? = null,
    val deviceType: String? = "mobile",
    val fingerprint: String,
    val port: Int = LS_DEFAULT_PORT,
    val protocol: String = "http",
    val download: Boolean = false,
    val announce: Boolean? = null,
) {
    val usesHttps: Boolean get() = protocol.equals("https", ignoreCase = true)
}

@Serializable
data class FileMetadata(
    val modified: String? = null,
    val accessed: String? = null,
)

@Serializable
data class FileMeta(
    val id: String = "",
    val fileName: String = "",
    val size: Long = 0L,
    val fileType: String = "application/octet-stream",
    val sha256: String? = null,
    val preview: String? = null,
    val metadata: FileMetadata? = null,
)

@Serializable
data class PrepareUploadRequest(
    val info: LocalSendDeviceInfo,
    val files: Map<String, FileMeta>,
)

@Serializable
data class PrepareUploadResponse(
    val sessionId: String,
    val files: Map<String, String>,
)

@Serializable
data class PrepareDownloadResponse(
    val info: LocalSendDeviceInfo,
    val sessionId: String,
    val files: Map<String, FileMeta>,
)

@Serializable
data class ErrorResponse(
    val message: String? = null,
)

/** Content provider for LocalSend's reverse download API (sections 5.1–5.3). */
interface LinkShareProvider {
    fun files(): Map<String, FileMeta>
    fun openFile(fileId: String): java.io.InputStream?
}

/** Streams an input into SHA-256 hex (uppercase, matching [sha256Hex]). */
internal fun sha256OfStream(input: java.io.InputStream): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    input.use { stream ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            if (read > 0) digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { String.format(java.util.Locale.US, "%02X", it.toInt() and 0xFF) }
}

internal data class ManualAddressCandidate(
    val host: String,
    val port: Int,
    val protocolHint: String? = null,
)

/**
 * Parses manual discovery input the way upstream LocalSend's address dialog does:
 * a full IPv4/IPv6 address (with optional port or http(s):// prefix), or a `#尾段`
 * hashtag like `#23` resolved against local `192.168.x` prefixes.
 */
internal fun resolveManualCandidates(
    raw: String,
    localPrefixes: Collection<String>,
    defaultPort: Int = LS_DEFAULT_PORT,
): List<ManualAddressCandidate> {
    var text = raw.trim()
    if (text.isEmpty()) return emptyList()
    var hint: String? = null
    when {
        text.startsWith("https://", ignoreCase = true) -> {
            hint = "https"
            text = text.substring(8)
        }
        text.startsWith("http://", ignoreCase = true) -> {
            hint = "http"
            text = text.substring(7)
        }
    }
    text = text.substringBefore('/').trim()

    val hashtag = text.removePrefix("#")
    if (hashtag.isNotEmpty() && hashtag.all { it.isDigit() } && (text.startsWith("#") || hashtag.length <= 3)) {
        val last = hashtag.toIntOrNull() ?: return emptyList()
        if (last !in 1..254) return emptyList()
        return localPrefixes.map { it.trim().removeSuffix(".") }.filter { prefix ->
            val parts = prefix.split('.')
            parts.size == 3 && parts.all { p -> p.toIntOrNull() in 0..255 }
        }.distinct().sorted().map { prefix -> ManualAddressCandidate("$prefix.$last", defaultPort, hint) }
    }

    val host: String
    var port = defaultPort
    if (text.startsWith("[")) {
        val end = text.indexOf(']')
        if (end < 0) return emptyList()
        host = text.substring(1, end)
        val rest = text.substring(end + 1)
        if (rest.startsWith(":")) {
            port = rest.substring(1).toIntOrNull() ?: return emptyList()
        } else if (rest.isNotEmpty()) {
            return emptyList()
        }
        if (!host.contains(':')) return emptyList()
    } else if (text.count { it == ':' } == 1) {
        val parts = text.split(':')
        host = parts[0].trim()
        port = parts[1].toIntOrNull() ?: return emptyList()
        if (!isIpv4(host)) return emptyList()
    } else if (isIpv4(text)) {
        host = text
    } else if (text.contains(':')) {
        host = text.substringBefore('%')
        if (!host.contains(':')) return emptyList()
    } else {
        return emptyList()
    }
    if (host.isEmpty() || port !in 1..65535) return emptyList()
    return listOf(ManualAddressCandidate(host, port, hint))
}

private fun isIpv4(value: String): Boolean {
    val parts = value.split('.')
    return parts.size == 4 && parts.all { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) && it.toInt() in 0..255 }
}

/** A LocalSend text message request: a single small text file carrying an inline preview. */
fun isMessageRequest(files: Collection<FileMeta>): FileMeta? {
    val file = files.singleOrNull() ?: return null
    if (!file.fileType.startsWith("text/", ignoreCase = true)) return null
    val preview = file.preview ?: return null
    if (file.size !in 0L..LS_MAX_MESSAGE_BYTES.toLong()) return null
    if (preview.toByteArray(Charsets.UTF_8).size > LS_MAX_MESSAGE_BYTES) return null
    return file
}
