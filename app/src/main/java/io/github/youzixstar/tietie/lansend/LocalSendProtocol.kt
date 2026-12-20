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
data class ErrorResponse(
    val message: String? = null,
)

/** A LocalSend text message request: a single small text file carrying an inline preview. */
fun isMessageRequest(files: Collection<FileMeta>): FileMeta? {
    val file = files.singleOrNull() ?: return null
    if (!file.fileType.startsWith("text/", ignoreCase = true)) return null
    val preview = file.preview ?: return null
    if (file.size !in 0L..LS_MAX_MESSAGE_BYTES.toLong()) return null
    if (preview.toByteArray(Charsets.UTF_8).size > LS_MAX_MESSAGE_BYTES) return null
    return file
}
