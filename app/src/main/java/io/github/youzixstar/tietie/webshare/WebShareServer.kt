package io.github.youzixstar.tietie.webshare

import io.github.youzixstar.tietie.quietly
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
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
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** One item currently offered by the phone to browsers. */
class WebShareSource(
    val id: String,
    val name: String,
    val mime: String,
    val size: Long,
    val isText: Boolean,
    val text: String?,
    val open: () -> InputStream?,
)

interface WebShareServerListener {
    fun deviceName(): String

    /** Item the phone is sharing to browsers, or null when nothing is shared right now. */
    fun sharedItem(): WebShareSource?

    /** True only while the server accepts browser uploads. */
    fun isAcceptingUploads(): Boolean

    fun onUploadStarted(remote: String, sessionId: String, name: String, total: Long)

    fun onUploadProgress(remote: String, sessionId: String, name: String, bytes: Long, total: Long)

    /** Moves/saves [tempFile]; returns false when saving failed. */
    fun onUploadFinished(remote: String, sessionId: String, name: String, tempFile: File): Boolean

    fun onUploadFailed(remote: String, sessionId: String, name: String, reason: String)

    fun onTextReceived(remote: String, text: String): Boolean

    fun onDownloadStarted(remote: String, sessionId: String, item: WebShareSource)

    fun onDownloadProgress(remote: String, sessionId: String, item: WebShareSource, bytes: Long)

    fun onDownloadFinished(remote: String, sessionId: String, item: WebShareSource, completed: Boolean)

    fun log(message: String)
}

private class WebHttpError(val code: Int, val reason: String, message: String) : Exception(message)

/**
 * Small HTTP/1.1 file-transfer server backing the browser page.
 *
 * The page itself is supplied by [pageBytes]; all browser traffic uses
 * plain HTTP on the local network, so no external assets are needed.
 */
class WebShareServer(
    private val pageBytes: ByteArray,
    private val tmpDir: File,
    private val version: String,
    private val listener: WebShareServerListener,
    private val maxTextBytes: Int = 16 * 1024,
) {
    private val lock = Any()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val workers: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "tietie-webshare-http").apply { isDaemon = true }
    }

    @Volatile
    private var stopped = false

    @Volatile
    private var serverSocket: ServerSocket? = null

    val port: Int get() = serverSocket?.localPort ?: 0

    /** Binds [preferredPort] (0 for ephemeral) or the next free port, then serves. */
    fun start(preferredPort: Int = 8080, attempts: Int = 24): Int {
        var lastError: Exception? = null
        for (offset in 0 until attempts) {
            val candidate = if (preferredPort == 0) 0 else preferredPort + offset
            if (candidate > 65535) break
            val socket = ServerSocket()
            try {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(candidate))
                stopped = false
                serverSocket = socket
                Thread({ acceptLoop(socket) }, "tietie-webshare-accept").apply {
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
        workers.shutdownNow()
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
            socket.soTimeout = 120_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            try {
                handleRequest(input, output, socket)
            } catch (e: WebHttpError) {
                quietly { respondJson(output, e.code, e.reason, """{"ok":false,"error":${jsonString(e.message ?: e.reason)}}""") }
            } catch (_: Exception) {
                quietly { respondJson(output, 500, "Internal Server Error", """{"ok":false,"error":"Internal error"}""") }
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
            ?: throw WebHttpError(400, "Bad Request", "Invalid request")
        val parts = requestLine.split(' ')
        if (parts.size < 2) throw WebHttpError(400, "Bad Request", "Invalid request")
        val method = parts[0].uppercase(Locale.US)
        val rawTarget = parts[1]
        val headers = HashMap<String, String>()
        var headerBytes = 0
        while (true) {
            val line = readLine(input, 16 * 1024)
                ?: throw WebHttpError(400, "Bad Request", "Invalid request")
            if (line.isEmpty()) break
            headerBytes += line.length
            if (headerBytes > 64 * 1024) throw WebHttpError(431, "Request Header Fields Too Large", "Headers too large")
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
        val remote = normalizeIp(socket.inetAddress?.hostAddress.orEmpty())
        when {
            (path == "/" || path == "/index.html") && method == "GET" ->
                respondBytes(output, 200, "OK", "text/html; charset=utf-8", pageBytes)
            path == "/favicon.ico" && method == "GET" ->
                respondEmpty(output, 204, "No Content")
            path == "/api/state" && method == "GET" ->
                handleState(output)
            path == "/api/text" && method == "POST" ->
                handleText(input, output, headers, remote)
            path == "/api/upload" && (method == "POST" || method == "PUT") ->
                handleUpload(input, output, headers, query, remote)
            path == "/api/download" && method == "GET" ->
                handleDownload(output, query, remote)
            else -> throw WebHttpError(404, "Not Found", "Not found")
        }
    }

    private fun handleState(output: OutputStream) {
        val shared = listener.sharedItem()
        val sharedJson = if (shared == null) {
            "null"
        } else {
            buildString {
                append('{')
                append("\"id\":").append(jsonString(shared.id)).append(',')
                append("\"kind\":").append(jsonString(if (shared.isText) "text" else "file")).append(',')
                append("\"name\":").append(jsonString(shared.name)).append(',')
                append("\"size\":").append(shared.size).append(',')
                append("\"mime\":").append(jsonString(shared.mime))
                if (shared.isText) {
                    append(',')
                    append("\"text\":").append(jsonString(shared.text.orEmpty()))
                }
                append('}')
            }
        }
        val json = buildString {
            append('{')
            append("\"ok\":true,")
            append("\"device\":").append(jsonString(listener.deviceName())).append(',')
            append("\"version\":").append(jsonString(version)).append(',')
            append("\"uploadEnabled\":").append(listener.isAcceptingUploads()).append(',')
            append("\"shared\":").append(sharedJson)
            append('}')
        }
        respondJson(output, 200, "OK", json)
    }

    private fun handleText(input: InputStream, output: OutputStream, headers: Map<String, String>, remote: String) {
        if (!listener.isAcceptingUploads()) throw WebHttpError(403, "Forbidden", "未开启接收")
        val body = readBodyBytes(input, headers, maxTextBytes.toLong() + 4096L)
        val text = try {
            val element = Json.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject
            element["text"]?.jsonPrimitive?.contentOrNull ?: ""
        } catch (_: Exception) {
            throw WebHttpError(400, "Bad Request", "Invalid body")
        }
        if (text.toByteArray(Charsets.UTF_8).size > maxTextBytes) {
            throw WebHttpError(413, "Payload Too Large", "文字超出大小限制")
        }
        if (text.isEmpty()) throw WebHttpError(400, "Bad Request", "文字为空")
        val accepted = listener.onTextReceived(remote, text)
        if (!accepted) throw WebHttpError(500, "Internal Server Error", "保存失败")
        respondJson(output, 200, "OK", """{"ok":true}""")
    }

    private fun handleUpload(
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>,
        query: Map<String, String>,
        remote: String,
    ) {
        if (!listener.isAcceptingUploads()) throw WebHttpError(403, "Forbidden", "未开启接收")
        val name = query["name"]?.trim().orEmpty().ifEmpty { "file" }.take(255)
        val declared = headers["content-length"]?.trim()?.toLongOrNull()
        if (declared != null && declared < 0L) throw WebHttpError(400, "Bad Request", "Invalid body")
        val transferEncoding = headers["transfer-encoding"]?.lowercase(Locale.US).orEmpty()
        if (declared == null && !transferEncoding.contains("chunked")) {
            throw WebHttpError(411, "Length Required", "缺少 Content-Length")
        }
        if (!tmpDir.exists()) tmpDir.mkdirs()
        val sessionId = UUID.randomUUID().toString()
        val tempFile = File(tmpDir, "web-${sessionId.take(8)}.part")
        var completed = false
        try {
            listener.onUploadStarted(remote, sessionId, name, declared ?: -1L)
            var received = 0L
            var lastReport = 0L
            FileOutputStream(tempFile).use { out ->
                forEachBodyBytes(input, headers, Long.MAX_VALUE) { buffer, offset, length ->
                    out.write(buffer, offset, length)
                    received += length
                    val total = declared ?: -1L
                    if (received - lastReport >= 64L * 1024L || (total > 0L && received >= total) || length >= 64L * 1024) {
                        lastReport = received
                        listener.onUploadProgress(remote, sessionId, name, received, total)
                    }
                }
            }
            if (declared != null && received != declared) {
                throw WebHttpError(400, "Bad Request", "上传不完整")
            }
            listener.onUploadProgress(remote, sessionId, name, received, declared ?: received)
            val saved = listener.onUploadFinished(remote, sessionId, name, tempFile)
            if (!saved) throw WebHttpError(500, "Internal Server Error", "保存失败")
            completed = true
            respondJson(output, 200, "OK", """{"ok":true,"name":${jsonString(name)},"size":$received}""")
        } catch (e: Exception) {
            if (!completed) {
                quietly { tempFile.delete() }
                listener.onUploadFailed(remote, sessionId, name, e.message ?: "Upload failed")
            }
            if (e is WebHttpError) throw e
            if (e is IOException) throw e
            throw WebHttpError(500, "Internal Server Error", "Upload failed")
        }
    }

    private fun handleDownload(output: OutputStream, query: Map<String, String>, remote: String) {
        val id = query["id"] ?: throw WebHttpError(400, "Bad Request", "缺少参数")
        val item = listener.sharedItem()
        if (item == null || item.id != id) throw WebHttpError(404, "Not Found", "分享内容不存在")
        var stream: InputStream? = try {
            item.open()
        } catch (_: Exception) {
            null
        }
        if (stream == null) {
            if (!item.isText) throw WebHttpError(500, "Internal Server Error", "无法读取文件")
            val text = item.text.orEmpty().toByteArray(Charsets.UTF_8)
            stream = ByteArrayInputStream(text)
        }
        val size = item.size.coerceAtLeast(0L)
        val sessionId = UUID.randomUUID().toString()
        var sent = 0L
        var completed = false
        listener.onDownloadStarted(remote, sessionId, item)
        try {
            stream.use { input ->
                val head = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: ").append(sanitizeHeader(item.mime.ifBlank { "application/octet-stream" })).append("\r\n")
                    append("Content-Length: ").append(size).append("\r\n")
                    append("Content-Disposition: attachment; filename=\"").append(asciiFallbackName(item.name)).append("\"; ")
                    append("filename*=UTF-8''").append(URLEncoder.encode(item.name, "UTF-8").replace("+", "%20")).append("\r\n")
                    append("Cache-Control: no-store\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(head.toByteArray(Charsets.US_ASCII))
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    output.write(buffer, 0, read)
                    sent += read
                    listener.onDownloadProgress(remote, sessionId, item, sent)
                }
                output.flush()
                completed = true
            }
        } catch (_: IOException) {
            completed = false
        } finally {
            listener.onDownloadFinished(remote, sessionId, item, completed)
        }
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
                    ?: throw WebHttpError(400, "Bad Request", "Invalid body")
                val size = line.substringBefore(';').trim().toLongOrNull(16)
                    ?: throw WebHttpError(400, "Bad Request", "Invalid body")
                if (size < 0) throw WebHttpError(400, "Bad Request", "Invalid body")
                if (size == 0L) {
                    while (true) {
                        val trailer = readLine(input, 8192) ?: break
                        if (trailer.isEmpty()) break
                    }
                    break
                }
                if (total + size > limit) throw WebHttpError(413, "Payload Too Large", "内容过大")
                var remaining = size
                while (remaining > 0) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (read < 0) throw WebHttpError(400, "Bad Request", "Invalid body")
                    if (read == 0) continue
                    onChunk(buffer, 0, read)
                    remaining -= read
                    total += read
                }
                val crlf = readLine(input, 8)
                    ?: throw WebHttpError(400, "Bad Request", "Invalid body")
                if (crlf.isNotEmpty()) throw WebHttpError(400, "Bad Request", "Invalid body")
            }
            return total
        }
        val length = headers["content-length"]?.trim()?.toLongOrNull()
            ?: throw WebHttpError(400, "Bad Request", "Invalid body")
        if (length < 0) throw WebHttpError(400, "Bad Request", "Invalid body")
        if (length > limit) throw WebHttpError(413, "Payload Too Large", "内容过大")
        var remaining = length
        var total = 0L
        val buffer = ByteArray(64 * 1024)
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) throw WebHttpError(400, "Bad Request", "Invalid body")
            if (read == 0) continue
            onChunk(buffer, 0, read)
            remaining -= read
            total += read
        }
        return total
    }

    private fun readBodyBytes(input: InputStream, headers: Map<String, String>, limit: Long): ByteArray {
        if (headers["transfer-encoding"]?.lowercase(Locale.US)?.contains("chunked") != true) {
            val length = headers["content-length"]?.trim()?.toLongOrNull() ?: 0L
            if (length < 0 || length > limit) throw WebHttpError(413, "Payload Too Large", "内容过大")
        }
        val out = ByteArrayOutputStream()
        forEachBodyBytes(input, headers, limit) { buffer, offset, length ->
            out.write(buffer, offset, length)
        }
        return out.toByteArray()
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
            if (out.size() > maxBytes) throw WebHttpError(400, "Bad Request", "Invalid body")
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

    private fun respondBytes(output: OutputStream, code: Int, reason: String, contentType: String, body: ByteArray) {
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun respondEmpty(output: OutputStream, code: Int, reason: String) {
        val head = "HTTP/1.1 $code $reason\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private fun respondJson(output: OutputStream, code: Int, reason: String, json: String) {
        respondBytes(output, code, reason, "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))
    }

    private fun sanitizeHeader(value: String): String =
        value.replace("\r", "").replace("\n", "").trim().ifEmpty { "application/octet-stream" }

    private fun asciiFallbackName(name: String): String {
        val cleaned = sanitizeHeader(name).replace("\"", "_")
        val fallback = buildString {
            for (ch in cleaned) append(if (ch.code in 0x20..0x7E && ch != '\\') ch else '_')
        }
        return fallback.ifBlank { "file" }
    }

    companion object {
        fun normalizeIp(raw: String): String {
            var ip = raw.trim()
            if (ip.startsWith("::ffff:")) ip = ip.removePrefix("::ffff:")
            if (ip.startsWith("/")) ip = ip.removePrefix("/")
            return ip.substringBefore('%')
        }

        fun jsonString(value: String): String {
            val out = StringBuilder(value.length + 16)
            out.append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> out.append("\\\"")
                    '\\' -> out.append("\\\\")
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    '\t' -> out.append("\\t")
                    '\b' -> out.append("\\b")
                    '\u000C' -> out.append("\\f")
                    else -> if (ch.code < 0x20 || ch == '\u2028' || ch == '\u2029') {
                        out.append(String.format(Locale.US, "\\u%04x", ch.code))
                    } else {
                        out.append(ch)
                    }
                }
            }
            out.append('"')
            return out.toString()
        }
    }
}
