package io.github.youzixstar.tietie.webshare

import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.core.net.toUri
import io.github.youzixstar.tietie.BuildConfig
import io.github.youzixstar.tietie.LanRole
import io.github.youzixstar.tietie.Logs
import io.github.youzixstar.tietie.OutboxMode
import io.github.youzixstar.tietie.SpeedCandle
import io.github.youzixstar.tietie.SpeedCandleRecorder
import io.github.youzixstar.tietie.StatusTone
import io.github.youzixstar.tietie.Store
import io.github.youzixstar.tietie.WebUiState
import io.github.youzixstar.tietie.formatBytes
import io.github.youzixstar.tietie.lansend.formatLanSpeed
import io.github.youzixstar.tietie.quietly
import java.io.ByteArrayInputStream
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

private class WebPrepException(message: String) : Exception(message)

/**
 * Local HTTP server manager: hosts the browser page and moves files/text
 * between this phone and any browser on the same local network.
 *
 * The server only listens while the web tab is in front, the app is in the
 * foreground and the user has switched it on.
 */
class WebTransferManager(
    private val context: Context,
    private val store: Store,
    private val emitCallback: (WebUiState) -> Unit,
) {
    private companion object {
        const val TAG = "WEBSHARE"
        const val PREFERRED_PORT = 8080
        const val RATE_SAMPLE_MS = 200L
    }

    private val lock = Any()

    @Volatile
    private var hotspotKeepAlive = false

    @Volatile
    private var hotspotListener: ((WebUiState) -> Unit)? = null
    private var state = WebUiState()
    private var alias: String = defaultAlias()
    private var tabActive = false
    private var foreground = true
    private var runtimeGen = 0

    @Volatile
    private var serverActive = false

    private var server: WebShareServer? = null
    private var sharedSource: WebShareSource? = null
    private var sharedPreparedAt = 0L

    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "tietie-webshare").apply { isDaemon = true }
    }
    private val tmpDir = File(context.filesDir, "webshare_tmp")

    // Speed candlestick sampling.
    private val speedRecorder = SpeedCandleRecorder()
    private var rateSampleAt = 0L
    private var rateSampleBytes = 0L

    // Active browser upload.
    private var activeUploadSession: String? = null
    private var uploadStartedAt = 0L
    private var uploadBytes = 0L
    private var lastUploadEmit = 0L

    // Active browser download.
    private var activeDownloadSession: String? = null
    private var downloadStartedAt = 0L
    private var downloadBytes = 0L
    private var lastDownloadEmit = 0L

    private fun emit(state: WebUiState) {
        hotspotListener?.invoke(state)
        emitCallback(state)
    }

    private fun resetSpeedLocked() {
        speedRecorder.reset()
        rateSampleAt = 0L
        rateSampleBytes = 0L
    }

    private fun sampleSpeedLocked(now: Long, bytes: Long, force: Boolean = false): List<SpeedCandle> {
        if (rateSampleAt == 0L) {
            rateSampleAt = now
            rateSampleBytes = bytes
            return speedRecorder.snapshot()
        }
        val dt = now - rateSampleAt
        if (dt <= 0L) return speedRecorder.snapshot()
        if (!force && dt < RATE_SAMPLE_MS) return speedRecorder.snapshot()
        val delta = (bytes - rateSampleBytes).coerceAtLeast(0L)
        val rate = delta / 1024f / (dt / 1000f)
        rateSampleAt = now
        rateSampleBytes = bytes
        return speedRecorder.sample(now, rate)
    }

    private fun defaultAlias(): String {
        val model = runCatching { Build.MODEL?.trim() }.getOrNull().orEmpty()
        return model.ifEmpty { "Android" }
    }

    private fun resetTransferLocked() {
        activeUploadSession = null
        activeDownloadSession = null
        uploadBytes = 0L
        downloadBytes = 0L
        lastUploadEmit = 0L
        lastDownloadEmit = 0L
        resetSpeedLocked()
    }

    // ------------------------------------------------------------------ lifecycle

    fun setRole(role: LanRole) {
        synchronized(lock) {
            if (state.role == role) return
            // 服务运行中也可切换发送/接收视图：两者共用同一个 HTTP 服务，不打断传输。
            if (state.running) {
                state = state.copy(role = role)
                emit(state)
                return
            }
            resetTransferLocked()
            state = state.copy(
                role = role,
                statusText = "",
                statusTone = StatusTone.NEUTRAL,
                transferName = "",
                transferBytes = 0L,
                transferTotal = 0L,
                progress = 0f,
                progressText = "",
                elapsedMs = 0L,
                speedKbPerSec = 0f,
                peerName = "",
                filesDone = 0,
                filesTotal = 0,
                speedCandles = emptyList(),
            )
            emit(state)
        }
    }

    fun setTabActive(active: Boolean) {
        val stop = synchronized(lock) {
            tabActive = active
            !active && !hotspotKeepAlive
        }
        if (stop) stopRuntime("", StatusTone.NEUTRAL)
    }

    fun onResume() {
        synchronized(lock) { foreground = true }
    }

    fun onPause() {
        val wasRunning = synchronized(lock) {
            foreground = false
            state.running && !hotspotKeepAlive
        }
        if (wasRunning) stopRuntime("", StatusTone.NEUTRAL)
    }

    fun stop() {
        synchronized(lock) {
            tabActive = false
            foreground = false
            hotspotKeepAlive = false
        }
        stopRuntime("", StatusTone.NEUTRAL)
    }

    fun permissionDenied() {
        synchronized(lock) {
            if (state.running) return
            state = state.copy(statusText = "需要本地网络权限", statusTone = StatusTone.DANGER)
            emit(state)
        }
    }

    // ------------------------------------------------------------------ toggle

    fun setHotspotListener(listener: ((WebUiState) -> Unit)?) {
        hotspotListener = listener
    }

    /** Keeps the HTTP server alive across tab switches / transient pauses for hotspot hosting. */
    fun setHotspotKeepAlive(enabled: Boolean) {
        synchronized(lock) { hotspotKeepAlive = enabled }
    }

    /** True when the HTTP server is currently running. */
    fun isServerRunning(): Boolean = synchronized(lock) { state.running }

    /** Starts (or reuses) the HTTP server for a hotspot session. */
    fun startForHotspot() {
        val running = synchronized(lock) {
            hotspotKeepAlive = true
            state.running
        }
        if (running) {
            emit(synchronized(lock) { state })
        } else {
            startRuntime()
        }
    }

    /** Stops the server started for hotspot hosting and clears keep-alive. */
    fun stopServerForHotspot() {
        synchronized(lock) { hotspotKeepAlive = false }
        stopRuntime("已停止网页服务", StatusTone.NEUTRAL)
    }

    fun toggle() {
        val wasRunning = synchronized(lock) { state.running }
        if (wasRunning) {
            Logs.i(TAG, "stopping web server role=${state.role}")
            hotspotKeepAlive = false
            stopRuntime("已停止网页服务", StatusTone.NEUTRAL)
            return
        }
        startRuntime()
    }

    private fun startRuntime() {
        // 发送/接收只是两个视图，开服务时总是把当前出件内容挂上去（没有就只开服务）。
        val prepared: WebShareSource? = try {
            prepareSharedSource()
        } catch (e: WebPrepException) {
            synchronized(lock) {
                state = state.copy(statusText = e.message ?: "准备分享内容失败", statusTone = StatusTone.DANGER)
                emit(state)
            }
            return
        }
        val gen: Int
        synchronized(lock) {
            if (state.running) return
            gen = ++runtimeGen
            sharedSource = prepared
            sharedPreparedAt = SystemClock.elapsedRealtime()
            resetTransferLocked()
            state = state.copy(
                running = true,
                statusText = "正在开启…",
                statusTone = StatusTone.ACCENT,
                urls = emptyList(),
                port = 0,
                localAlias = alias,
                transferName = "",
                transferBytes = 0L,
                transferTotal = 0L,
                progress = 0f,
                progressText = "",
                elapsedMs = 0L,
                speedKbPerSec = 0f,
                peerName = "",
                filesDone = 0,
                filesTotal = 0,
                speedCandles = emptyList(),
            )
            emit(state)
        }
        executor.execute { startServer(gen) }
    }

    private fun prepareSharedSource(): WebShareSource? {
        val mode = store.getOutboxMode()
        if (mode == OutboxMode.FILE) {
            val file = store.getOutgoingFile() ?: return null
            if (file.completed) throw WebPrepException("这个文件已发送完成，请重新选择")
            if (file.totalSize <= 0L) throw WebPrepException("文件为空")
            val mime = runCatching { context.contentResolver.getType(file.uri.toUri()) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: "application/octet-stream"
            val uri = file.uri.toUri()
            return WebShareSource(
                id = UUID.randomUUID().toString(),
                name = file.name,
                mime = mime,
                size = file.totalSize,
                isText = false,
                text = null,
                open = { context.contentResolver.openInputStream(uri) },
            )
        }
        val text = store.getOutbox()
        if (text.isEmpty()) return null
        val bytes = text.toByteArray(Charsets.UTF_8)
        return WebShareSource(
            id = UUID.randomUUID().toString(),
            name = "文字.txt",
            mime = "text/plain",
            size = bytes.size.toLong(),
            isText = true,
            text = text,
            open = { ByteArrayInputStream(bytes) },
        )
    }

    private fun startServer(gen: Int) {
        var srv: WebShareServer? = null
        try {
            val page = runCatching {
                context.assets.open("web/index.html").use { it.readBytes() }
            }.getOrElse { e ->
                Logs.e(TAG, "failed to load web page asset", e)
                "<!doctype html><meta charset=\"utf-8\"><title>NekoShare</title><p>网页资源加载失败，请重新安装应用。</p>".toByteArray(Charsets.UTF_8)
            }
            val instance = WebShareServer(
                pageBytes = page,
                tmpDir = tmpDir,
                version = BuildConfig.VERSION_NAME,
                listener = serverListener,
            )
            srv = instance
            val boundPort = instance.start(PREFERRED_PORT)
            var urls = localUrls(boundPort)
            if (urls.isEmpty() && hotspotKeepAlive) {
                for (attempt in 0 until 15) {
                    Thread.sleep(200L)
                    urls = localUrls(boundPort)
                    if (urls.isNotEmpty()) break
                }
            }
            if (urls.isEmpty()) {
                quietly { instance.stop() }
                synchronized(lock) {
                    if (gen == runtimeGen) {
                        serverActive = false
                        server = null
                        sharedSource = null
                        state = state.copy(
                            running = false,
                            statusText = "未连接局域网",
                            statusTone = StatusTone.DANGER,
                            urls = emptyList(),
                            port = 0,
                        )
                        emit(state)
                    }
                }
                return
            }
            var accepted = false
            synchronized(lock) {
                if (gen == runtimeGen && state.running) {
                    server = instance
                    serverActive = true
                    val item = sharedSource
                    val status = if (item != null) {
                        "已开启 · 分享「${if (item.isText) "文字" else item.name}」"
                    } else {
                        "已开启，等待浏览器"
                    }
                    state = state.copy(
                        statusText = status,
                        statusTone = StatusTone.ACCENT,
                        urls = urls,
                        port = boundPort,
                        localAlias = alias,
                    )
                    emit(state)
                    accepted = true
                }
            }
            if (!accepted) {
                quietly { instance.stop() }
                return
            }
            Logs.i(TAG, "web server ready gen=$gen port=$boundPort urls=$urls role=${state.role}")
        } catch (e: Exception) {
            Logs.e(TAG, "start web server failed", e)
            quietly { srv?.stop() }
            synchronized(lock) {
                if (gen == runtimeGen) {
                    serverActive = false
                    server = null
                    sharedSource = null
                    state = state.copy(
                        running = false,
                        statusText = "启动失败",
                        statusTone = StatusTone.DANGER,
                        urls = emptyList(),
                        port = 0,
                    )
                    emit(state)
                }
            }
        }
    }

    private fun stopRuntime(message: String, tone: StatusTone) {
        var srv: WebShareServer? = null
        var wasRunning = false
        synchronized(lock) {
            runtimeGen++
            wasRunning = state.running || serverActive || server != null
            serverActive = false
            srv = server
            server = null
            sharedSource = null
            resetTransferLocked()
            if (wasRunning || message.isNotEmpty()) {
                state = state.copy(
                    running = false,
                    statusText = message,
                    statusTone = tone,
                    urls = emptyList(),
                    port = 0,
                    transferName = "",
                    transferBytes = 0L,
                    transferTotal = 0L,
                    progress = 0f,
                    progressText = "",
                    elapsedMs = 0L,
                    speedKbPerSec = 0f,
                    peerName = "",
                    filesDone = 0,
                    filesTotal = 0,
                    speedCandles = emptyList(),
                )
                emit(state)
            }
        }
        quietly { srv?.stop() }
    }

    // ------------------------------------------------------------------ server listener

    private val serverListener = object : WebShareServerListener {
        override fun deviceName(): String = alias

        override fun sharedItem(): WebShareSource? = synchronized(lock) {
            if (state.running) sharedSource else null
        }

        override fun isAcceptingUploads(): Boolean = synchronized(lock) {
            state.running && serverActive
        }

        override fun onUploadStarted(remote: String, sessionId: String, name: String, total: Long) {
            val now = SystemClock.elapsedRealtime()
            synchronized(lock) {
                if (!serverActive || !state.running) return
                activeUploadSession = sessionId
                uploadStartedAt = now
                uploadBytes = 0L
                lastUploadEmit = 0L
                resetSpeedLocked()
                state = state.copy(
                    statusText = "正在接收「$name」",
                    statusTone = StatusTone.ACCENT,
                    transferName = name,
                    transferTotal = total.coerceAtLeast(0L),
                    transferBytes = 0L,
                    progress = 0f,
                    progressText = "",
                    elapsedMs = 0L,
                    speedKbPerSec = 0f,
                    peerName = remote,
                    filesDone = 0,
                    filesTotal = 1,
                    speedCandles = emptyList(),
                )
                emit(state)
            }
        }

        override fun onUploadProgress(
            remote: String,
            sessionId: String,
            name: String,
            bytes: Long,
            total: Long,
        ) {
            val now = SystemClock.elapsedRealtime()
            synchronized(lock) {
                if (sessionId != activeUploadSession || !state.running) return
                if (bytes < uploadBytes) return
                uploadBytes = bytes
                val effectiveTotal = if (total > 0L) total else state.transferTotal
                val done = effectiveTotal > 0L && bytes >= effectiveTotal
                if (!done && now - lastUploadEmit < 100L) return
                lastUploadEmit = now
                val elapsed = (now - uploadStartedAt).coerceAtLeast(1L)
                val speed = bytes / 1024f / (elapsed / 1000f)
                state = state.copy(
                    transferBytes = bytes,
                    transferTotal = effectiveTotal,
                    progress = if (effectiveTotal > 0L) (bytes.toFloat() / effectiveTotal.toFloat()).coerceIn(0f, 1f) else 0f,
                    elapsedMs = elapsed,
                    speedKbPerSec = speed,
                    progressText = if (effectiveTotal > 0L) {
                        "${formatBytes(bytes)} / ${formatBytes(effectiveTotal)} · ${formatLanSpeed(speed)}"
                    } else {
                        "${formatBytes(bytes)} · ${formatLanSpeed(speed)}"
                    },
                    speedCandles = sampleSpeedLocked(now, bytes, force = done),
                )
                emit(state)
            }
        }

        override fun onUploadFinished(
            remote: String,
            sessionId: String,
            name: String,
            tempFile: File,
        ): Boolean {
            val entry = try {
                store.receiveLanFile(tempFile, name)
            } catch (e: Exception) {
                Logs.e(TAG, "saving browser upload failed for '$name'", e)
                null
            }
            val now = SystemClock.elapsedRealtime()
            synchronized(lock) {
                if (activeUploadSession == sessionId) {
                    activeUploadSession = null
                }
                if (!state.running) return entry != null
                if (entry != null) {
                    val total = state.transferTotal.takeIf { it > 0L } ?: entry.fileSize
                    val elapsed = (now - uploadStartedAt).coerceAtLeast(1L)
                    val got = maxOf(uploadBytes, entry.fileSize)
                    val speed = got / 1024f / (elapsed / 1000f)
                    state = state.copy(
                        statusText = "已收到「${entry.fileName}」",
                        statusTone = StatusTone.ACCENT,
                        transferName = entry.fileName,
                        transferBytes = got,
                        transferTotal = total,
                        progress = 1f,
                        elapsedMs = elapsed,
                        speedKbPerSec = speed,
                        progressText = "${formatBytes(got)} · 已保存到手机",
                        filesDone = 1,
                        filesTotal = 1,
                        speedCandles = sampleSpeedLocked(now, got, force = true),
                    )
                    emit(state)
                    Logs.i(TAG, "browser upload saved '${entry.fileName}' from $remote (${entry.fileSize}B)")
                } else {
                    state = state.copy(statusText = "保存文件失败", statusTone = StatusTone.DANGER)
                    emit(state)
                }
            }
            return entry != null
        }

        override fun onUploadFailed(remote: String, sessionId: String, name: String, reason: String) {
            synchronized(lock) {
                if (activeUploadSession == sessionId) activeUploadSession = null
                if (!state.running) return
                state = state.copy(statusText = "接收「$name」失败：$reason", statusTone = StatusTone.DANGER)
                emit(state)
            }
        }

        override fun onTextReceived(remote: String, text: String): Boolean {
            return try {
                store.receiveLanText(text)
                val bytes = text.toByteArray(Charsets.UTF_8).size.toLong()
                synchronized(lock) {
                    if (!state.running) return true
                    activeUploadSession = null
                    resetSpeedLocked()
                    state = state.copy(
                        statusText = "已收到文字",
                        statusTone = StatusTone.ACCENT,
                        transferName = "文字",
                        transferBytes = bytes,
                        transferTotal = bytes,
                        progress = 1f,
                        progressText = formatBytes(bytes),
                        elapsedMs = 0L,
                        speedKbPerSec = 0f,
                        peerName = remote,
                        filesDone = 1,
                        filesTotal = 1,
                        speedCandles = emptyList(),
                    )
                    emit(state)
                }
                true
            } catch (e: Exception) {
                Logs.e(TAG, "saving browser text failed", e)
                false
            }
        }

        override fun onDownloadStarted(remote: String, sessionId: String, item: WebShareSource) {
            val now = SystemClock.elapsedRealtime()
            synchronized(lock) {
                if (!serverActive || !state.running) return
                activeDownloadSession = sessionId
                downloadStartedAt = now
                downloadBytes = 0L
                lastDownloadEmit = 0L
                resetSpeedLocked()
                state = state.copy(
                    statusText = "正在发送「${if (item.isText) "文字" else item.name}」",
                    statusTone = StatusTone.ACCENT,
                    transferName = if (item.isText) "文字" else item.name,
                    transferTotal = item.size,
                    transferBytes = 0L,
                    progress = 0f,
                    progressText = "",
                    elapsedMs = 0L,
                    speedKbPerSec = 0f,
                    peerName = remote,
                    filesDone = 0,
                    filesTotal = 1,
                    speedCandles = emptyList(),
                )
                emit(state)
            }
        }

        override fun onDownloadProgress(
            remote: String,
            sessionId: String,
            item: WebShareSource,
            bytes: Long,
        ) {
            val now = SystemClock.elapsedRealtime()
            synchronized(lock) {
                if (sessionId != activeDownloadSession || !state.running) return
                downloadBytes = bytes
                val total = item.size.coerceAtLeast(0L)
                val done = total > 0L && bytes >= total
                if (!done && now - lastDownloadEmit < 100L) return
                lastDownloadEmit = now
                val elapsed = (now - downloadStartedAt).coerceAtLeast(1L)
                val speed = bytes / 1024f / (elapsed / 1000f)
                state = state.copy(
                    transferBytes = bytes,
                    transferTotal = total,
                    progress = if (total > 0L) (bytes.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f,
                    elapsedMs = elapsed,
                    speedKbPerSec = speed,
                    progressText = if (total > 0L) {
                        "${formatBytes(bytes)} / ${formatBytes(total)} · ${formatLanSpeed(speed)}"
                    } else {
                        "${formatBytes(bytes)} · ${formatLanSpeed(speed)}"
                    },
                    speedCandles = sampleSpeedLocked(now, bytes, force = done),
                )
                emit(state)
            }
        }

        override fun onDownloadFinished(
            remote: String,
            sessionId: String,
            item: WebShareSource,
            completed: Boolean,
        ) {
            val now = SystemClock.elapsedRealtime()
            synchronized(lock) {
                if (activeDownloadSession == sessionId) activeDownloadSession = null
                if (!state.running) return
                val total = item.size.coerceAtLeast(0L)
                val elapsed = (now - downloadStartedAt).coerceAtLeast(1L)
                if (completed) {
                    val got = maxOf(downloadBytes, total)
                    val speed = got / 1024f / (elapsed / 1000f)
                    state = state.copy(
                        statusText = if (item.isText) "文字已被浏览器复制" else "「${item.name}」已下载完成",
                        statusTone = StatusTone.ACCENT,
                        transferBytes = got,
                        transferTotal = total,
                        progress = 1f,
                        elapsedMs = elapsed,
                        speedKbPerSec = speed,
                        progressText = "${formatBytes(got)} · ${formatLanSpeed(speed)}",
                        filesDone = 1,
                        filesTotal = 1,
                        speedCandles = sampleSpeedLocked(now, got, force = true),
                    )
                } else {
                    state = state.copy(
                        statusText = "浏览器中断了下载",
                        statusTone = StatusTone.NEUTRAL,
                    )
                }
                emit(state)
                if (completed) {
                    Logs.i(TAG, "browser download '${item.name}' finished from $remote in ${elapsed}ms")
                }
            }
        }

        override fun log(message: String) {
            Logs.i(TAG, message)
        }
    }

    // ------------------------------------------------------------------ local addresses

    private fun localUrls(port: Int): List<String> {
        val result = LinkedHashSet<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (ni in Collections.list(interfaces)) {
                try {
                    if (!ni.isUp || ni.isLoopback) continue
                    val name = ni.name?.lowercase(Locale.US).orEmpty()
                    if (name.startsWith("rmnet") || name.startsWith("ccmni") ||
                        name.startsWith("tun") || name.startsWith("ppp") ||
                        name.startsWith("dummy")
                    ) {
                        continue
                    }
                    for (addr in Collections.list(ni.inetAddresses)) {
                        if (addr !is Inet4Address) continue
                        if (addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                        val host = addr.hostAddress?.substringBefore('%')?.trim().orEmpty()
                        if (host.isEmpty()) continue
                        result.add("http://$host:$port")
                    }
                } catch (_: Exception) {
                    // Interface vanished while enumerating.
                }
            }
        } catch (e: Exception) {
            Logs.w(TAG, "enumerating network interfaces failed", e)
        }
        return result.sortedWith(
            compareBy<String>(
                { url ->
                    val host = url.substringAfter("://").substringBefore(':')
                    val private = host.startsWith("192.168.") || host.startsWith("10.") ||
                        (host.startsWith("172.") && host.split('.').getOrNull(1)?.toIntOrNull() in 16..31)
                    if (private) 0 else 1
                },
                { it },
            ),
        )
    }
}
