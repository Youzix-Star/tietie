package io.github.youzixstar.tietie.mutualshare

import io.github.youzixstar.tietie.lansend.LocalSendIdentity
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

class MtaTransferException(message: String, cause: Throwable? = null) : Exception(message, cause)
class MtaCancelledException(message: String = "已取消") : Exception(message)

/**
 * Sender side of an MTA session: an HTTPS + WSS server bound to an ephemeral
 * port. The peer phone (acting as the receiver) connects to `/websocket`
 * first, negotiates and sends `status` after downloading the ZIP via
 * `GET /download?taskId=...`.
 *
 * The server is transport-only; BLE/Wi-Fi Direct setup stays in the
 * Android layer. `start()` must be called before advertising P2pInfo.
 */
class MtaSendServer(
    private val identity: LocalSendIdentity,
    private val sources: List<MtaZip.Source>,
    private val senderId: String,
    private val senderName: String,
    val taskId: String = Mta.newTaskId(),
    private val text: String? = null,
    private val mimeType: String = "*/*",
    private val onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
    private val log: (String) -> Unit = {},
) {
    enum class Kind { SUCCESS, INCOMPLETE, REJECTED, CANCELLED, FAILED }

    data class Result(val kind: Kind, val reason: String = "")

    private val lock = Any()
    private val frameSeq = MtaFrameSeq(java.util.Random(System.currentTimeMillis()).nextInt(9999) + 1)
    private val done = CountDownLatch(1)
    private val openSockets = LinkedHashSet<Socket>()
    private var ws: MtaWsConnection? = null
    private var serverSocket: SSLServerSocket? = null
    private var wsThread: Thread? = null
    @Volatile
    private var running = false
    @Volatile
    private var finished: Result? = null
    @Volatile
    private var cancelled = false
    @Volatile
    private var downloadStarted = false
    private val downloadFinished = AtomicBoolean(false)
    @Volatile
    private var downloadFinishedAt = 0L
    private val sentBytes = AtomicLong(0L)
    private val totalBytes: Long = sources.sumOf { it.size }

    val port: Int
        get() = synchronized(lock) { serverSocket?.localPort ?: 0 }

    fun start(): Int {
        val context = MtaTls.serverContext(identity)
        val ss = context.serverSocketFactory.createServerSocket(0) as SSLServerSocket
        ss.reuseAddress = true
        synchronized(lock) {
            serverSocket = ss
            running = true
        }
        Thread({ acceptLoop(ss) }, "mta-send-accept").apply { isDaemon = true }.start()
        log("MTA 发送服务已启动，端口 ${ss.localPort}")
        return ss.localPort
    }

    private fun acceptLoop(ss: SSLServerSocket) {
        while (running) {
            val socket = try {
                ss.accept()
            } catch (e: Exception) {
                if (running) log("accept 失败: ${e.message}")
                break
            }
            synchronized(lock) { openSockets.add(socket) }
            Thread({ handleConnection(socket) }, "mta-send-conn").apply { isDaemon = true }.start()
        }
    }

    private fun handleConnection(socket: Socket) {
        try {
            socket.soTimeout = 15_000
            val input = BufferedInputStream(socket.getInputStream())
            val head = MtaHttp.readHead(input) ?: run {
                closeQuietly(socket)
                return
            }
            log("收到请求 ${head.firstLine}")
            when (head.route) {
                "/websocket" -> handleWebSocket(socket, head)
                "/download" -> handleDownload(socket, head)
                else -> {
                    val out = socket.getOutputStream()
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    closeQuietly(socket)
                }
            }
        } catch (e: Exception) {
            log("连接处理失败: ${e.message}")
            closeQuietly(socket)
        }
    }

    private fun handleWebSocket(socket: Socket, head: MtaHttp.Head) {
        val wsConn = synchronized(lock) {
            if (ws != null || finished != null) {
                null
            } else {
                MtaWsConnection.serverHandshake(head, socket.getInputStream(), socket.getOutputStream())
                    ?.also { ws = it }
            }
        }
        if (wsConn == null) {
            closeQuietly(socket)
            return
        }
        log("WSS 已握手")
        val thread = Thread({ runWsProtocol(wsConn, socket) }, "mta-send-ws").apply { isDaemon = true }
        wsThread = thread
        thread.start()
    }

    private fun buildRequest(): MtaSendRequest {
        val files = sources.map { source ->
            MtaFileEntry(
                name = source.name.substringAfterLast('/').substringAfterLast('\\'),
                mimeType = mimeType,
                size = source.size,
            )
        }
        val first = files.firstOrNull()
        val total = if (text != null) text.toByteArray(Charsets.UTF_8).size.toLong() else totalBytes
        return MtaSendRequest(
            taskId = taskId,
            senderId = senderId,
            senderName = senderName,
            fileName = first?.name ?: "NekoShare.txt",
            fileCount = files.size.coerceAtLeast(1),
            totalSize = total,
            mimeType = if (text != null) "text/plain" else mimeType,
            files = files,
            catShareText = text,
        )
    }

    private fun runWsProtocol(wsConn: MtaWsConnection, socket: Socket) {
        try {
            socket.soTimeout = 1000
            // 1. versionNegotiation → wait ack
            val versionSeq = frameSeq.next()
            wsConn.sendText(MtaWsMessage.versionAction(versionSeq).serialize())
            val versionDeadline = System.currentTimeMillis() + 15_000
            var versionAcked = false
            while (running && finished == null && !versionAcked) {
                val msg = readMessage(wsConn) ?: continue
                if (msg.type == MtaWsMessage.TYPE_ACK && msg.name == MtaWsMessage.NAME_VERSION) {
                    versionAcked = true
                } else if (msg.type == MtaWsMessage.TYPE_ACTION && msg.name == MtaWsMessage.NAME_STATUS) {
                    handleStatus(wsConn, msg)
                }
                if (System.currentTimeMillis() > versionDeadline && !versionAcked) {
                    finish(Result(Kind.FAILED, "版本协商超时"))
                    return
                }
            }
            if (finished != null) return

            // 2. sendRequest → wait ack, download and status
            val requestSeq = frameSeq.next()
            val request = buildRequest()
            wsConn.sendText(MtaWsMessage.sendRequestAction(requestSeq, request).serialize())
            log("已发送 sendRequest task=${taskId} files=${request.fileCount} size=${request.totalSize}")
            val sentAt = System.currentTimeMillis()
            while (running && finished == null) {
                val msg = readMessage(wsConn)
                if (msg != null) {
                    if (msg.type == MtaWsMessage.TYPE_ACTION && msg.name == MtaWsMessage.NAME_STATUS) {
                        handleStatus(wsConn, msg)
                    } else if (msg.type == MtaWsMessage.TYPE_ACK && msg.name == MtaWsMessage.NAME_SEND_REQUEST) {
                        log("接收端已确认 sendRequest")
                    }
                }
                val now = System.currentTimeMillis()
                if (!downloadStarted && now - sentAt > 30_000L) {
                    sendStatus(wsConn, Mta.STATUS_TERMINATED, Mta.REASON_NO_RESPONSE)
                    finish(Result(Kind.REJECTED, Mta.REASON_NO_RESPONSE))
                } else if (downloadFinished.get() && now - downloadFinishedAt > 500L) {
                    finish(Result(Kind.SUCCESS))
                }
            }
        } catch (e: EOFException) {
            if (finished == null) finish(Result(Kind.FAILED, "连接已断开"))
        } catch (e: Exception) {
            if (finished == null) finish(Result(Kind.FAILED, e.message ?: "传输失败"))
        }
    }

    /** Returns null on a read timeout so callers can check deadlines. */
    private fun readMessage(wsConn: MtaWsConnection): MtaWsMessage? {
        return try {
            val text = wsConn.readText() ?: throw EOFException("peer closed")
            MtaWsMessage.parse(text)?.also { log("<< $text") }
        } catch (_: SocketTimeoutException) {
            null
        }
    }

    private fun handleStatus(wsConn: MtaWsConnection, msg: MtaWsMessage) {
        wsConn.sendText(msg.ack().serialize())
        val payload = msg.payload ?: return
        val status = MtaStatus.parse(payload)
        log("收到 status type=${status.type} reason=${status.reason}")
        when (status.type) {
            Mta.STATUS_OK -> finish(Result(Kind.SUCCESS))
            Mta.STATUS_INCOMPLETE -> finish(Result(Kind.INCOMPLETE, "对方未收齐"))
            Mta.STATUS_TERMINATED -> finish(Result(Kind.REJECTED, status.reason.orEmpty()))
            else -> finish(Result(Kind.FAILED, "未知状态 ${status.type}"))
        }
    }

    private fun sendStatus(wsConn: MtaWsConnection, type: Int, reason: String?) {
        val msg = MtaWsMessage.statusAction(frameSeq.next(), MtaStatus(taskId, type, reason))
        runCatching { wsConn.sendText(msg.serialize()) }
    }

    private fun handleDownload(socket: Socket, head: MtaHttp.Head) {
        val out = socket.getOutputStream()
        val id = head.query["taskId"]
        if (id != taskId) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            closeQuietly(socket)
            return
        }
        downloadStarted = true
        log("接收端开始下载 ZIP，taskId=$taskId")
        try {
            out.write(
                ("HTTP/1.1 200 OK\r\n" +
                    "content-length: 0\r\n" +
                    "transfer-encoding: chunked\r\n" +
                    "content-type: application/octet-stream\r\n" +
                    "connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
            )
            out.flush()
            val chunked = ChunkedOutputStream(out, 16376)
            val counting = sources.map { source ->
                source.copy(open = {
                    val input = source.open()
                    object : FilterInputStream(input) {
                        override fun read(): Int {
                            val b = super.read()
                            if (b >= 0) reportProgress(1)
                            return b
                        }

                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            val n = super.read(b, off, len)
                            if (n > 0) reportProgress(n.toLong())
                            return n
                        }
                    }
                })
            }
            MtaZip.write(chunked, counting)
            chunked.finish()
            downloadFinished.set(true)
            downloadFinishedAt = System.currentTimeMillis()
            log("ZIP 已发送完毕")
        } catch (e: Exception) {
            log("下载发送失败: ${e.message}")
            if (finished == null) finish(Result(Kind.FAILED, e.message ?: "发送失败"))
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun reportProgress(delta: Long) {
        val sent = sentBytes.addAndGet(delta)
        runCatching { onProgress(sent.coerceAtMost(totalBytes), totalBytes) }
    }

    private fun finish(result: Result) {
        val first = synchronized(lock) {
            if (finished != null) false else {
                finished = result
                true
            }
        }
        if (first) {
            log("发送会话结束: ${result.kind} ${result.reason}")
            done.countDown()
        }
    }

    /** Waits for the final status; returns a FAILED result on timeout. */
    fun awaitResult(timeoutMs: Long): Result {
        val completed = done.await(timeoutMs, TimeUnit.MILLISECONDS)
        return if (completed) finished ?: Result(Kind.FAILED, "未知错误")
        else Result(Kind.FAILED, "等待对方响应超时")
    }

    /** User-initiated cancel: notifies the peer and closes the session. */
    fun cancelByUser() {
        if (finished != null) return
        cancelled = true
        val wsConn = synchronized(lock) { ws }
        if (wsConn != null) sendStatus(wsConn, Mta.STATUS_TERMINATED, Mta.REASON_USER_REFUSE)
        finish(Result(Kind.CANCELLED, Mta.REASON_USER_REFUSE))
        Thread({
            try {
                Thread.sleep(250)
            } catch (_: InterruptedException) {
            }
            close()
        }, "mta-send-close").apply { isDaemon = true }.start()
    }

    /** Closes all sockets and stops the accept loop. */
    fun close() {
        running = false
        synchronized(lock) {
            runCatching { ws?.sendClose() }
            serverSocket?.let { runCatching { it.close() } }
            serverSocket = null
            openSockets.forEach { runCatching { it.close() } }
            openSockets.clear()
        }
    }

    private fun closeQuietly(socket: Socket) {
        runCatching { socket.close() }
        synchronized(lock) { openSockets.remove(socket) }
    }

    private class ChunkedOutputStream(private val out: OutputStream, private val max: Int) : OutputStream() {
        private val buffer = ByteArray(max)
        private var count = 0

        override fun write(b: Int) {
            buffer[count++] = b.toByte()
            if (count == max) flushChunk()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var o = off
            var remaining = len
            while (remaining > 0) {
                val room = max - count
                val n = minOf(room, remaining)
                System.arraycopy(b, o, buffer, count, n)
                count += n
                o += n
                remaining -= n
                if (count == max) flushChunk()
            }
        }

        override fun flush() = Unit

        fun finish() {
            flushChunk()
            MtaHttp.writeChunkEnd(out)
        }

        private fun flushChunk() {
            if (count > 0) {
                MtaHttp.writeChunk(out, buffer, 0, count)
                count = 0
            }
        }
    }
}

/**
 * Receiver side of an MTA v1 session. Connects to the sender phone's
 * `wss://<host>:<port>/websocket`, negotiates, downloads the chunked ZIP
 * from `/download?taskId=` and reports `status` back over WSS.
 *
 * [saveEntry] receives each ZIP entry (basename already stripped of paths)
 * and must consume the whole stream, returning the number of bytes read.
 */
class MtaReceiveClient(
    private val tlsContext: javax.net.ssl.SSLContext = MtaTls.clientContext(),
) {
    data class Result(
        val accepted: Boolean,
        val complete: Boolean = false,
        val text: String? = null,
        val files: List<MtaZip.Extracted> = emptyList(),
    )

    private val lock = Any()
    private val openSockets = LinkedHashSet<Socket>()
    @Volatile
    private var aborted = false

    /** Aborts any in-flight receive (user stopped receiving). */
    fun abort() {
        aborted = true
        synchronized(lock) {
            openSockets.forEach { runCatching { it.close() } }
            openSockets.clear()
        }
    }

    fun receive(
        host: String,
        port: Int,
        connectSocket: ((String, Int) -> Socket)? = null,
        acceptRequest: (MtaSendRequest) -> Boolean = { true },
        textSink: (String) -> Unit = {},
        saveEntry: (baseName: String, input: InputStream) -> Long,
        onProgress: (received: Long, total: Long) -> Unit = { _, _ -> },
        cancelCheck: () -> Boolean = { false },
        log: (String) -> Unit = {},
    ): Result {
        aborted = false
        val wsSocket = openTlsSocket(host, port, connectSocket)
        try {
            val ws = MtaWsConnection.connectClient(wsSocket, host, port)
                ?: throw MtaTransferException("WebSocket 握手失败")
            wsSocket.soTimeout = 20_000
            val frameSeq = MtaFrameSeq(java.util.Random(System.currentTimeMillis()).nextInt(9999) + 1)

            while (true) {
                if (aborted || cancelCheck()) throw MtaCancelledException()
                val text = ws.readText() ?: throw EOFException("连接已关闭")
                val msg = MtaWsMessage.parse(text) ?: continue
                if (msg.type != MtaWsMessage.TYPE_ACTION) continue
                when (msg.name) {
                    MtaWsMessage.NAME_VERSION -> {
                        val version = msg.payload?.get("version")?.toString()?.trim('"')?.toIntOrNull()
                            ?: Mta.PROTOCOL_VERSION
                        val accepted = minOf(version, Mta.PROTOCOL_VERSION)
                        val ack = MtaWsMessage(
                            MtaWsMessage.TYPE_ACK,
                            msg.id,
                            MtaWsMessage.NAME_VERSION,
                            buildVersionAck(accepted),
                        )
                        ws.sendText(ack.serialize())
                        log("版本协商完成 version=$accepted")
                    }

                    MtaWsMessage.NAME_SEND_REQUEST -> {
                        ws.sendText(msg.ack().serialize())
                        val payload = msg.payload
                        if (payload == null) {
                            sendStatus(ws, frameSeq, "", Mta.STATUS_INCOMPLETE, null)
                            return Result(accepted = false)
                        }
                        val request = MtaSendRequest.parse(payload)
                        log("收到 sendRequest task=${request.taskId} count=${request.fileCount} size=${request.totalSize} text=${request.catShareText != null}")
                        if (request.catShareText != null) {
                            if (aborted || cancelCheck()) {
                                throw MtaCancelledException()
                            }
                            textSink(request.catShareText)
                            val statusMsg = MtaWsMessage.statusAction(
                                frameSeq.next(),
                                MtaStatus(request.taskId, Mta.STATUS_OK),
                            )
                            ws.sendText(statusMsg.serialize())
                            awaitAck(ws, MtaWsMessage.NAME_STATUS)
                            return Result(accepted = true, complete = true, text = request.catShareText)
                        }
                        if (!acceptRequest(request)) {
                            val reject = MtaWsMessage.statusAction(
                                frameSeq.next(),
                                MtaStatus(request.taskId, Mta.STATUS_TERMINATED, Mta.REASON_USER_REFUSE),
                            )
                            ws.sendText(reject.serialize())
                            awaitAck(ws, MtaWsMessage.NAME_STATUS)
                            return Result(accepted = false)
                        }
                        return downloadAndAcknowledge(
                            ws = ws,
                            wsSocket = wsSocket,
                            frameSeq = frameSeq,
                            host = host,
                            port = port,
                            connectSocket = connectSocket,
                            request = request,
                            saveEntry = saveEntry,
                            onProgress = onProgress,
                            cancelCheck = cancelCheck,
                            log = log,
                        )
                    }

                    MtaWsMessage.NAME_STATUS -> {
                        val payload = msg.payload
                        if (payload != null) {
                            val status = MtaStatus.parse(payload)
                            if (status.type == Mta.STATUS_TERMINATED) {
                                ws.sendText(msg.ack().serialize())
                                throw MtaTransferException("对方已终止: ${status.reason.orEmpty()}")
                            }
                        }
                        ws.sendText(msg.ack().serialize())
                    }
                }
            }
        } catch (e: MtaCancelledException) {
            log("接收已取消")
            throw e
        } finally {
            closeQuietly(wsSocket)
        }
    }

    private fun downloadAndAcknowledge(
        ws: MtaWsConnection,
        wsSocket: Socket,
        frameSeq: MtaFrameSeq,
        host: String,
        port: Int,
        connectSocket: ((String, Int) -> Socket)?,
        request: MtaSendRequest,
        saveEntry: (String, InputStream) -> Long,
        onProgress: (Long, Long) -> Unit,
        cancelCheck: () -> Boolean,
        log: (String) -> Unit,
    ): Result {
        var complete = false
        var extracted: List<MtaZip.Extracted> = emptyList()
        try {
            val dlSocket = openTlsSocket(host, port, connectSocket)
            try {
                dlSocket.soTimeout = 15_000
                val rawOut = dlSocket.getOutputStream()
                val encodedTask = java.net.URLEncoder.encode(request.taskId, "UTF-8")
                val reqLine = "GET /download?taskId=$encodedTask HTTP/1.1\r\n" +
                    "Host: $host:$port\r\n" +
                    "Connection: close\r\n\r\n"
                rawOut.write(reqLine.toByteArray(Charsets.US_ASCII))
                rawOut.flush()
                val rawIn = BufferedInputStream(dlSocket.getInputStream())
                val head = MtaHttp.readHead(rawIn) ?: throw MtaTransferException("下载无响应")
                if (!head.firstLine.contains(" 200")) {
                    throw MtaTransferException("HTTP 下载失败: ${head.firstLine}")
                }
                val chunked = head.header("transfer-encoding")?.contains("chunked", ignoreCase = true) == true
                val bodyStream: InputStream = if (chunked) MtaHttp.ChunkedInputStream(rawIn) else rawIn
                val totalForProgress = request.totalSize
                val receivedProgress = AtomicLong(0L)
                log("开始下载 ZIP chunked=$chunked")

                extracted = MtaZip.unpack(bodyStream) { baseName, entryInput ->
                    val counting = object : FilterInputStream(entryInput) {
                        override fun read(): Int {
                            if (aborted || cancelCheck()) throw MtaCancelledException()
                            val b = super.read()
                            if (b >= 0) {
                                val got = receivedProgress.incrementAndGet()
                                runCatching { onProgress(got, totalForProgress) }
                            }
                            return b
                        }

                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (aborted || cancelCheck()) throw MtaCancelledException()
                            val n = super.read(b, off, len)
                            if (n > 0) {
                                val got = receivedProgress.addAndGet(n.toLong())
                                runCatching { onProgress(got, totalForProgress) }
                            }
                            return n
                        }
                    }
                    saveEntry(baseName, counting)
                }
                val totalGot = extracted.sumOf { it.bytes }
                complete = extracted.size == request.fileCount &&
                    (request.totalSize == 0L || totalGot == request.totalSize)
                log("下载完成 files=${extracted.size}/${request.fileCount} bytes=$totalGot/${request.totalSize} complete=$complete")
            } finally {
                closeQuietly(dlSocket)
            }
        } catch (e: MtaCancelledException) {
            sendStatusSafe(ws, frameSeq, request.taskId, Mta.STATUS_TERMINATED, Mta.REASON_USER_INTERRUPT)
            throw e
        } catch (e: Exception) {
            log("下载失败: ${e.message}")
            complete = false
        }
        val statusMsg = MtaWsMessage.statusAction(
            frameSeq.next(),
            MtaStatus(request.taskId, if (complete) Mta.STATUS_OK else Mta.STATUS_INCOMPLETE, null),
        )
        runCatching { wsSocket.soTimeout = 1500 }
        runCatching { ws.sendText(statusMsg.serialize()) }
        runCatching { awaitAck(ws, MtaWsMessage.NAME_STATUS) }
        runCatching { Thread.sleep(150) }
        return Result(accepted = true, complete = complete, files = extracted)
    }

    private fun sendStatusSafe(ws: MtaWsConnection, seq: MtaFrameSeq, taskId: String, type: Int, reason: String?) {
        val msg = MtaWsMessage.statusAction(seq.next(), MtaStatus(taskId, type, reason))
        runCatching { ws.sendText(msg.serialize()) }
        runCatching { awaitAck(ws, MtaWsMessage.NAME_STATUS) }
    }

    private fun sendStatus(ws: MtaWsConnection, seq: MtaFrameSeq, taskId: String, type: Int, reason: String?) {
        sendStatusSafe(ws, seq, taskId, type, reason)
    }

    private fun awaitAck(ws: MtaWsConnection, name: String) {
        val deadline = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < deadline) {
            val text = try {
                ws.readText()
            } catch (_: SocketTimeoutException) {
                continue
            } ?: return
            val msg = MtaWsMessage.parse(text) ?: continue
            if (msg.type == MtaWsMessage.TYPE_ACK && msg.name == name) return
        }
    }

    private fun buildVersionAck(version: Int) = buildJsonObject {
        put("version", version)
        put("threadLimit", Mta.THREAD_LIMIT)
    }

    private fun openTlsSocket(host: String, port: Int, connectSocket: ((String, Int) -> Socket)?): SSLSocket {
        val raw: Socket = connectSocket?.invoke(host, port)
            ?: Socket().also { it.connect(InetSocketAddress(host, port), 8000) }
        synchronized(lock) { openSockets.add(raw) }
        val ssl = tlsContext.socketFactory.createSocket(raw, host, port, true) as SSLSocket
        ssl.soTimeout = 15_000
        ssl.startHandshake()
        synchronized(lock) { openSockets.add(ssl) }
        return ssl
    }

    private fun closeQuietly(socket: Socket) {
        runCatching { socket.close() }
        synchronized(lock) { openSockets.remove(socket) }
    }
}
