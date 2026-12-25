package io.github.youzixstar.tietie.webshare

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.util.Locale

class WebShareServerTest {
    private class FakeListener : WebShareServerListener {
        var shared: WebShareSource? = null
        var accepting = true
        var device = "测试手机"
        val uploads = mutableListOf<Triple<String, ByteArray, Long>>()
        val uploadProgress = mutableListOf<Long>()
        var uploadFailures = 0
        val texts = mutableListOf<String>()
        var downloadsStarted = 0
        var downloadsFinished = 0
        var downloadCompleted = false
        var lastDownloadProgress = 0L

        override fun deviceName(): String = device
        override fun sharedItem(): WebShareSource? = shared
        override fun isAcceptingUploads(): Boolean = accepting

        override fun onUploadStarted(remote: String, sessionId: String, name: String, total: Long) {}

        override fun onUploadProgress(remote: String, sessionId: String, name: String, bytes: Long, total: Long) {
            uploadProgress.add(bytes)
        }

        override fun onUploadFinished(remote: String, sessionId: String, name: String, tempFile: File): Boolean {
            val bytes = tempFile.readBytes()
            tempFile.delete()
            uploads.add(Triple(name, bytes, bytes.size.toLong()))
            return true
        }

        override fun onUploadFailed(remote: String, sessionId: String, name: String, reason: String) {
            uploadFailures++
        }

        override fun onTextReceived(remote: String, text: String): Boolean {
            texts.add(text)
            return true
        }

        override fun onDownloadStarted(remote: String, sessionId: String, item: WebShareSource) {
            downloadsStarted++
        }

        override fun onDownloadProgress(remote: String, sessionId: String, item: WebShareSource, bytes: Long) {
            lastDownloadProgress = bytes
        }

        override fun onDownloadFinished(remote: String, sessionId: String, item: WebShareSource, completed: Boolean) {
            downloadsFinished++
            downloadCompleted = completed
        }

        override fun log(message: String) {}
    }

    private data class Response(val code: Int, val headers: Map<String, String>, val body: ByteArray) {
        val text: String get() = body.toString(Charsets.UTF_8)
    }

    private lateinit var tmpDir: File
    private lateinit var listener: FakeListener
    private var server: WebShareServer? = null
    private var port = 0

    @Before
    fun setUp() {
        tmpDir = Files.createTempDirectory("webshare-test").toFile()
        listener = FakeListener()
        val page = "<!doctype html><title>NekoShare Test</title>".toByteArray(Charsets.UTF_8)
        server = WebShareServer(page, tmpDir, "0.9.9.4", listener).also {
            port = it.start(0)
        }
    }

    @After
    fun tearDown() {
        server?.stop()
        tmpDir.deleteRecursively()
    }

    @Test
    fun servesPageStateAndNotFound() {
        val page = request("GET", "/")
        assertEquals(200, page.code)
        assertTrue(page.text.contains("NekoShare Test"))
        assertEquals("text/html; charset=utf-8", page.headers["content-type"])

        val state = request("GET", "/api/state")
        assertEquals(200, state.code)
        assertTrue(state.text.contains("\"ok\":true"))
        assertTrue(state.text.contains("\"device\":\"测试手机\""))
        assertTrue(state.text.contains("\"version\":\"0.9.9.4\""))
        assertTrue(state.text.contains("\"shared\":null"))
        assertTrue(state.text.contains("\"uploadEnabled\":true"))

        assertEquals(404, request("GET", "/missing").code)
        assertEquals(204, request("GET", "/favicon.ico").code)
    }

    @Test
    fun uploadsFileWithNameAndProgress() {
        val payload = ByteArray(180 * 1024) { (it % 251).toByte() }
        val name = "照片 1.png"
        val response = request(
            "POST",
            "/api/upload?name=" + java.net.URLEncoder.encode(name, "UTF-8"),
            mapOf("Content-Type" to "application/octet-stream"),
            payload,
        )
        assertEquals(200, response.code)
        assertTrue(response.text.contains("\"ok\":true"))
        assertEquals(1, listener.uploads.size)
        assertEquals(name, listener.uploads[0].first)
        assertArrayEquals(payload, listener.uploads[0].second)
        assertTrue(listener.uploadProgress.isNotEmpty())
        assertEquals(payload.size.toLong(), listener.uploadProgress.last())

        // Chunked transfer encoding upload.
        val chunkedBody = "hello world".toByteArray(Charsets.UTF_8)
        val raw = "POST /api/upload?name=chunked.txt HTTP/1.1\r\n" +
            "Host: localhost\r\n" +
            "Transfer-Encoding: chunked\r\n" +
            "\r\n" +
            "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n"
        val chunkedResponse = rawRequest(raw.toByteArray(Charsets.US_ASCII))
        assertEquals(200, chunkedResponse.code)
        assertEquals(2, listener.uploads.size)
        assertEquals("chunked.txt", listener.uploads[1].first)
        assertArrayEquals(chunkedBody, listener.uploads[1].second)
    }

    @Test
    fun receivesTextAndRejectsWhenDisabled() {
        val body = "{\"text\":\"你好\\n世界\"}".toByteArray(Charsets.UTF_8)
        val response = request("POST", "/api/text", mapOf("Content-Type" to "application/json"), body)
        assertEquals(200, response.code)
        assertEquals(listOf("你好\n世界"), listener.texts)

        listener.accepting = false
        val rejectedText = request("POST", "/api/text", mapOf("Content-Type" to "application/json"), body)
        assertEquals(403, rejectedText.code)
        val rejectedUpload = request("POST", "/api/upload?name=a.bin", emptyMap(), byteArrayOf(1, 2, 3))
        assertEquals(403, rejectedUpload.code)
        assertEquals(1, listener.texts.size)
        assertEquals(0, listener.uploadFailures)
    }

    @Test
    fun downloadsSharedFileAndReportsProgress() {
        val payload = ByteArray(150 * 1024) { (it % 233).toByte() }
        listener.shared = WebShareSource(
            id = "share-1",
            name = "测试 文件.bin",
            mime = "application/octet-stream",
            size = payload.size.toLong(),
            isText = false,
            text = null,
            open = { ByteArrayInputStream(payload) },
        )
        val state = request("GET", "/api/state")
        assertTrue(state.text.contains("\"id\":\"share-1\""))
        assertTrue(state.text.contains("\"kind\":\"file\""))
        assertTrue(state.text.contains("\"name\":\"测试 文件.bin\""))
        assertFalse(state.text.contains("\"text\""))

        val response = request("GET", "/api/download?id=share-1")
        assertEquals(200, response.code)
        assertArrayEquals(payload, response.body)
        assertEquals(payload.size.toString(), response.headers["content-length"])
        assertEquals("application/octet-stream", response.headers["content-type"])
        val disposition = response.headers["content-disposition"].orEmpty()
        assertTrue(disposition.contains("attachment"))
        assertTrue(disposition.contains("filename*=UTF-8''"))
        assertEquals(1, listener.downloadsStarted)
        assertEquals(1, listener.downloadsFinished)
        assertTrue(listener.downloadCompleted)
        assertEquals(payload.size.toLong(), listener.lastDownloadProgress)

        assertEquals(404, request("GET", "/api/download?id=missing").code)
    }

    @Test
    fun sharesAndDownloadsText() {
        val text = "来自手机的文字 🌙"
        val bytes = text.toByteArray(Charsets.UTF_8)
        listener.shared = WebShareSource(
            id = "text-1",
            name = "文字.txt",
            mime = "text/plain",
            size = bytes.size.toLong(),
            isText = true,
            text = text,
            open = { ByteArrayInputStream(bytes) },
        )
        val state = request("GET", "/api/state")
        assertTrue(state.text.contains("\"kind\":\"text\""))
        assertTrue(state.text.contains("\"text\":\"来自手机的文字 🌙\""))

        val response = request("GET", "/api/download?id=text-1")
        assertEquals(200, response.code)
        assertArrayEquals(bytes, response.body)
        assertNotNull(response.headers["content-disposition"])
        assertTrue(listener.downloadCompleted)
    }

    // ------------------------------------------------------------------ helpers

    private fun request(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
    ): Response {
        val head = buildString {
            append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
            append("Host: 127.0.0.1\r\n")
            for ((key, value) in headers) append(key).append(": ").append(value).append("\r\n")
            if (body != null) append("Content-Length: ").append(body.size).append("\r\n")
            append("\r\n")
        }
        return rawRequest(head.toByteArray(Charsets.US_ASCII) + (body ?: ByteArray(0)))
    }

    private fun rawRequest(raw: ByteArray): Response {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 5000)
            socket.soTimeout = 10_000
            socket.getOutputStream().apply {
                write(raw)
                flush()
            }
            val all = socket.getInputStream().readBytes()
            val separator = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
            val headEnd = indexOf(all, separator)
            require(headEnd >= 0) { "malformed HTTP response" }
            val head = String(all, 0, headEnd, Charsets.ISO_8859_1)
            val lines = head.split("\r\n")
            val code = lines.first().split(' ').getOrNull(1)?.toIntOrNull() ?: -1
            val headers = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                        line.substring(colon + 1).trim()
                }
            }
            val bodyStart = headEnd + separator.size
            val body = all.copyOfRange(bodyStart, all.size)
            return Response(code, headers, body)
        }
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
