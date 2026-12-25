package io.github.youzixstar.tietie.lansend

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/** A reachable LocalSend peer. */
data class LocalSendTarget(
    val ip: String,
    val port: Int,
    val protocol: String,
    val fingerprint: String = "",
) {
    val https: Boolean get() = protocol.equals("https", ignoreCase = true)
}

sealed interface PrepareResult {
    data class Accepted(val sessionId: String, val files: Map<String, String>) : PrepareResult
    data object NoContent : PrepareResult
    data class PinRequired(val invalid: Boolean) : PrepareResult
    data class Failed(val code: Int, val message: String?) : PrepareResult
}

sealed interface UploadResult {
    data object Done : UploadResult
    data object Cancelled : UploadResult
    data class Failed(val code: Int, val message: String?) : UploadResult
}

sealed interface PrepareDownloadResult {
    data class Ready(
        val sessionId: String,
        val info: LocalSendDeviceInfo,
        val files: Map<String, FileMeta>,
    ) : PrepareDownloadResult

    data class PinRequired(val invalid: Boolean) : PrepareDownloadResult
    data class Failed(val code: Int, val message: String?) : PrepareDownloadResult
}

private class UploadCancelledException : Exception()

/**
 * Minimal LocalSend v2 HTTP/HTTPS client. HTTPS presents our self-signed
 * client certificate (required by LocalSend's mTLS server) and pins the
 * peer certificate to the fingerprint announced during discovery.
 */
class LocalSendClient(private val identity: LocalSendIdentity) {
    private val factories = ConcurrentHashMap<String, SSLSocketFactory>()

    private fun factoryFor(target: LocalSendTarget): SSLSocketFactory {
        val expected = target.fingerprint.takeIf { LocalSendTls.isCertFingerprint(it) }
        val key = expected?.uppercase() ?: "any"
        return factories.getOrPut(key) {
            LocalSendTls.sslSocketFactory(identity, expected ?: target.fingerprint)
        }
    }

    private fun baseUrl(target: LocalSendTarget): String {
        val scheme = if (target.https) "https" else "http"
        val host = if (target.ip.contains(':') && !target.ip.startsWith("[")) {
            "[${target.ip}]"
        } else {
            target.ip
        }
        return "$scheme://$host:${target.port}/api/localsend/v2"
    }

    private fun openConnection(
        target: LocalSendTarget,
        method: String,
        path: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        onConnection: ((HttpURLConnection) -> Unit)?,
    ): HttpURLConnection {
        val connection = URL(baseUrl(target) + path).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        connection.useCaches = false
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Connection", "close")
        if (target.https) {
            val https = connection as HttpsURLConnection
            https.sslSocketFactory = factoryFor(target)
            https.hostnameVerifier = HostnameVerifier { _, _ -> true }
        }
        onConnection?.invoke(connection)
        return connection
    }

    private fun readBody(connection: HttpURLConnection): String {
        return try {
            val stream = if (connection.responseCode in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }
            stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun errorMessage(body: String): String? {
        if (body.isBlank()) return null
        return try {
            LocalSendJson.decodeFromString<ErrorResponse>(body).message?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            body.take(200)
        }
    }

    /** Registers this device with a peer, which is how LocalSend answers announcements. */
    fun register(target: LocalSendTarget, info: LocalSendDeviceInfo): LocalSendDeviceInfo? {
        val body = LocalSendJson.encodeToString(info.copy(announce = null)).toByteArray(Charsets.UTF_8)
        val connection = openConnection(target, "POST", "/register", 3000, 4000, null)
        try {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            val text = readBody(connection)
            if (code != 200) return null
            return runCatching { LocalSendJson.decodeFromString<LocalSendDeviceInfo>(text) }.getOrNull()
        } finally {
            connection.disconnect()
        }
    }

    fun prepareUpload(
        target: LocalSendTarget,
        request: PrepareUploadRequest,
        pin: String?,
        onConnection: (HttpURLConnection) -> Unit,
    ): PrepareResult {
        val body = LocalSendJson.encodeToString(request).toByteArray(Charsets.UTF_8)
        val query = if (!pin.isNullOrEmpty()) {
            "?pin=" + URLEncoder.encode(pin, "UTF-8")
        } else {
            ""
        }
        // No read timeout: the receiver may wait for its user to accept the request.
        val connection = openConnection(target, "POST", "/prepare-upload$query", 5000, 0, onConnection)
        try {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            val text = readBody(connection)
            return when (code) {
                200 -> {
                    try {
                        val parsed = LocalSendJson.decodeFromString<PrepareUploadResponse>(text)
                        PrepareResult.Accepted(parsed.sessionId, parsed.files)
                    } catch (_: Exception) {
                        PrepareResult.Failed(200, "响应无效")
                    }
                }
                204 -> PrepareResult.NoContent
                401 -> PrepareResult.PinRequired(invalid = !pin.isNullOrEmpty())
                else -> PrepareResult.Failed(code, errorMessage(text))
            }
        } finally {
            connection.disconnect()
        }
    }

    fun upload(
        target: LocalSendTarget,
        sessionId: String,
        fileId: String,
        token: String,
        size: Long,
        openStream: () -> InputStream?,
        onProgress: (Long) -> Unit,
        isCancelled: () -> Boolean,
        onConnection: (HttpURLConnection) -> Unit,
    ): UploadResult {
        val query = "?sessionId=" + URLEncoder.encode(sessionId, "UTF-8") +
            "&fileId=" + URLEncoder.encode(fileId, "UTF-8") +
            "&token=" + URLEncoder.encode(token, "UTF-8")
        val connection = openConnection(target, "POST", "/upload$query", 5000, 60000, onConnection)
        try {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setFixedLengthStreamingMode(size)
            val input = openStream() ?: throw IOException("无法读取文件")
            input.use { stream ->
                connection.outputStream.use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var sent = 0L
                    while (true) {
                        if (isCancelled()) throw UploadCancelledException()
                        val read = stream.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        if (sent + read > size) throw IOException("文件大小已变化")
                        out.write(buffer, 0, read)
                        sent += read
                        onProgress(sent)
                    }
                    if (sent != size) throw IOException("文件大小已变化")
                }
            }
            val code = connection.responseCode
            val text = readBody(connection)
            return if (code == 200) UploadResult.Done else UploadResult.Failed(code, errorMessage(text))
        } catch (_: UploadCancelledException) {
            connection.disconnect()
            return UploadResult.Cancelled
        } catch (e: IOException) {
            if (isCancelled()) return UploadResult.Cancelled
            throw e
        } finally {
            connection.disconnect()
        }
    }

    /** Starts (or resumes) a reverse-download session against a peer with `download=true`. */
    fun prepareDownload(
        target: LocalSendTarget,
        pin: String? = null,
        sessionId: String? = null,
    ): PrepareDownloadResult {
        val params = buildList {
            if (!pin.isNullOrEmpty()) add("pin=" + URLEncoder.encode(pin, "UTF-8"))
            if (!sessionId.isNullOrEmpty()) add("sessionId=" + URLEncoder.encode(sessionId, "UTF-8"))
        }
        val path = "/prepare-download" + if (params.isEmpty()) "" else "?" + params.joinToString("&")
        val connection = openConnection(target, "POST", path, 5000, 30000, null)
        try {
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(0)
            connection.outputStream.close()
            val code = connection.responseCode
            val text = readBody(connection)
            return when (code) {
                200 -> {
                    try {
                        val parsed = LocalSendJson.decodeFromString<PrepareDownloadResponse>(text)
                        PrepareDownloadResult.Ready(parsed.sessionId, parsed.info, parsed.files)
                    } catch (_: Exception) {
                        PrepareDownloadResult.Failed(200, "响应无效")
                    }
                }
                401 -> PrepareDownloadResult.PinRequired(invalid = !pin.isNullOrEmpty())
                else -> PrepareDownloadResult.Failed(code, errorMessage(text))
            }
        } finally {
            connection.disconnect()
        }
    }

    /** Streams one file from `/api/localsend/v2/download` into the stream from [openSink]. */
    fun download(
        target: LocalSendTarget,
        sessionId: String,
        fileId: String,
        openSink: () -> java.io.OutputStream?,
        onProgress: (Long) -> Unit,
        isCancelled: () -> Boolean,
        onConnection: (HttpURLConnection) -> Unit,
    ): UploadResult {
        val query = "?sessionId=" + URLEncoder.encode(sessionId, "UTF-8") +
            "&fileId=" + URLEncoder.encode(fileId, "UTF-8")
        val connection = openConnection(target, "GET", "/download$query", 5000, 60000, onConnection)
        try {
            if (isCancelled()) throw UploadCancelledException()
            val code = connection.responseCode
            if (code != 200) {
                val text = readBody(connection)
                return UploadResult.Failed(code, errorMessage(text))
            }
            val sink = openSink() ?: throw IOException("无法写入文件")
            sink.use { out ->
                connection.inputStream.use { stream ->
                    val buffer = ByteArray(64 * 1024)
                    var got = 0L
                    while (true) {
                        if (isCancelled()) throw UploadCancelledException()
                        val read = stream.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        out.write(buffer, 0, read)
                        got += read
                        onProgress(got)
                    }
                }
            }
            return UploadResult.Done
        } catch (_: UploadCancelledException) {
            return UploadResult.Cancelled
        } catch (e: IOException) {
            if (isCancelled()) return UploadResult.Cancelled
            throw e
        } finally {
            connection.disconnect()
        }
    }

    fun cancel(target: LocalSendTarget, sessionId: String) {
        val path = "/cancel?sessionId=" + URLEncoder.encode(sessionId, "UTF-8")
        val connection = openConnection(target, "POST", path, 3000, 3000, null)
        try {
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(0)
            connection.outputStream.close()
            connection.responseCode
        } catch (_: Exception) {
            // Best effort.
        } finally {
            connection.disconnect()
        }
    }
}
