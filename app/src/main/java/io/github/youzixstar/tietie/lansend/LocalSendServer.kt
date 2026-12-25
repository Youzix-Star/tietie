package io.github.youzixstar.tietie.lansend

import io.github.youzixstar.tietie.quietly
import kotlinx.serialization.encodeToString
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

interface LocalSendServerListener {
    fun localInfo(): LocalSendDeviceInfo

    /** Current reverse-download link share, or null when browser/download API is off. */
    fun linkShareProvider(): LinkShareProvider? = null

    /** True only while this phone is in receive mode and accepting transfers. */
    fun isReceiving(): Boolean

    fun onDeviceRegistered(ip: String, info: LocalSendDeviceInfo)

    /** Returns true if the message was accepted and stored (responds 204). */
    fun onMessageReceived(ip: String, info: LocalSendDeviceInfo, text: String, files: List<FileMeta>): Boolean

    fun onSessionStarted(sessionId: String, ip: String, info: LocalSendDeviceInfo, files: List<FileMeta>)

    fun onFileProgress(sessionId: String, fileId: String, bytes: Long)

    /** Moves/saves [tempFile]; returns false when saving failed. */
    fun onFileReceived(sessionId: String, file: FileMeta, tempFile: File): Boolean

    fun onFileFailed(sessionId: String, fileId: String, reason: String)

    fun onSessionFinished(sessionId: String)

    fun onSessionCancelled(sessionId: String)
}

private class HttpError(val code: Int, val reason: String, message: String) : Exception(message)

/**
 * Small hand-written HTTP/1.1 server for LocalSend's receiver API.
 *
 * Uploads may arrive with either Content-Length (our client) or chunked
 * transfer encoding (LocalSend's streaming reqwest client), so both body
 * framings are decoded while streaming straight to a temp file.
 */
class LocalSendServer(
    private val tmpDir: File,
    private val listener: LocalSendServerListener,
) {
    private class ServerFile(
        val meta: FileMeta,
        val token: String,
        var done: Boolean = false,
        var failed: Boolean = false,
        var tempFile: File? = null,
    )

    private class ActiveSession(
        val id: String,
        val ip: String,
        val files: Map<String, ServerFile>,
    ) {
        val busy: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val createdAt: Long = System.currentTimeMillis()
    }

    private val lock = Any()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val workers: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "tietie-lansend-http").apply { isDaemon = true }
    }

    @Volatile
    private var stopped = false

    private var serverSocket: ServerSocket? = null
    private var session: ActiveSession? = null

    /** Accepted reverse-download sessions (sessionId == client IP, as upstream). */
    private val downloadSessions = ConcurrentHashMap.newKeySet<String>()

    val port: Int get() = serverSocket?.localPort ?: 0

    /**
     * Binds [preferredPort] or the next free port up to [attempts] tries, then serves.
     * When [tlsIdentity] is given the listener is HTTPS with LocalSend's mTLS setup.
     */
    fun start(
        preferredPort: Int = LS_DEFAULT_PORT,
        attempts: Int = 12,
        tlsIdentity: LocalSendIdentity? = null,
    ): Int {
        var lastError: Exception? = null
        for (offset in 0 until attempts) {
            val candidate = if (preferredPort == 0) 0 else preferredPort + offset
            val socket: ServerSocket = if (tlsIdentity != null) {
                LocalSendTls.serverSocketFactory(tlsIdentity).createServerSocket()
            } else {
                ServerSocket()
            }
            try {
                if (socket is javax.net.ssl.SSLServerSocket) {
                    socket.wantClientAuth = true
                }
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(candidate))
                stopped = false
                serverSocket = socket
                Thread({ acceptLoop(socket) }, "tietie-lansend-accept").apply {
                    isDaemon = true
                    start()
                }
                return socket.localPort
            } catch (e: Exception) {
                lastError = e
                quietly { socket.close() }
            }
        }
        throw IOException("无法绑定端口", lastError)
    }

    fun stop() {
        stopped = true
        quietly { serverSocket?.close() }
        serverSocket = null
        for (socket in sockets.toList()) quietly { socket.close() }
        sockets.clear()
        downloadSessions.clear()
        synchronized(lock) {
            session?.let { cleanupTempFiles(it) }
            session = null
        }
        workers.shutdownNow()
    }

    /** Cancels the active upload session without notifying the listener (local stop). */
    fun cancelActiveSession() {
        synchronized(lock) {
            session?.let { cleanupTempFiles(it) }
            session = null
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!stopped) {
            val client = try {
                socket.accept()
            } catch (_: IOException) {
                if (stopped) break
                continue
            } catch (_: Exception) {
                if (stopped) break
                continue
            }
            sockets.add(client)
            try {
                workers.execute { handle(client) }
            } catch (_: Exception) {
                sockets.remove(client)
                quietly { client.close() }
            }
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 60_000
            socket.tcpNoDelay = true
            if (socket is javax.net.ssl.SSLSocket) socket.startHandshake()
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            try {
                handleRequest(input, output, socket)
            } catch (e: HttpError) {
                quietly {
                    respondJson(output, e.code, e.reason, ErrorResponse(e.message))
                }
            } catch (_: Exception) {
                quietly {
                    respondJson(output, 500, "Internal Server Error", ErrorResponse("Internal error"))
                }
            }
        } catch (_: Exception) {
            // Socket setup failed; nothing to answer.
        } finally {
            sockets.remove(socket)
            quietly { socket.close() }
        }
    }

    private fun handleRequest(input: InputStream, output: OutputStream, socket: Socket) {
        val requestLine = readLine(input, 16 * 1024)
            ?: throw HttpError(400, "Bad Request", "Invalid request")
        val parts = requestLine.split(' ')
        if (parts.size < 2) throw HttpError(400, "Bad Request", "Invalid request")
        val method = parts[0].uppercase(Locale.US)
        val rawTarget = parts[1]
        val headers = HashMap<String, String>()
        var headerBytes = 0
        while (true) {
            val line = readLine(input, 16 * 1024)
                ?: throw HttpError(400, "Bad Request", "Invalid request")
            if (line.isEmpty()) break
            headerBytes += line.length
            if (headerBytes > 64 * 1024) throw HttpError(431, "Request Header Fields Too Large", "Headers too large")
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                    line.substring(colon + 1).trim()
            }
        }
        if (headers["expect"]?.contains("100-continue", ignoreCase = true) == true) {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        }
        val path = rawTarget.substringBefore('?')
        val query = parseQuery(rawTarget.substringAfter('?', ""))
        val ip = normalizeIp(socket.inetAddress?.hostAddress.orEmpty())
        when {
            path == "/api/localsend/v2/register" && method == "POST" ->
                handleRegister(input, output, headers, ip)
            path == "/api/localsend/v2/prepare-upload" && method == "POST" ->
                handlePrepareUpload(input, output, headers, ip)
            path == "/api/localsend/v2/upload" && method == "POST" ->
                handleUpload(input, output, headers, query, ip)
            path == "/api/localsend/v2/cancel" && method == "POST" ->
                handleCancel(input, output, headers, query, ip)
            path == "/api/localsend/v2/info" && method == "GET" ->
                respondJson(output, 200, "OK", listener.localInfo().copy(announce = null))
            path == "/api/localsend/v2/prepare-download" && method == "POST" ->
                handlePrepareDownload(input, output, headers, query, ip)
            path == "/api/localsend/v2/download" && method == "GET" ->
                handleDownload(output, query, ip)
            path == "/" && method == "GET" -> {
                if (listener.linkShareProvider() != null) {
                    respondHtml(output, 200, "OK", linkShareHtml(listener.localInfo()))
                } else {
                    throw HttpError(403, "Forbidden", "Link share is not active")
                }
            }
            else -> throw HttpError(404, "Not Found", "Not found")
        }
    }

    private fun handleRegister(input: InputStream, output: OutputStream, headers: Map<String, String>, ip: String) {
        val body = readBodyBytes(input, headers, 64 * 1024)
        val info = parseDeviceInfo(body)
        listener.onDeviceRegistered(ip, info)
        respondJson(output, 200, "OK", listener.localInfo().copy(announce = null))
    }

    private fun handlePrepareUpload(input: InputStream, output: OutputStream, headers: Map<String, String>, ip: String) {
        if (!listener.isReceiving()) throw HttpError(403, "Forbidden", "Rejected")
        val body = readBodyBytes(input, headers, 4 * 1024 * 1024)
        val request = try {
            LocalSendJson.decodeFromString(PrepareUploadRequest.serializer(), body.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            throw HttpError(400, "Bad Request", "Invalid body")
        }
        if (request.files.isEmpty()) throw HttpError(400, "Bad Request", "No files provided")

        val normalized = request.files.mapValues { (id, meta) ->
            meta.copy(id = id, fileName = meta.fileName.ifBlank { "file" })
        }
        val message = isMessageRequest(normalized.values)
        if (message != null) {
            val accepted = listener.onMessageReceived(ip, request.info, message.preview ?: "", normalized.values.toList())
            if (!accepted) throw HttpError(403, "Forbidden", "Rejected")
            respondEmpty(output, 204, "No Content")
            return
        }
        if (!listener.isReceiving()) throw HttpError(403, "Forbidden", "Rejected")

        val sessionId = UUID.randomUUID().toString()
        val tokens = HashMap<String, String>()
        val files = LinkedHashMap<String, ServerFile>()
        for ((id, meta) in normalized) {
            val serverFile = ServerFile(meta, UUID.randomUUID().toString())
            files[id] = serverFile
            tokens[id] = serverFile.token
        }
        var stale: ActiveSession? = null
        synchronized(lock) {
            val existing = session
            if (existing != null && System.currentTimeMillis() - existing.createdAt > STALE_SESSION_MS && existing.busy.isEmpty()) {
                stale = existing
                session = null
            } else if (existing != null) {
                throw HttpError(409, "Conflict", "Blocked by another session")
            }
            if (!listener.isReceiving()) throw HttpError(403, "Forbidden", "Rejected")
            session = ActiveSession(sessionId, ip, files)
        }
        stale?.let { cleanupTempFiles(it); listener.onSessionCancelled(it.id) }
        listener.onSessionStarted(sessionId, ip, request.info, files.values.map { it.meta })
        respondJson(output, 200, "OK", PrepareUploadResponse(sessionId, tokens))
    }

    private fun handleUpload(
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>,
        query: Map<String, String>,
        ip: String,
    ) {
        val sessionId = query["sessionId"] ?: throw HttpError(400, "Bad Request", "Missing parameters")
        val fileId = query["fileId"] ?: throw HttpError(400, "Bad Request", "Missing parameters")
        val token = query["token"] ?: throw HttpError(400, "Bad Request", "Missing parameters")

        val (active, file) = synchronized(lock) {
            val current = session ?: throw HttpError(403, "Forbidden", "Invalid token or IP address")
            if (current.id != sessionId || current.ip != ip) {
                throw HttpError(403, "Forbidden", "Invalid token or IP address")
            }
            val target = current.files[fileId]
                ?: throw HttpError(403, "Forbidden", "Invalid token or IP address")
            if (target.token != token) throw HttpError(403, "Forbidden", "Invalid token or IP address")
            if (target.done || target.failed) throw HttpError(403, "Forbidden", "Invalid token or IP address")
            if (!current.busy.add(fileId)) throw HttpError(409, "Conflict", "Blocked by another session")
            current to target
        }

        val expectedSize = file.meta.size.coerceAtLeast(0L)
        if (!tmpDir.exists()) tmpDir.mkdirs()
        val tempFile = File(tmpDir, "ls-${sessionId.take(8)}-${fileId.hashCode().toUInt().toString(16)}.part")
        file.tempFile = tempFile
        var received = 0L
        var checksumMismatch = false
        try {
            val hasher = if (!file.meta.sha256.isNullOrBlank()) {
                MessageDigest.getInstance("SHA-256")
            } else {
                null
            }
            val maxBytes = if (expectedSize > Long.MAX_VALUE - 1024L * 1024L) {
                Long.MAX_VALUE
            } else {
                expectedSize + 1024L * 1024L
            }
            FileOutputStream(tempFile).use { out ->
                val total = forEachBodyBytes(input, headers, maxBytes) { buffer, offset, length ->
                    out.write(buffer, offset, length)
                    hasher?.update(buffer, offset, length)
                    received += length
                    if (received > expectedSize) throw HttpError(400, "Bad Request", "Invalid body")
                    listener.onFileProgress(sessionId, fileId, received)
                }
                if (total != expectedSize) throw HttpError(400, "Bad Request", "Invalid body")
            }
            if (hasher != null) {
                val expected = file.meta.sha256 ?: ""
                // The digest was computed over the streamed bytes; only hex-encode it.
                val actual = toHex(hasher.digest())
                if (!actual.equals(expected, ignoreCase = true)) {
                    checksumMismatch = true
                    throw HttpError(422, "Unprocessable Entity", "Checksum mismatch")
                }
            }
            val saved = listener.onFileReceived(sessionId, file.meta, tempFile)
            if (!saved) throw HttpError(500, "Internal Server Error", "Save failed")
            tempFile.delete()
            file.tempFile = null
            synchronized(lock) {
                file.done = true
                active.busy.remove(fileId)
            }
            checkSessionFinished(active)
            respondEmpty(output, 200, "OK")
        } catch (e: Exception) {
            quietly { tempFile.delete() }
            file.tempFile = null
            synchronized(lock) {
                active.busy.remove(fileId)
                if (checksumMismatch) file.failed = true
            }
            if (checksumMismatch) {
                listener.onFileFailed(sessionId, fileId, "Checksum mismatch")
                checkSessionFinished(active)
            } else if (e !is HttpError || e.code >= 500) {
                listener.onFileFailed(sessionId, fileId, e.message ?: "Upload failed")
            }
            if (e is HttpError) throw e
            throw HttpError(500, "Internal Server Error", "Upload failed")
        }
    }

    private fun handleCancel(
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>,
        query: Map<String, String>,
        ip: String,
    ) {
        quietly { readBodyBytes(input, headers, 64 * 1024) }
        val sid = query["sessionId"]
        var cancelled: String? = null
        synchronized(lock) {
            val current = session
            if (current != null && current.ip == ip && (sid == null || sid == current.id)) {
                cleanupTempFiles(current)
                session = null
                cancelled = current.id
            }
        }
        cancelled?.let { listener.onSessionCancelled(it) }
        respondEmpty(output, 200, "OK")
    }

    private fun checkSessionFinished(active: ActiveSession) {
        val finished = synchronized(lock) {
            if (session !== active) return@synchronized null
            if (active.files.values.all { it.done || it.failed }) {
                session = null
                active.id
            } else {
                null
            }
        }
        if (finished != null) listener.onSessionFinished(finished)
    }

    private fun handlePrepareDownload(
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>,
        query: Map<String, String>,
        ip: String,
    ) {
        quietly { readBodyBytes(input, headers, 64 * 1024) }
        val provider = listener.linkShareProvider()
            ?: throw HttpError(403, "Forbidden", "Link share is not active")
        val requested = query["sessionId"]
        if (requested != null && requested == ip && downloadSessions.contains(ip)) {
            respondJson(output, 200, "OK", downloadResponse(provider, ip))
            return
        }
        downloadSessions.add(ip)
        respondJson(output, 200, "OK", downloadResponse(provider, ip))
    }

    private fun downloadResponse(provider: LinkShareProvider, sessionId: String): PrepareDownloadResponse =
        PrepareDownloadResponse(
            info = listener.localInfo().copy(download = true, announce = null),
            sessionId = sessionId,
            files = provider.files(),
        )

    private fun handleDownload(output: OutputStream, query: Map<String, String>, ip: String) {
        val provider = listener.linkShareProvider()
            ?: throw HttpError(403, "Forbidden", "Link share is not active")
        val sessionId = query["sessionId"] ?: throw HttpError(400, "Bad Request", "Missing sessionId")
        val fileId = query["fileId"] ?: throw HttpError(400, "Bad Request", "Missing fileId")
        if (sessionId != ip || !downloadSessions.contains(sessionId)) {
            throw HttpError(403, "Forbidden", "Invalid sessionId")
        }
        val file = provider.files()[fileId] ?: throw HttpError(403, "Forbidden", "Invalid fileId")
        val stream = provider.openFile(fileId)
            ?: throw HttpError(500, "Internal Server Error", "File unavailable")
        val size = file.size.coerceAtLeast(0L)
        val safeName = file.fileName.replace('/', '-').replace('\\', '-')
        val encoded = java.net.URLEncoder.encode(safeName, "UTF-8").replace("+", "%20")
        val head = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Disposition: attachment; filename=\"$encoded\"\r\n" +
            "Content-Length: $size\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.flush()
        stream.use { input ->
            val buffer = ByteArray(64 * 1024)
            var left = size
            while (left > 0L) {
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (read < 0) break
                if (read == 0) continue
                output.write(buffer, 0, read)
                left -= read
            }
            output.flush()
        }
    }

    private fun linkShareHtml(info: LocalSendDeviceInfo): String = buildString {
        append("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
        append("<title>NekoShare 下载</title><style>")
        append("body{font-family:sans-serif;max-width:560px;margin:48px auto;padding:0 20px;color:#222}")
        append("li{margin:12px 0}a{color:#1a73e8;text-decoration:none;font-size:17px}</style></head><body>")
        append("<h2>来自 ").append(escapeHtml(info.alias)).append(" 的分享</h2><ul>")
        for (file in listener.linkShareProvider()?.files().orEmpty().values) {
            append("<li><a href=\"#\" onclick=\"return dl('").append(escapeJs(file.id))
                .append("'))\">").append(escapeHtml(file.fileName)).append("</a> · ")
                .append(file.size).append(" B</li>")
        }
        append("</ul><script>function dl(id){fetch('/api/localsend/v2/prepare-download',{method:'POST'})")
            .append(".then(r=>r.json()).then(d=>{location.href='/api/localsend/v2/download?sessionId='")
            .append("+encodeURIComponent(d.sessionId)+'&fileId='+encodeURIComponent(id)});return false;}</script>")
        append("</body></html>")
    }

    private fun escapeHtml(raw: String): String =
        raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun escapeJs(raw: String): String =
        raw.replace("\\", "\\\\").replace("'", "\\'")

    private fun toHex(bytes: ByteArray): String =
        bytes.joinToString("") { String.format(Locale.US, "%02X", it.toInt() and 0xFF) }

    private fun cleanupTempFiles(active: ActiveSession) {
        for (file in active.files.values) {
            if (!file.done) {
                file.tempFile?.let { quietly { it.delete() } }
                file.tempFile = null
            }
        }
    }

    private fun parseDeviceInfo(body: ByteArray): LocalSendDeviceInfo {
        return try {
            LocalSendJson.decodeFromString(LocalSendDeviceInfo.serializer(), body.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            throw HttpError(400, "Bad Request", "Invalid body")
        }
    }

    private fun readBodyBytes(input: InputStream, headers: Map<String, String>, limit: Long): ByteArray {
        val out = ByteArrayOutputStream()
        forEachBodyBytes(input, headers, limit) { buffer, offset, length ->
            out.write(buffer, offset, length)
        }
        return out.toByteArray()
    }

    private fun forEachBodyBytes(
        input: InputStream,
        headers: Map<String, String>,
        limit: Long,
        onChunk: (ByteArray, Int, Int) -> Unit,
    ): Long {
        val transferEncoding = headers["transfer-encoding"]?.lowercase(Locale.US).orEmpty()
        if (transferEncoding.contains("chunked")) {
            var total = 0L
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val line = readLine(input, 1024)
                    ?: throw HttpError(400, "Bad Request", "Invalid body")
                val size = line.substringBefore(';').trim().toLongOrNull(16)
                    ?: throw HttpError(400, "Bad Request", "Invalid body")
                if (size < 0) throw HttpError(400, "Bad Request", "Invalid body")
                if (size == 0L) {
                    while (true) {
                        val trailer = readLine(input, 8192) ?: break
                        if (trailer.isEmpty()) break
                    }
                    break
                }
                if (total + size > limit) throw HttpError(413, "Payload Too Large", "Payload too large")
                var remaining = size
                while (remaining > 0) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (read < 0) throw HttpError(400, "Bad Request", "Invalid body")
                    if (read == 0) continue
                    onChunk(buffer, 0, read)
                    remaining -= read
                    total += read
                }
                val crlf = readLine(input, 8)
                    ?: throw HttpError(400, "Bad Request", "Invalid body")
                if (crlf.isNotEmpty()) throw HttpError(400, "Bad Request", "Invalid body")
            }
            return total
        }
        val length = headers["content-length"]?.trim()?.toLongOrNull() ?: 0L
        if (length < 0) throw HttpError(400, "Bad Request", "Invalid body")
        if (length > limit) throw HttpError(413, "Payload Too Large", "Payload too large")
        var remaining = length
        var total = 0L
        val buffer = ByteArray(64 * 1024)
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) throw HttpError(400, "Bad Request", "Invalid body")
            if (read == 0) continue
            onChunk(buffer, 0, read)
            remaining -= read
            total += read
        }
        return total
    }

    private fun readLine(input: InputStream, maxBytes: Int): String? {
        val out = ByteArrayOutputStream()
        var sawAny = false
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (!sawAny) null else out.toString(Charsets.UTF_8.name())
            }
            sawAny = true
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val end = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, end, Charsets.UTF_8)
            }
            out.write(b)
            if (out.size() > maxBytes) throw HttpError(400, "Bad Request", "Invalid body")
        }
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val result = HashMap<String, String>()
        for (part in raw.split('&')) {
            if (part.isEmpty()) continue
            val index = part.indexOf('=')
            val key = if (index >= 0) part.substring(0, index) else part
            val value = if (index >= 0) part.substring(index + 1) else ""
            try {
                result[URLDecoder.decode(key, "UTF-8")] = URLDecoder.decode(value, "UTF-8")
            } catch (_: Exception) {
                result[key] = value
            }
        }
        return result
    }

    private fun respondEmpty(output: OutputStream, code: Int, reason: String) {
        val head = "HTTP/1.1 $code $reason\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private fun respondJson(output: OutputStream, code: Int, reason: String, value: Any) {
        val json = when (value) {
            is ErrorResponse -> LocalSendJson.encodeToString(ErrorResponse.serializer(), value)
            is LocalSendDeviceInfo -> LocalSendJson.encodeToString(LocalSendDeviceInfo.serializer(), value)
            is PrepareUploadResponse -> LocalSendJson.encodeToString(PrepareUploadResponse.serializer(), value)
            is PrepareDownloadResponse -> LocalSendJson.encodeToString(PrepareDownloadResponse.serializer(), value)
            else -> "{}"
        }
        val body = json.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun respondHtml(output: OutputStream, code: Int, reason: String, html: String) {
        val body = html.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    companion object {
        /** A prepared session nobody uploads to for this long is dropped instead of blocking (409) new ones. */
        private const val STALE_SESSION_MS = 2L * 60L * 1000L

        fun normalizeIp(raw: String): String {
            var ip = raw.trim()
            if (ip.startsWith("::ffff:")) ip = ip.removePrefix("::ffff:")
            if (ip.startsWith("/")) ip = ip.removePrefix("/")
            return ip.substringBefore('%')
        }
    }
}
