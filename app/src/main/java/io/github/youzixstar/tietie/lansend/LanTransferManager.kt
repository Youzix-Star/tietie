package io.github.youzixstar.tietie.lansend

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import io.github.youzixstar.tietie.LanDevice
import io.github.youzixstar.tietie.LanRole
import io.github.youzixstar.tietie.LanUiState
import io.github.youzixstar.tietie.Logs
import io.github.youzixstar.tietie.OutboxMode
import io.github.youzixstar.tietie.SpeedCandle
import io.github.youzixstar.tietie.SpeedCandleRecorder
import io.github.youzixstar.tietie.StatusTone
import io.github.youzixstar.tietie.Store
import io.github.youzixstar.tietie.formatBytes
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

private class SendPrepException(message: String) : Exception(message)

private class SendPayload(
    val isText: Boolean,
    val name: String,
    val size: Long,
    val mime: String,
    val preview: String?,
    val textBytes: ByteArray?,
    val uri: String?,
)

/**
 * LocalSend-compatible LAN transfer manager: multicast discovery, the
 * receiver HTTP server and the sending HTTP/HTTPS client.
 *
 * The runtime (discovery + server) lives while the LAN tab is in front and
 * the app is resumed. Sending runs one transfer; receiving auto-accepts
 * uploads only while the receive side is switched on.
 */
class LanTransferManager(
    private val context: Context,
    private val store: Store,
    private val emit: (LanUiState) -> Unit,
) {
    private companion object {
        const val TAG = "LANSEND"
        const val REGISTER_THROTTLE_MS = 1500L

        /** Minimum gap between two windowed-speed observations fed to the candle recorder. */
        const val RATE_SAMPLE_MS = 200L
    }

    private val lock = Any()
    private var state = LanUiState()
    private var identity: LocalSendIdentity? = null
    private var client: LocalSendClient? = null
    private var server: LocalSendServer? = null
    private var discovery: LocalSendDiscovery? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var runtimeStarted = false
    private var runtimeGen = 0
    private var tabActive = false
    private var foreground = true
    private var port = LS_DEFAULT_PORT
    private var alias: String = defaultAlias()
    private var announceFuture: ScheduledFuture<*>? = null

    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "tietie-lansend").apply { isDaemon = true }
    }
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "tietie-lansend-timer").apply { isDaemon = true }
    }

    private val deviceMap = LinkedHashMap<String, LanDevice>()
    private val lastRegisterAt = HashMap<String, Long>()
    private val tmpDir = File(context.filesDir, "lansend_tmp")

    // Sending state
    private var sendGen = 0
    @Volatile
    private var sendCancelled = false
    @Volatile
    private var activeConn: HttpURLConnection? = null
    private var sendStartedAt = 0L
    private var lastSendEmit = 0L

    // Receiving state
    private var receiveSessionId: String? = null
    private var receiveFiles: Map<String, FileMeta> = emptyMap()
    private val receiveBytes = HashMap<String, Long>()
    private val receiveFailed = HashSet<String>()
    private var receiveDone = 0
    private var receiveStartedAt = 0L
    private var lastReceiveEmit = 0L

    // Speed candlestick sampling (shared: only one direction runs at a time)
    private val speedRecorder = SpeedCandleRecorder()
    private var rateSampleAt = 0L
    private var rateSampleBytes = 0L

    private fun resetSpeedLocked() {
        speedRecorder.reset()
        rateSampleAt = 0L
        rateSampleBytes = 0L
    }

    /** Turns the bytes moved since the previous observation into a KB/s sample. */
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

    // ------------------------------------------------------------------ lifecycle

    fun setTabActive(active: Boolean) {
        val changed = synchronized(lock) {
            if (tabActive == active) false else {
                tabActive = active
                true
            }
        }
        if (changed) reconcile()
    }

    fun onPause() {
        val shouldStop = synchronized(lock) {
            foreground = false
            runtimeStarted
        }
        if (shouldStop) stopRuntime()
    }

    fun onResume() {
        synchronized(lock) { foreground = true }
        reconcile()
    }

    fun stop() {
        synchronized(lock) {
            tabActive = false
            foreground = false
        }
        stopRuntime()
    }

    private fun reconcile() {
        var action = 0
        synchronized(lock) {
            val want = tabActive && foreground
            if (want && !runtimeStarted) {
                runtimeStarted = true
                action = 1
                prepareStartStateLocked()
            } else if (!want && runtimeStarted) {
                action = 2
            }
        }
        when (action) {
            1 -> launchRuntime()
            2 -> stopRuntime()
        }
    }

    private fun prepareStartStateLocked() {
        runtimeGen++
        deviceMap.clear()
        lastRegisterAt.clear()
        resetReceiveTrackingLocked()
        state = state.copy(
            running = false,
            discovering = true,
            devices = emptyList(),
            selectedId = null,
            localAlias = alias,
            transferName = "",
            transferBytes = 0L,
            transferTotal = 0L,
            progress = 0f,
            progressText = "",
            elapsedMs = 0L,
            speedKbPerSec = 0f,
            peerName = "",
            pinRequired = false,
            pinError = false,
            filesDone = 0,
            filesTotal = 0,
            statusText = "正在搜索附近设备…",
            statusTone = StatusTone.NEUTRAL,
            speedCandles = emptyList(),
        )
        emit(state)
    }

    private fun launchRuntime() {
        val gen = synchronized(lock) { runtimeGen }
        executor.execute { prepareRuntime(gen) }
    }

    private fun prepareRuntime(gen: Int) {
        var srv: LocalSendServer? = null
        var disc: LocalSendDiscovery? = null
        var lockObj: WifiManager.MulticastLock? = null
        try {
            val dir = File(context.filesDir, "lansend")
            val id = LocalSendIdentity.loadOrCreate(dir)
            synchronized(lock) {
                if (gen != runtimeGen || !runtimeStarted) return
                identity = id
            }
            val cl = LocalSendClient(id)
            val serverInstance = LocalSendServer(tmpDir, serverListener)
            val boundPort = serverInstance.start(LS_DEFAULT_PORT)
            srv = serverInstance
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            lockObj = try {
                wifi?.createMulticastLock("tietie-lansend")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (_: Exception) {
                null
            }
            val discoveryInstance = LocalSendDiscovery(LS_DEFAULT_PORT)
            disc = discoveryInstance
            val discoveryOk = try {
                discoveryInstance.start(discoveryListener)
            } catch (_: Exception) {
                false
            }
            var accepted = false
            synchronized(lock) {
                if (gen == runtimeGen && runtimeStarted) {
                    server = serverInstance
                    port = boundPort
                    client = cl
                    multicastLock = lockObj
                    discovery = if (discoveryOk) discoveryInstance else null
                    state = state.copy(
                        localAlias = alias,
                        discovering = discoveryOk,
                        statusText = when {
                            !discoveryOk -> "无法在局域网发现设备"
                            state.running && state.role == LanRole.RECEIVE -> state.statusText
                            else -> if (deviceMap.isEmpty()) "正在搜索附近设备…" else state.statusText
                        },
                        statusTone = if (discoveryOk) state.statusTone else StatusTone.DANGER,
                    )
                    emit(state)
                    accepted = true
                }
            }
            if (!accepted) {
                runCatching { discoveryInstance.stop() }
                runCatching { serverInstance.stop() }
                runCatching { lockObj?.let { if (it.isHeld) it.release() } }
                return
            }
            if (discoveryOk) {
                announceBurst(gen)
                val future = scheduler.scheduleWithFixedDelay(
                    { runCatching { announce(gen) } },
                    8000L,
                    8000L,
                    TimeUnit.MILLISECONDS,
                )
                synchronized(lock) {
                    if (gen == runtimeGen) announceFuture = future else future.cancel(false)
                }
            } else {
                Logs.w(TAG, "multicast discovery unavailable; server port=$boundPort")
            }
            Logs.i(
                TAG,
                "runtime ready gen=$gen port=$boundPort discovery=$discoveryOk " +
                    "fingerprint=${id.fingerprint.take(8)} alias=$alias",
            )
        } catch (e: Exception) {
            Logs.e(TAG, "start runtime failed", e)
            runCatching { disc?.stop() }
            runCatching { srv?.stop() }
            runCatching { lockObj?.let { if (it.isHeld) it.release() } }
            synchronized(lock) {
                if (gen == runtimeGen && runtimeStarted) {
                    runtimeStarted = false
                    state = state.copy(
                        running = false,
                        discovering = false,
                        statusText = "局域网启动失败",
                        statusTone = StatusTone.DANGER,
                    )
                    emit(state)
                }
            }
        }
    }

    private fun stopRuntime() {
        var srv: LocalSendServer? = null
        var disc: LocalSendDiscovery? = null
        var lockObj: WifiManager.MulticastLock? = null
        var conn: HttpURLConnection? = null
        synchronized(lock) {
            if (!runtimeStarted) return
            runtimeStarted = false
            runtimeGen++
            announceFuture?.cancel(false)
            announceFuture = null
            srv = server
            server = null
            disc = discovery
            discovery = null
            lockObj = multicastLock
            multicastLock = null
            sendCancelled = true
            sendGen++
            conn = activeConn
            activeConn = null
            identity = null
            client = null
            resetReceiveTrackingLocked()
            deviceMap.clear()
            lastRegisterAt.clear()
            state = state.copy(
                running = false,
                discovering = false,
                devices = emptyList(),
                selectedId = null,
                transferName = "",
                transferBytes = 0L,
                transferTotal = 0L,
                progress = 0f,
                progressText = "",
                elapsedMs = 0L,
                speedKbPerSec = 0f,
                peerName = "",
                pinRequired = false,
                pinError = false,
                filesDone = 0,
                filesTotal = 0,
                statusText = "",
                statusTone = StatusTone.NEUTRAL,
                speedCandles = emptyList(),
            )
            emit(state)
        }
        runCatching { conn?.disconnect() }
        runCatching { disc?.stop() }
        runCatching { srv?.cancelActiveSession() }
        runCatching { srv?.stop() }
        runCatching { lockObj?.let { if (it.isHeld) it.release() } }
    }

    // ------------------------------------------------------------------ discovery

    private fun announce(gen: Int) {
        val d: LocalSendDiscovery
        val info: LocalSendDeviceInfo
        synchronized(lock) {
            if (gen != runtimeGen || !runtimeStarted) return
            if (identity == null) return
            d = discovery ?: return
            info = localInfoLocked()
        }
        d.announce(info)
    }

    private fun announceBurst(gen: Int) {
        announce(gen)
        scheduler.schedule({ runCatching { announce(gen) } }, 400L, TimeUnit.MILLISECONDS)
        scheduler.schedule({ runCatching { announce(gen) } }, 1400L, TimeUnit.MILLISECONDS)
    }

    private val discoveryListener = object : LocalSendDiscovery.Listener {
        override fun onAnnouncement(ip: String, info: LocalSendDeviceInfo) {
            var gen = 0
            var ourInfo: LocalSendDeviceInfo? = null
            synchronized(lock) {
                if (!runtimeStarted) return
                val id = identity ?: return
                if (info.fingerprint.isNotEmpty() && info.fingerprint == id.fingerprint) return
                gen = runtimeGen
                addDeviceLocked(ip, info)
                ourInfo = localInfoLocked()
            }
            val our = ourInfo ?: return
            val key = "$ip:${info.port}"
            val now = SystemClock.elapsedRealtime()
            val skip = synchronized(lock) {
                val last = lastRegisterAt[key] ?: 0L
                if (now - last < REGISTER_THROTTLE_MS) {
                    true
                } else {
                    lastRegisterAt[key] = now
                    false
                }
            }
            if (skip) return
            val generation = gen
            executor.execute {
                val cl = synchronized(lock) {
                    if (generation == runtimeGen && runtimeStarted) client else null
                } ?: return@execute
                val target = LocalSendTarget(
                    ip = ip,
                    port = info.port.takeIf { it in 1..65535 } ?: LS_DEFAULT_PORT,
                    protocol = info.protocol,
                    fingerprint = info.fingerprint,
                )
                try {
                    val response = cl.register(target, our)
                    if (response != null) {
                        synchronized(lock) {
                            if (generation != runtimeGen || !runtimeStarted) return@synchronized
                            val id = info.fingerprint.ifBlank {
                                "$ip:${info.port.takeIf { it > 0 } ?: LS_DEFAULT_PORT}"
                            }
                            val existing = deviceMap[id] ?: return@synchronized
                            val updated = existing.copy(
                                alias = response.alias.trim().ifBlank { existing.alias },
                                model = response.deviceModel?.trim()?.takeIf { it.isNotEmpty() } ?: existing.model,
                            )
                            if (updated != existing) {
                                deviceMap[id] = updated
                                state = state.copy(devices = deviceMap.values.toList())
                                emit(state)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Logs.d(TAG, "register to $ip failed: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }
    }

    private fun addDeviceLocked(ip: String, info: LocalSendDeviceInfo) {
        val resolvedPort = info.port.takeIf { it in 1..65535 } ?: LS_DEFAULT_PORT
        val id = info.fingerprint.ifBlank { "$ip:$resolvedPort" }
        val protocol = info.protocol.lowercase(Locale.US).takeIf { it == "http" || it == "https" } ?: "http"
        val existing = deviceMap[id]
        val device = LanDevice(
            id = id,
            alias = info.alias.trim().ifBlank { existing?.alias ?: ip },
            model = info.deviceModel?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.model ?: "",
            deviceType = info.deviceType?.takeIf { it.isNotBlank() } ?: existing?.deviceType ?: "mobile",
            ip = ip,
            port = resolvedPort,
            protocol = protocol,
            fingerprint = info.fingerprint,
        )
        if (device == existing) return
        deviceMap[id] = device
        val devices = deviceMap.values.toList()
        val selected = state.selectedId?.takeIf { idValue -> devices.any { it.id == idValue } }
        val firstDevice = state.devices.isEmpty()
        val clearSearching = firstDevice && !state.running && state.role == LanRole.SEND &&
            state.statusText == "正在搜索附近设备…"
        state = state.copy(
            devices = devices,
            selectedId = selected,
            statusText = if (clearSearching) "" else state.statusText,
        )
        emit(state)
    }

    private fun localInfoLocked(): LocalSendDeviceInfo {
        return LocalSendDeviceInfo(
            alias = alias.ifBlank { "Android" },
            version = LS_PROTOCOL_VERSION,
            deviceModel = runCatching { Build.MODEL?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() },
            deviceType = "mobile",
            fingerprint = identity?.fingerprint ?: "",
            port = port,
            protocol = "http",
            download = false,
            announce = null,
        )
    }

    // ------------------------------------------------------------------ server callbacks

    private val serverListener = object : LocalSendServerListener {
        override fun localInfo(): LocalSendDeviceInfo = synchronized(lock) { localInfoLocked() }

        override fun isReceiving(): Boolean = synchronized(lock) {
            runtimeStarted && state.role == LanRole.RECEIVE && state.running
        }

        override fun onDeviceRegistered(ip: String, info: LocalSendDeviceInfo) {
            synchronized(lock) {
                if (!runtimeStarted) return
                val id = identity ?: return
                if (info.fingerprint.isNotEmpty() && info.fingerprint == id.fingerprint) return
                addDeviceLocked(ip, info)
            }
        }

        override fun onMessageReceived(
            ip: String,
            info: LocalSendDeviceInfo,
            text: String,
            files: List<FileMeta>,
        ): Boolean {
            synchronized(lock) {
                if (!(runtimeStarted && state.role == LanRole.RECEIVE && state.running)) return false
                val id = identity
                if (id != null && info.fingerprint.isNotEmpty() && info.fingerprint == id.fingerprint) {
                    return false
                }
                addDeviceLocked(ip, info)
                resetReceiveTrackingLocked()
                val bytes = text.toByteArray(Charsets.UTF_8).size.toLong()
                state = state.copy(
                    statusText = "已收到文字",
                    statusTone = StatusTone.ACCENT,
                    transferName = "文字",
                    transferTotal = bytes,
                    transferBytes = bytes,
                    progress = 1f,
                    progressText = formatBytes(bytes),
                    elapsedMs = 0L,
                    speedKbPerSec = 0f,
                    peerName = info.alias,
                    filesDone = 1,
                    filesTotal = 1,
                    pinRequired = false,
                    pinError = false,
                    speedCandles = emptyList(),
                )
                emit(state)
            }
            store.receiveLanText(text)
            return true
        }

        override fun onSessionStarted(
            sessionId: String,
            ip: String,
            info: LocalSendDeviceInfo,
            files: List<FileMeta>,
        ) {
            val now = SystemClock.elapsedRealtime()
            synchronized(lock) {
                if (!runtimeStarted) return
                addDeviceLocked(ip, info)
                receiveSessionId = sessionId
                receiveFiles = files.associateBy { it.id }
                receiveBytes.clear()
                receiveFailed.clear()
                receiveDone = 0
                receiveStartedAt = now
                lastReceiveEmit = 0L
                resetSpeedLocked()
                val total = files.sumOf { it.size.coerceAtLeast(0L) }
                val label = if (files.size == 1) {
                    files.first().fileName.ifBlank { "文件" }
                } else {
                    "${files.size} 个文件"
                }
                state = state.copy(
                    statusText = if (files.size == 1) "正在接收「$label」" else "正在接收 ${files.size} 个文件",
                    statusTone = StatusTone.ACCENT,
                    peerName = info.alias,
                    transferName = label,
                    transferTotal = total,
                    transferBytes = 0L,
                    progress = 0f,
                    progressText = "",
                    elapsedMs = 0L,
                    speedKbPerSec = 0f,
                    filesDone = 0,
                    filesTotal = files.size,
                    pinRequired = false,
                    pinError = false,
                    speedCandles = emptyList(),
                )
                emit(state)
            }
        }

        override fun onFileProgress(sessionId: String, fileId: String, bytes: Long) {
            val now = SystemClock.elapsedRealtime()
            synchronized(lock) {
                if (receiveSessionId != sessionId) return
                val previous = receiveBytes[fileId] ?: 0L
                if (bytes <= previous) return
                receiveBytes[fileId] = bytes
                val total = state.transferTotal
                if (bytes < (receiveFiles[fileId]?.size ?: Long.MAX_VALUE) && now - lastReceiveEmit < 100L) {
                    return
                }
                lastReceiveEmit = now
                val got = receiveBytes.values.sum()
                val elapsed = (now - receiveStartedAt).coerceAtLeast(1L)
                val speed = got / 1024f / (elapsed / 1000f)
                state = state.copy(
                    transferBytes = got,
                    progress = if (total > 0) (got.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f,
                    elapsedMs = elapsed,
                    speedKbPerSec = speed,
                    progressText = "${formatBytes(got)} / ${formatBytes(total)} · ${formatLanSpeed(speed)}",
                    speedCandles = sampleSpeedLocked(now, got),
                )
                emit(state)
            }
        }

        override fun onFileReceived(sessionId: String, file: FileMeta, tempFile: File): Boolean {
            val active = synchronized(lock) {
                receiveSessionId == sessionId && state.role == LanRole.RECEIVE
            }
            if (!active) return false
            val entry = store.receiveLanFile(tempFile, file.fileName) ?: return false
            Logs.i(TAG, "received file '${entry.fileName}' ${entry.fileSize}B from session $sessionId")
            synchronized(lock) {
                if (receiveSessionId == sessionId) {
                    receiveDone++
                    state = state.copy(filesDone = receiveDone)
                    emit(state)
                }
            }
            return true
        }

        override fun onFileFailed(sessionId: String, fileId: String, reason: String) {
            Logs.w(TAG, "file $fileId in session $sessionId failed: $reason")
            synchronized(lock) {
                if (receiveSessionId != sessionId) return
                if (reason == "Checksum mismatch" || reason == "Save failed") {
                    receiveFailed.add(fileId)
                    state = state.copy(statusText = "接收失败：$reason", statusTone = StatusTone.DANGER)
                    emit(state)
                }
            }
        }

        override fun onSessionFinished(sessionId: String) {
            val now = SystemClock.elapsedRealtime()
            synchronized(lock) {
                if (receiveSessionId != sessionId) return
                val filesTotal = receiveFiles.size
                val failed = receiveFailed.size
                val done = receiveDone
                val elapsed = (now - receiveStartedAt).coerceAtLeast(1L)
                val total = state.transferTotal
                val got = receiveBytes.values.sum()
                val speed = if (total > 0) total / 1024f / (elapsed / 1000f) else 0f
                val ok = failed == 0 && done >= filesTotal
                val label = state.transferName
                val status = when {
                    ok && filesTotal == 1 -> "已收到「$label」"
                    ok -> "已收到 $filesTotal 个文件"
                    done > 0 -> "部分文件接收失败"
                    else -> "接收失败"
                }
                state = state.copy(
                    statusText = status,
                    statusTone = if (ok) StatusTone.ACCENT else StatusTone.DANGER,
                    transferBytes = if (ok) total else got,
                    progress = when {
                        ok -> 1f
                        total > 0 -> (got.toFloat() / total).coerceIn(0f, 1f)
                        else -> 0f
                    },
                    elapsedMs = elapsed,
                    speedKbPerSec = speed,
                    progressText = "${formatElapsed(elapsed)} · ${formatLanSpeed(speed)}",
                    filesDone = done,
                    filesTotal = filesTotal,
                    speedCandles = sampleSpeedLocked(now, got, force = true),
                )
                receiveSessionId = null
                receiveFiles = emptyMap()
                receiveBytes.clear()
                receiveFailed.clear()
                receiveDone = 0
                emit(state)
            }
        }

        override fun onSessionCancelled(sessionId: String) {
            synchronized(lock) {
                if (receiveSessionId != sessionId) return
                resetReceiveTrackingLocked()
                state = state.copy(
                    statusText = "对方已取消",
                    statusTone = StatusTone.NEUTRAL,
                    transferName = "",
                    transferBytes = 0L,
                    transferTotal = 0L,
                    progress = 0f,
                    progressText = "",
                    elapsedMs = 0L,
                    speedKbPerSec = 0f,
                    filesDone = 0,
                    filesTotal = 0,
                    speedCandles = emptyList(),
                )
                emit(state)
            }
        }
    }

    // ------------------------------------------------------------------ user actions

    fun setRole(role: LanRole) {
        synchronized(lock) {
            if (state.running || state.role == role) return
            resetSpeedLocked()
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
                pinRequired = false,
                pinError = false,
                filesDone = 0,
                filesTotal = 0,
                speedCandles = emptyList(),
            )
            emit(state)
        }
    }

    fun selectDevice(id: String) {
        synchronized(lock) {
            if (state.running || state.selectedId == id) return
            if (state.devices.none { it.id == id }) return
            state = state.copy(selectedId = id, pinRequired = false, pinError = false, statusText = "", statusTone = StatusTone.NEUTRAL)
            emit(state)
        }
    }

    fun refresh() {
        var start = false
        var disc: LocalSendDiscovery? = null
        var gen = 0
        synchronized(lock) {
            if (!runtimeStarted && tabActive && foreground) {
                start = true
            } else if (runtimeStarted && identity != null && discovery != null) {
                disc = discovery
                gen = runtimeGen
            }
        }
        if (start) reconcile() else if (disc != null) announceBurst(gen)
    }

    fun permissionDenied() {
        synchronized(lock) {
            if (state.running) return
            state = state.copy(statusText = "需要本地网络权限", statusTone = StatusTone.DANGER, discovering = false)
            emit(state)
        }
    }

    fun toggle() {
        val role = synchronized(lock) { state.role }
        if (role == LanRole.RECEIVE) toggleReceive() else toggleSend()
    }

    fun submitPin(pin: String) {
        val cleaned = pin.trim()
        if (cleaned.isEmpty()) return
        val allowed = synchronized(lock) {
            if (state.running || !state.pinRequired) {
                false
            } else {
                state = state.copy(pinRequired = false, pinError = false)
                emit(state)
                true
            }
        }
        if (allowed) startSendTransfer(cleaned)
    }

    fun dismissPin() {
        synchronized(lock) {
            if (state.running || !state.pinRequired) return
            state = state.copy(pinRequired = false, pinError = false, statusText = "", statusTone = StatusTone.NEUTRAL)
            emit(state)
        }
    }

    private fun toggleReceive() {
        var srv: LocalSendServer? = null
        synchronized(lock) {
            if (state.running) {
                srv = server
                resetReceiveTrackingLocked()
                state = state.copy(
                    running = false,
                    statusText = "已停止接收",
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
                    pinRequired = false,
                    pinError = false,
                )
            } else {
                resetReceiveTrackingLocked()
                state = state.copy(
                    running = true,
                    statusText = "等待对方发送…",
                    statusTone = StatusTone.ACCENT,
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
                    pinRequired = false,
                    pinError = false,
                    speedCandles = emptyList(),
                )
            }
            emit(state)
        }
        runCatching { srv?.cancelActiveSession() }
    }

    private fun toggleSend() {
        var conn: HttpURLConnection? = null
        val cancelling = synchronized(lock) {
            if (state.running) {
                sendCancelled = true
                sendGen++
                conn = activeConn
                activeConn = null
                resetSpeedLocked()
                state = state.copy(
                    running = false,
                    statusText = "已停止",
                    statusTone = StatusTone.NEUTRAL,
                    transferName = "",
                    transferBytes = 0L,
                    transferTotal = 0L,
                    progress = 0f,
                    progressText = "",
                    elapsedMs = 0L,
                    speedKbPerSec = 0f,
                    filesDone = 0,
                    filesTotal = 0,
                    pinRequired = false,
                    pinError = false,
                    speedCandles = emptyList(),
                )
                emit(state)
                true
            } else {
                false
            }
        }
        if (cancelling) {
            runCatching { conn?.disconnect() }
            return
        }
        startSendTransfer(null)
    }

    private fun startSendTransfer(pin: String?) {
        var targetOrNull: LanDevice? = null
        synchronized(lock) {
            if (state.running || state.role != LanRole.SEND) return
            if (!runtimeStarted || identity == null || client == null) {
                state = state.copy(statusText = "正在准备…", statusTone = StatusTone.ACCENT)
                emit(state)
                return
            }
            val selected = state.selectedId?.let { deviceMap[it] }
            if (selected == null) {
                state = state.copy(statusText = "先选择设备", statusTone = StatusTone.DANGER)
                emit(state)
                return
            }
            targetOrNull = selected
        }
        val target = targetOrNull ?: return
        val payload = try {
            preparePayload()
        } catch (e: SendPrepException) {
            synchronized(lock) {
                state = state.copy(statusText = e.message ?: "准备失败", statusTone = StatusTone.DANGER)
                emit(state)
            }
            return
        }
        var gen = 0
        synchronized(lock) {
            if (state.running) return
            sendCancelled = false
            gen = ++sendGen
            sendStartedAt = SystemClock.elapsedRealtime()
            lastSendEmit = 0L
            resetSpeedLocked()
            state = state.copy(
                running = true,
                statusText = "正在连接 ${target.alias}…",
                statusTone = StatusTone.ACCENT,
                peerName = target.alias,
                transferName = if (payload.isText) "文字" else payload.name,
                transferBytes = 0L,
                transferTotal = payload.size,
                progress = 0f,
                progressText = "",
                elapsedMs = 0L,
                speedKbPerSec = 0f,
                filesDone = 0,
                filesTotal = 1,
                pinRequired = false,
                pinError = false,
                speedCandles = emptyList(),
            )
            emit(state)
        }
        startSendThread(gen, target, payload, pin)
    }

    private fun preparePayload(): SendPayload {
        if (store.getOutboxMode() == OutboxMode.FILE) {
            val file = store.getOutgoingFile() ?: throw SendPrepException("先选择文件")
            if (file.totalSize <= 0L) throw SendPrepException("文件为空")
            val mime = runCatching { context.contentResolver.getType(Uri.parse(file.uri)) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: "application/octet-stream"
            return SendPayload(
                isText = false,
                name = file.name,
                size = file.totalSize,
                mime = mime,
                preview = null,
                textBytes = null,
                uri = file.uri,
            )
        }
        val text = store.getOutbox()
        if (text.isEmpty()) throw SendPrepException("先输入文字")
        val bytes = text.toByteArray(Charsets.UTF_8)
        return SendPayload(
            isText = true,
            name = "文字.txt",
            size = bytes.size.toLong(),
            mime = "text/plain",
            preview = text.takeIf { bytes.size <= LS_MAX_MESSAGE_BYTES },
            textBytes = bytes,
            uri = null,
        )
    }

    private fun openPayload(payload: SendPayload): InputStream? {
        return if (payload.isText) {
            ByteArrayInputStream(payload.textBytes ?: ByteArray(0))
        } else {
            context.contentResolver.openInputStream(Uri.parse(payload.uri))
        }
    }

    private fun startSendThread(gen: Int, target: LanDevice, payload: SendPayload, pin: String?) {
        Thread({
            val cl = synchronized(lock) {
                if (gen != sendGen) return@Thread
                client
            } ?: return@Thread
            val targetInfo = LocalSendTarget(target.ip, target.port, target.protocol, target.fingerprint)
            val fileId = UUID.randomUUID().toString()
            val meta = FileMeta(
                id = fileId,
                fileName = payload.name,
                size = payload.size,
                fileType = payload.mime,
                preview = payload.preview,
            )
            val request = PrepareUploadRequest(
                info = synchronized(lock) { localInfoLocked() },
                files = mapOf(fileId to meta),
            )
            val onConnection: (HttpURLConnection) -> Unit = { connection ->
                synchronized(lock) {
                    if (gen == sendGen) {
                        activeConn = connection
                        state = state.copy(statusText = "等待对方接收…", statusTone = StatusTone.ACCENT)
                        emit(state)
                    } else {
                        runCatching { connection.disconnect() }
                    }
                }
            }
            var activeSessionId: String? = null
            try {
                val prepared = cl.prepareUpload(targetInfo, request, pin, onConnection)
                if (isSendCancelled(gen)) {
                    (prepared as? PrepareResult.Accepted)?.let { cancelPeerSession(cl, targetInfo, it.sessionId) }
                    return@Thread
                }
                when (prepared) {
                    is PrepareResult.Accepted -> {
                        val token = prepared.files[fileId]
                        if (token == null) {
                            cancelPeerSession(cl, targetInfo, prepared.sessionId)
                            finishSendError(gen, "对方未接收")
                            return@Thread
                        }
                        val sessionId = prepared.sessionId
                        activeSessionId = sessionId
                        val label = if (payload.isText) "文字" else payload.name
                        synchronized(lock) {
                            if (gen != sendGen) return@Thread
                            sendStartedAt = SystemClock.elapsedRealtime()
                            lastSendEmit = 0L
                            state = state.copy(
                                statusText = "正在发送「$label」",
                                statusTone = StatusTone.ACCENT,
                                progress = 0f,
                                progressText = "",
                            )
                            emit(state)
                        }
                        val result = cl.upload(
                            target = targetInfo,
                            sessionId = sessionId,
                            fileId = fileId,
                            token = token,
                            size = payload.size,
                            openStream = { openPayload(payload) },
                            onProgress = { sent -> onSendProgress(gen, sent, payload.size) },
                            isCancelled = { isSendCancelled(gen) },
                            onConnection = { connection ->
                                synchronized(lock) { if (gen == sendGen) activeConn = connection }
                            },
                        )
                        if (isSendCancelled(gen)) {
                            cancelPeerSession(cl, targetInfo, sessionId)
                            return@Thread
                        }
                        when (result) {
                            UploadResult.Done -> finishSendSuccess(gen, payload, inline = false)
                            UploadResult.Cancelled -> cancelPeerSession(cl, targetInfo, sessionId)
                            is UploadResult.Failed -> {
                                val message = if (result.code == 422) "对方校验失败" else uploadErrorMessage(result.code)
                                finishSendError(gen, message)
                                cancelPeerSession(cl, targetInfo, sessionId)
                            }
                        }
                    }
                    PrepareResult.NoContent -> finishSendSuccess(gen, payload, inline = true)
                    is PrepareResult.PinRequired -> updateSendPin(gen, invalid = prepared.invalid)
                    is PrepareResult.Failed -> finishSendError(gen, prepareErrorMessage(prepared.code))
                }
            } catch (e: Exception) {
                if (isSendCancelled(gen)) return@Thread
                Logs.w(TAG, "send failed: ${e.javaClass.simpleName}: ${e.message}")
                activeSessionId?.let { sid ->
                    val cl = synchronized(lock) { client }
                    if (cl != null) cancelPeerSession(cl, targetInfo, sid)
                }
                finishSendError(gen, "连接失败")
            }
        }, "tietie-lansend-send").apply { isDaemon = true }.start()
    }

    /** Tells the peer the session is over so it does not stay blocked (409) for the next send. */
    private fun cancelPeerSession(client: LocalSendClient, target: LocalSendTarget, sessionId: String) {
        executor.execute { runCatching { client.cancel(target, sessionId) } }
    }

    private fun isSendCancelled(gen: Int): Boolean {
        if (sendCancelled) return true
        synchronized(lock) { return gen != sendGen || !runtimeStarted }
    }

    private fun onSendProgress(gen: Int, sent: Long, total: Long) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (gen != sendGen || !state.running) return
            if (sent < total && now - lastSendEmit < 100L) return
            lastSendEmit = now
            val elapsed = (now - sendStartedAt).coerceAtLeast(1L)
            val speed = sent / 1024f / (elapsed / 1000f)
            state = state.copy(
                transferBytes = sent,
                progress = if (total > 0) (sent.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 1f,
                elapsedMs = elapsed,
                speedKbPerSec = speed,
                progressText = "${formatBytes(sent)} / ${formatBytes(total)} · ${formatLanSpeed(speed)}",
                speedCandles = sampleSpeedLocked(now, sent, force = sent >= total),
            )
            emit(state)
        }
    }

    private fun finishSendSuccess(gen: Int, payload: SendPayload, inline: Boolean) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (gen != sendGen || sendCancelled) return
            activeConn = null
            val elapsed = (now - sendStartedAt).coerceAtLeast(1L)
            val speed = if (inline) 0f else payload.size / 1024f / (elapsed / 1000f)
            val label = if (payload.isText) "文字" else payload.name
            val candles = if (inline) {
                resetSpeedLocked()
                emptyList()
            } else {
                sampleSpeedLocked(now, payload.size, force = true)
            }
            state = state.copy(
                running = false,
                statusText = if (payload.isText) "已发送文字" else "已发送「${payload.name}」",
                statusTone = StatusTone.ACCENT,
                transferName = label,
                transferBytes = payload.size,
                transferTotal = payload.size,
                progress = 1f,
                elapsedMs = elapsed,
                speedKbPerSec = speed,
                progressText = if (inline) {
                    formatElapsed(elapsed)
                } else {
                    "${formatElapsed(elapsed)} · ${formatLanSpeed(speed)}"
                },
                filesDone = 1,
                filesTotal = 1,
                pinRequired = false,
                pinError = false,
                speedCandles = candles,
            )
            emit(state)
        }
    }

    private fun finishSendError(gen: Int, message: String) {
        synchronized(lock) {
            if (gen != sendGen || sendCancelled) return
            activeConn = null
            resetSpeedLocked()
            state = state.copy(
                running = false,
                statusText = message,
                statusTone = StatusTone.DANGER,
                progress = 0f,
                progressText = "",
                elapsedMs = 0L,
                speedKbPerSec = 0f,
                transferBytes = 0L,
                pinRequired = false,
                pinError = false,
                speedCandles = emptyList(),
            )
            emit(state)
        }
    }

    private fun updateSendPin(gen: Int, invalid: Boolean) {
        synchronized(lock) {
            if (gen != sendGen) return
            activeConn = null
            resetSpeedLocked()
            state = state.copy(
                running = false,
                statusText = if (invalid) "PIN 错误" else "需要 PIN",
                statusTone = if (invalid) StatusTone.DANGER else StatusTone.ACCENT,
                progress = 0f,
                progressText = "",
                elapsedMs = 0L,
                speedKbPerSec = 0f,
                transferBytes = 0L,
                pinRequired = true,
                pinError = invalid,
                speedCandles = emptyList(),
            )
            emit(state)
        }
    }

    private fun prepareErrorMessage(code: Int): String = when (code) {
        400 -> "请求无效"
        403 -> "对方拒绝了"
        404 -> "对方不支持此协议"
        409 -> "对方正忙"
        429 -> "请求过于频繁"
        else -> "发送失败（$code）"
    }

    private fun uploadErrorMessage(code: Int): String = when (code) {
        400 -> "请求无效"
        403 -> "传输被拒绝"
        409 -> "对方正忙"
        else -> "发送中断（$code）"
    }

    private fun resetReceiveTrackingLocked() {
        receiveSessionId = null
        receiveFiles = emptyMap()
        receiveBytes.clear()
        receiveFailed.clear()
        receiveDone = 0
        receiveStartedAt = 0L
        lastReceiveEmit = 0L
        resetSpeedLocked()
    }
}

private fun formatElapsed(ms: Long): String {
    if (ms <= 0L) return "0.0 s"
    val seconds = ms / 1000.0
    return if (seconds < 60.0) {
        String.format(Locale.US, "%.1f s", seconds)
    } else {
        val total = ms / 1000
        String.format(Locale.US, "%d:%02d", total / 60, total % 60)
    }
}

internal fun formatLanSpeed(kbPerSec: Float): String {
    if (kbPerSec <= 0f || !kbPerSec.isFinite()) return "0 B/s"
    return formatBytes((kbPerSec * 1024f).toLong()) + "/s"
}
