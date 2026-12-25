package io.github.youzixstar.tietie.huaweishare

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

/** Buffered TCP channel that frames the Huawei Share wire format and DFile packets. */
internal class HsChannel(private val socket: Socket, val peer: String) : Closeable {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()
    private var pending = ByteArray(0)

    @Volatile
    var closeReason: String = "open"
        private set

    val isClosed: Boolean get() = closeReason != "open"

    val localIp: String
        get() = try {
            socket.localAddress?.hostAddress ?: "0.0.0.0"
        } catch (_: Exception) {
            "0.0.0.0"
        }

    val bufferedLen: Int get() = pending.size

    fun setReadTimeout(ms: Int) {
        try {
            socket.soTimeout = ms.coerceAtLeast(1)
        } catch (_: Exception) {
        }
    }

    fun transmit(data: ByteArray) {
        try {
            output.write(data)
            output.flush()
        } catch (e: IOException) {
            closeReason = "write-error"
            val timeout = e is SocketTimeoutException
            throw HsException(if (timeout) "发送超时，对方可能已离线" else "发送失败：${e.message ?: "连接已断开"}")
        }
    }

    private fun appendPending(data: ByteArray, n: Int) {
        if (n <= 0) return
        val old = pending.size
        val grown = pending.copyOf(old + n)
        System.arraycopy(data, 0, grown, old, n)
        pending = grown
    }

    private fun takePending(n: Int): ByteArray {
        val out = pending.copyOfRange(0, n)
        pending = if (n == pending.size) ByteArray(0) else pending.copyOfRange(n, pending.size)
        return out
    }

    private fun fillOnce(want: Int, timeoutMs: Long): Int {
        val size = want.coerceIn(1, 65536)
        val buf = ByteArray(size)
        try {
            socket.soTimeout = timeoutMs.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
            val n = input.read(buf)
            if (n < 0) {
                closeReason = "eof"
                return 0
            }
            appendPending(buf, n)
            return n
        } catch (_: SocketTimeoutException) {
            return 0
        } catch (e: IOException) {
            closeReason = "read-error"
            throw HsException("接收失败：${e.message ?: "连接已断开"}")
        }
    }

    fun putBack(data: ByteArray) {
        if (data.isEmpty()) return
        val merged = ByteArray(data.size + pending.size)
        System.arraycopy(data, 0, merged, 0, data.size)
        System.arraycopy(pending, 0, merged, data.size, pending.size)
        pending = merged
    }

    /** Waits for a whole frame. Returns null only on timeout; EOF yields an exception. */
    fun readFrame(timeoutMs: Long): ByteArray {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (pending.size >= HsCodec.FRAME_HEADER) {
                val total = HsCodec.frameTotalSize(pending, 0)
                if (pending.size >= total) return takePending(total)
                val want = minOf(65536, total - pending.size)
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) throw HsException("等待对端响应超时")
                fillOnce(want, remaining)
                if (closeReason == "eof") throw HsException("连接被对方提前关闭")
                if (closeReason == "read-error") throw HsException("连接读取失败")
                continue
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) throw HsException("等待对端响应超时")
            val want = HsCodec.FRAME_HEADER - pending.size
            val before = pending.size
            fillOnce(want, remaining)
            if (pending.size == before) {
                if (closeReason == "eof") throw HsException("连接被对方提前关闭")
                if (closeReason == "read-error") throw HsException("连接读取失败")
            }
        }
    }

    /** Non-blocking-ish frame read: null on timeout/EOF, throws on malformed data. */
    fun tryReadFrame(timeoutMs: Long): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (pending.size >= HsCodec.FRAME_HEADER) {
                val total = HsCodec.frameTotalSize(pending, 0)
                if (pending.size >= total) return takePending(total)
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) return null
                fillOnce(minOf(65536, total - pending.size), remaining)
                if (closeReason == "eof" || closeReason == "read-error") return null
                continue
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return null
            val before = pending.size
            fillOnce(HsCodec.FRAME_HEADER - pending.size, remaining)
            if (closeReason == "eof" || closeReason == "read-error") return null
            if (pending.size == before && System.currentTimeMillis() >= deadline) return null
        }
    }

    /** Reads one raw DFile packet (8-byte header + payload); null on timeout/EOF. */
    fun tryReadDfile(timeoutMs: Long): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (pending.size >= 8) {
                val size = HsCodec.be16(pending, 6)
                val total = 8 + size
                if (pending.size >= total) return takePending(total)
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) return null
                fillOnce(minOf(65536, total - pending.size), remaining)
                if (closeReason == "eof" || closeReason == "read-error") return null
                continue
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return null
            fillOnce(8 - pending.size, remaining)
            if (closeReason == "eof" || closeReason == "read-error") return null
            if (pending.size < 8 && System.currentTimeMillis() >= deadline) return null
        }
    }

    /** Reads one raw byte-channel frame (16-byte header + payload); null on timeout/EOF. */
    fun tryReadBytesFrame(timeoutMs: Long): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (pending.size >= 16) {
                val magic = HsCodec.le32(pending, 0)
                val size = HsCodec.le32(pending, 12)
                if (magic != HsCodec.MAGIC || size < 13 || size > 8 * 1024 * 1024) {
                    closeReason = "format-error"
                    throw HsException("字节帧头异常")
                }
                val total = 16 + size
                if (pending.size >= total) return takePending(total)
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) return null
                fillOnce(minOf(65536, total - pending.size), remaining)
                if (closeReason == "eof" || closeReason == "read-error") return null
                continue
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return null
            fillOnce(16 - pending.size, remaining)
            if (closeReason == "eof" || closeReason == "read-error") return null
            if (pending.size < 16 && System.currentTimeMillis() >= deadline) return null
        }
    }

    fun readDfile(timeoutMs: Long): ByteArray {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val packet = tryReadDfile(minOf(200L, (deadline - System.currentTimeMillis()).coerceAtLeast(1)))
            if (packet != null) return packet
            if (closeReason == "eof") throw HsException("连接被对方提前关闭")
            if (closeReason == "read-error") throw HsException("连接读取失败")
            if (System.currentTimeMillis() >= deadline) throw HsException("等待对端数据超时")
        }
    }

    fun shutdown() {
        closeReason = "shutdown"
        runCatching { socket.close() }
    }

    fun gracefulClose(idleMs: Long) {
        if (!closeReason.startsWith("eof") && !closeReason.startsWith("read") && closeReason != "write-error") {
            closeReason = "closed"
        } else {
            closeReason = "closed"
        }
        runCatching { socket.shutdownOutput() }
        val deadline = System.currentTimeMillis() + idleMs
        val buf = ByteArray(4096)
        runCatching {
            socket.soTimeout = 20
            while (System.currentTimeMillis() < deadline) {
                val n = try { input.read(buf) } catch (_: SocketTimeoutException) { 0 } catch (_: Exception) { -1 }
                if (n < 0) break
            }
        }
        runCatching { socket.close() }
    }

    override fun close() {
        shutdown()
    }

    companion object {
        fun connect(ip: String, port: Int, timeoutMs: Long): HsChannel {
            val addr = try {
                InetSocketAddress(InetAddress.getByName(ip), port)
            } catch (e: Exception) {
                throw HsException("地址非法：$ip:$port")
            }
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.keepAlive = true
                runCatching {
                    socket.sendBufferSize = 1024 * 1024
                    socket.receiveBufferSize = 1024 * 1024
                }
                socket.connect(addr, timeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                socket.soTimeout = 0
            } catch (e: Exception) {
                runCatching { socket.close() }
                throw HsException("连不上 $ip:$port：${e.message ?: "连接失败"}")
            }
            return HsChannel(socket, ip)
        }

        fun fromSocket(socket: Socket, peerHint: String = ""): HsChannel {
            runCatching {
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.sendBufferSize = 1024 * 1024
                socket.receiveBufferSize = 1024 * 1024
            }
            val peer = peerHint.ifEmpty { socket.inetAddress?.hostAddress ?: "" }
            return HsChannel(socket, peer)
        }
    }
}

internal class HsListener private constructor(private val server: ServerSocket, val port: Int) : Closeable {
    fun tryAccept(): HsChannel? = try {
        server.soTimeout = 5
        val socket = server.accept()
        HsChannel.fromSocket(socket)
    } catch (_: SocketTimeoutException) {
        null
    } catch (_: Exception) {
        null
    }

    fun accept(timeoutMs: Long): HsChannel {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) throw HsException("等不到对方建立数据通道")
            try {
                server.soTimeout = remaining.coerceAtMost(200).toInt().coerceAtLeast(1)
                return HsChannel.fromSocket(server.accept())
            } catch (_: SocketTimeoutException) {
                continue
            } catch (e: Exception) {
                throw HsException("接收连接失败：${e.message ?: "未知错误"}")
            }
        }
    }

    override fun close() {
        runCatching { server.close() }
    }

    companion object {
        fun bind(ip: String, port: Int = 0): HsListener {
            val server = ServerSocket()
            try {
                server.reuseAddress = true
                server.bind(InetSocketAddress(InetAddress.getByName(if (ip.isEmpty()) "0.0.0.0" else ip), port))
            } catch (e: Exception) {
                runCatching { server.close() }
                throw HsException("监听 $ip:$port 失败：${e.message ?: "端口被占用"}")
            }
            return HsListener(server, server.localPort)
        }
    }
}
