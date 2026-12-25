package io.github.youzixstar.tietie.mutualshare

import io.github.youzixstar.tietie.quietly
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.Locale

/** Minimal HTTP helpers for the MTA WSS upgrade and chunked ZIP download. */
object MtaHttp {
    private const val MAX_HEADER_BYTES = 64 * 1024

    data class Head(val firstLine: String, val headers: Map<String, String>) {
        val path: String get() = firstLine.split(' ').getOrNull(1).orEmpty()
        val query: Map<String, String>
            get() {
                val q = path.substringAfter('?', "")
                if (q.isEmpty()) return emptyMap()
                return q.split('&').associate { pair ->
                    val key = pair.substringBefore('=')
                    val value = pair.substringAfter('=', "")
                    java.net.URLDecoder.decode(key, "UTF-8") to java.net.URLDecoder.decode(value, "UTF-8")
                }
            }
        val route: String get() = path.substringBefore('?')
        fun header(name: String): String? = headers[name.lowercase(Locale.US)]
    }

    /** Reads a request/response head (up to and including the blank line). */
    fun readHead(input: InputStream): Head? {
        val out = ByteArrayOutputStream(512)
        var state = 0
        while (out.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (state == 4) break
        }
        val raw = out.toString("UTF-8")
        val lines = raw.split("\r\n")
        if (lines.isEmpty() || lines[0].isBlank()) return null
        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                    line.substring(colon + 1).trim()
            }
        }
        return Head(lines[0].trim(), headers)
    }

    fun writeChunk(out: OutputStream, data: ByteArray, off: Int = 0, len: Int = data.size - off) {
        if (len <= 0) return
        out.write(Integer.toHexString(len).toByteArray(Charsets.US_ASCII))
        out.write(CRLF)
        out.write(data, off, len)
        out.write(CRLF)
    }

    fun writeChunkEnd(out: OutputStream) {
        out.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    private val CRLF = "\r\n".toByteArray(Charsets.US_ASCII)

    /** Incremental decoder for HTTP/1.1 `Transfer-Encoding: chunked` bodies. */
    class ChunkedInputStream(private val input: InputStream) : InputStream() {
        private var remaining = 0L
        private var done = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (done) return -1
            if (len == 0) return 0
            if (remaining == 0L) {
                val line = readLine() ?: run { done = true; return -1 }
                val sizeText = line.substringBefore(';').trim()
                val size = sizeText.toLongOrNull(16) ?: throw IllegalStateException("bad chunk size")
                if (size == 0L) {
                    // Consume optional trailers until the blank line.
                    while (true) {
                        val trailer = readLine() ?: break
                        if (trailer.isEmpty()) break
                    }
                    done = true
                    return -1
                }
                remaining = size
            }
            val max = minOf(len.toLong(), remaining).toInt()
            val n = input.read(b, off, max)
            if (n <= 0) throw EOFException("truncated chunk")
            remaining -= n
            if (remaining == 0L) {
                // Trailing CRLF after the chunk payload.
                readLine()
            }
            return n
        }

        private fun readLine(): String? {
            val out = ByteArrayOutputStream(16)
            var prev = -1
            while (true) {
                val b = input.read()
                if (b < 0) return if (out.size() == 0) null else out.toString("US-ASCII")
                if (b == '\n'.code) {
                    val bytes = out.toByteArray()
                    val cut = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                    return String(bytes, 0, cut, Charsets.US_ASCII)
                }
                out.write(b)
                prev = b
            }
        }
    }
}

/** RFC 6455 text frames over an already-upgraded or plain socket stream. */
class MtaWsConnection(
    input: InputStream,
    private val output: OutputStream,
    private val maskOutgoing: Boolean,
) {
    private val input = BufferedInputStream(input)
    private val random = java.security.SecureRandom()

    fun sendText(text: String) = sendFrame(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))

    fun sendClose() {
        quietly { sendFrame(OPCODE_CLOSE, ByteArray(0)) }
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        synchronized(output) {
            val header = ByteArrayOutputStream(14)
            header.write(0x80 or (opcode and 0x0F))
            val maskBit = if (maskOutgoing) 0x80 else 0
            when {
                payload.size <= 125 -> header.write(maskBit or payload.size)
                payload.size <= 0xFFFF -> {
                    header.write(maskBit or 126)
                    header.write((payload.size ushr 8) and 0xFF)
                    header.write(payload.size and 0xFF)
                }
                else -> {
                    header.write(maskBit or 127)
                    val len = payload.size.toLong()
                    for (shift in 56 downTo 0 step 8) header.write(((len ushr shift) and 0xFF).toInt())
                }
            }
            val mask = if (maskOutgoing) ByteArray(4).also { random.nextBytes(it) } else null
            if (mask != null) header.write(mask)
            val body = ByteArray(payload.size)
            if (mask != null) {
                for (i in payload.indices) body[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            } else {
                payload.copyInto(body)
            }
            output.write(header.toByteArray())
            output.write(body)
            output.flush()
        }
    }

    /** Returns the next complete text message, or null when the peer closes the stream. */
    fun readText(): String? {
        val message = ByteArrayOutputStream()
        while (true) {
            val frame = readFrame() ?: return null
            when (frame.opcode) {
                OPCODE_TEXT, OPCODE_CONTINUATION -> {
                    message.write(frame.payload)
                    if (frame.fin) return message.toString("UTF-8")
                }
                OPCODE_CLOSE -> return null
                OPCODE_PING -> quietly { sendFrame(OPCODE_PONG, frame.payload) }
                OPCODE_PONG -> Unit
                else -> Unit
            }
        }
    }

    private data class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    private fun readFrame(): Frame? {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        if (b1 < 0) return null
        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var length = (b1 and 0x7F).toLong()
        if (length == 126L) {
            length = ((input.read() shl 8) or input.read()).toLong()
        } else if (length == 127L) {
            length = 0L
            repeat(8) { length = (length shl 8) or input.read().toLong() }
        }
        if (length < 0 || length > 16L * 1024L * 1024L) throw IllegalStateException("invalid ws frame length")
        val mask = if (masked) ByteArray(4).also { readFully(it) } else null
        val payload = ByteArray(length.toInt())
        readFully(payload)
        if (mask != null) {
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        }
        return Frame(fin, opcode, payload)
    }

    private fun readFully(target: ByteArray) {
        var off = 0
        while (off < target.size) {
            val n = input.read(target, off, target.size - off)
            if (n < 0) throw EOFException("ws stream closed")
            off += n
        }
    }

    companion object {
        const val OPCODE_CONTINUATION = 0x0
        const val OPCODE_TEXT = 0x1
        const val OPCODE_CLOSE = 0x8
        const val OPCODE_PING = 0x9
        const val OPCODE_PONG = 0xA

        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        fun acceptKey(clientKey: String): String =
            MtaBase64.encode(MtaCrypto.sha1((clientKey.trim() + WS_GUID).toByteArray(Charsets.US_ASCII)))

        /** Upgrades a server-side connection after its GET /websocket request head was read. */
        fun serverHandshake(head: MtaHttp.Head, input: InputStream, output: OutputStream): MtaWsConnection? {
            val key = head.header("sec-websocket-key") ?: return null
            val response = "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: ${acceptKey(key)}\r\n\r\n"
            output.write(response.toByteArray(Charsets.US_ASCII))
            output.flush()
            return MtaWsConnection(input, output, maskOutgoing = false)
        }

        /** Opens a client-side WSS connection over [socket] (already TLS-wrapped if needed). */
        fun connectClient(socket: Socket, host: String, port: Int, path: String = "/websocket"): MtaWsConnection? {
            val keyBytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            val key = MtaBase64.encode(keyBytes)
            val request = "GET $path HTTP/1.1\r\n" +
                "Host: $host:$port\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\n" +
                "Sec-WebSocket-Version: 13\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
            socket.getOutputStream().flush()
            val head = MtaHttp.readHead(socket.getInputStream()) ?: return null
            if (!head.firstLine.contains(" 101")) return null
            return MtaWsConnection(socket.getInputStream(), socket.getOutputStream(), maskOutgoing = true)
        }
    }
}
