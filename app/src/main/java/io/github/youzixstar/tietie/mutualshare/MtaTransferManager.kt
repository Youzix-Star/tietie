package io.github.youzixstar.tietie.mutualshare

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.core.content.edit
import androidx.core.net.toUri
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
import io.github.youzixstar.tietie.lansend.LocalSendIdentity
import io.github.youzixstar.tietie.lansend.formatLanSpeed
import io.github.youzixstar.tietie.quietly
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32

private class MtaPrepException(message: String) : Exception(message)

private class MtaPayload(
    val isText: Boolean,
    val name: String,
    val size: Long,
    val mime: String,
    val text: String?,
    val uri: String?,
)

/**
 * Mutual Transfer Alliance (MTA / CatShare v1) manager.
 *
 * Receive role: advertises over BLE (main capability + name frames) and hosts
 * the GATT service; when a peer phone writes P2pInfo we join its Wi-Fi Direct
 * hotspot and download the chunked ZIP over HTTPS.
 *
 * Send role: scans BLE for nearby MTA devices, connects GATT to read
 * DeviceInfo, creates a Wi-Fi Direct group, starts the HTTPS+WSS server and
 * writes P2pInfo back over GATT.
 *
 * The UI state is a [LanUiState] so the sixth tab can reuse the LAN screens.
 */
class MtaTransferManager(
    private val context: Context,
    private val store: Store,
    private val emit: (LanUiState) -> Unit,
) {
    private companion object {
        const val TAG = "MTA"
        const val RATE_SAMPLE_MS = 200L
        const val PREFS = "tietie_mta"
        const val KEY_DEVICE_ID = "device_id"
        const val SEND_TIMEOUT_MS = 150_000L
    }

    private val lock = Any()
    private var state = LanUiState()
    private val deviceId: String
    private val alias: String
    private var identity: LocalSendIdentity? = null
    private val identityDir = File(context.filesDir, "mta")

    private var tabActive = false
    private var foreground = true
    private var runtimeStarted = false
    private var runtimeGen = 0
    private var scanner: MtaBleScanner? = null
    private var receiver: MtaBleReceiver? = null

    // Sending
    private var sendGen = 0
    @Volatile
    private var sendCancelled = false
    private var sendStartedAt = 0L
    private var lastSendEmit = 0L
    private var activeServer: MtaSendServer? = null
    private var activeGatt: MtaGattClient? = null
    private var activeHost: MtaP2pHost? = null

    // Receiving
    private var receiveGen = 0
    private var receiveBusy = false
    private var receiveStartedAt = 0L
    private var lastReceiveEmit = 0L
    private var receiveSavedCount = 0
    private var activeJoiner: MtaP2pJoiner? = null
    private var activeClient: MtaReceiveClient? = null

    // Speed candlestick sampling (shared: only one direction runs at a time)
    private val speedRecorder = SpeedCandleRecorder()
    private var rateSampleAt = 0L
    private var rateSampleBytes = 0L

    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "tietie-mta").apply { isDaemon = true }
    }

    private val deviceMap = LinkedHashMap<String, MtaDevice>()
    private val tmpDir = File(context.filesDir, "mta_tmp")

    init {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var stored = prefs.getString(KEY_DEVICE_ID, null)
        if (stored == null || !Mta.isAllHex(stored, 16)) {
            val bytes = ByteArray(8)
            SecureRandom().nextBytes(bytes)
            stored = MtaCrypto.hexLower(bytes)
            prefs.edit { putString(KEY_DEVICE_ID, stored) }
        }
        deviceId = stored.lowercase(Locale.US)
        val model = runCatching { Build.MODEL?.trim() }.getOrNull().orEmpty()
        alias = model.ifEmpty { "Android" }
        synchronized(lock) { state = state.copy(localAlias = alias) }
    }

    // ------------------------------------------------------------------ speed sampling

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

    // ------------------------------------------------------------------ lifecycle

    fun setTabActive(active: Boolean) {
        val changed = synchronized(lock) {
            if (tabActive == active) {
                false
            } else {
                tabActive = active
                true
            }
        }
        if (changed) reconcile()
    }

    fun onPause() {
        val needStop = synchronized(lock) {
            foreground = false
            runtimeStarted || receiver != null || state.running || activeServer != null || activeClient != null
        }
        if (needStop) shutdownAll()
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
        shutdownAll()
    }

    private fun reconcile() {
        var startScan = false
        var stopScan: MtaBleScanner? = null
        var startAdv: MtaBleReceiver? = null
        var stopAdv: MtaBleReceiver? = null
        var abortJoiner: MtaP2pJoiner? = null
        var abortClient: MtaReceiveClient? = null
        synchronized(lock) {
            val wantScan = tabActive && foreground && state.role == LanRole.SEND
            if (wantScan && !runtimeStarted) {
                runtimeStarted = true
                runtimeGen++
                deviceMap.clear()
                resetSpeedLocked()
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
                    statusText = "正在搜索附近开启互传的设备…",
                    statusTone = StatusTone.NEUTRAL,
                    speedCandles = emptyList(),
                )
                emit(state)
                startScan = true
            } else if (!wantScan && runtimeStarted) {
                runtimeStarted = false
                runtimeGen++
                stopScan = scanner
                scanner = null
                deviceMap.clear()
                if (state.role == LanRole.SEND) {
                    state = state.copy(
                        discovering = false,
                        devices = emptyList(),
                        selectedId = null,
                    )
                    emit(state)
                }
            }

            val wantAdv = tabActive && foreground && state.role == LanRole.RECEIVE && state.running
            if (wantAdv && receiver == null) {
                val r = createReceiver()
                receiver = r
                startAdv = r
            } else if (!wantAdv) {
                if (receiver != null) {
                    stopAdv = receiver
                    receiver = null
                }
                if (activeJoiner != null || activeClient != null || receiveBusy) {
                    receiveGen++
                    receiveBusy = false
                    abortJoiner = activeJoiner
                    activeJoiner = null
                    abortClient = activeClient
                    activeClient = null
                }
            }
        }
        quietly { stopScan?.stop() }
        quietly { stopAdv?.stop() }
        quietly { abortJoiner?.cancel() }
        quietly { abortClient?.abort() }
        if (startScan) startScanner()
        if (startAdv != null) startReceiver(startAdv)
    }

    private fun shutdownAll() {
        var srv: MtaSendServer? = null
        var gatt: MtaGattClient? = null
        var host: MtaP2pHost? = null
        var joiner: MtaP2pJoiner? = null
        var client: MtaReceiveClient? = null
        var recv: MtaBleReceiver? = null
        var sc: MtaBleScanner? = null
        synchronized(lock) {
            runtimeStarted = false
            runtimeGen++
            sendCancelled = true
            sendGen++
            receiveGen++
            receiveBusy = false
            srv = activeServer
            activeServer = null
            gatt = activeGatt
            activeGatt = null
            host = activeHost
            activeHost = null
            joiner = activeJoiner
            activeJoiner = null
            client = activeClient
            activeClient = null
            recv = receiver
            receiver = null
            sc = scanner
            scanner = null
            deviceMap.clear()
            resetSpeedLocked()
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
        quietly { srv?.cancelByUser() }
        quietly { srv?.close() }
        quietly { gatt?.close() }
        quietly { host?.stop() }
        quietly { joiner?.cancel() }
        quietly { client?.abort() }
        quietly { recv?.stop() }
        quietly { sc?.stop() }
    }

    // ------------------------------------------------------------------ scanner (send role)

    private fun startScanner() {
        val gen: Int
        val sc: MtaBleScanner
        synchronized(lock) {
            if (!runtimeStarted || state.role != LanRole.SEND) return
            runtimeGen++
            gen = runtimeGen
            sc = MtaBleScanner(
                context = context.applicationContext,
                onDevices = { list -> onScannerDevices(gen, list) },
                onError = { message -> onScannerError(gen, message) },
                log = { Logs.i(TAG, it) },
            )
            scanner = sc
        }
        quietly { sc.start() }
    }

    private fun onScannerDevices(gen: Int, list: List<MtaDevice>) {
        synchronized(lock) {
            if (gen != runtimeGen || !runtimeStarted) return
            deviceMap.clear()
            list.forEach { deviceMap[it.bleAddress] = it }
            val devices = list.sortedByDescending { it.rssi }.map { device ->
                LanDevice(
                    id = device.bleAddress,
                    alias = device.name.ifBlank { "互传设备" },
                    model = brandLabel(device.brand),
                    ip = "",
                    port = 0,
                    protocol = "mta",
                    fingerprint = device.deviceId,
                )
            }
            val selected = state.selectedId?.takeIf { id -> devices.any { it.id == id } }
            state = if (state.running) {
                state.copy(devices = devices, selectedId = selected, discovering = true)
            } else {
                val keepError = state.statusTone == StatusTone.DANGER && state.statusText.isNotEmpty()
                state.copy(
                    devices = devices,
                    selectedId = selected,
                    discovering = true,
                    statusText = if (keepError) {
                        state.statusText
                    } else if (devices.isEmpty()) {
                        "正在搜索附近开启互传的设备…"
                    } else {
                        "发现 ${devices.size} 台附近设备"
                    },
                    statusTone = if (keepError) StatusTone.DANGER else StatusTone.NEUTRAL,
                )
            }
            emit(state)
        }
    }

    private fun onScannerError(gen: Int, message: String) {
        synchronized(lock) {
            if (gen != runtimeGen || !runtimeStarted) return
            if (state.running) return
            state = state.copy(
                statusText = message,
                statusTone = StatusTone.DANGER,
                discovering = false,
                devices = emptyList(),
                selectedId = null,
            )
            emit(state)
        }
    }

    private fun brandLabel(brand: Int): String = when (brand) {
        0x00 -> "互传联盟"
        0x1e -> "小米 / Redmi"
        0x32 -> "魅族"
        else -> String.format(Locale.US, "互传设备 · 0x%02x", brand)
    }

    // ------------------------------------------------------------------ BLE receiver (receive role)

    private fun createReceiver(): MtaBleReceiver = MtaBleReceiver(
        context = context.applicationContext,
        deviceId = deviceId,
        deviceName = alias,
        onP2p = { info -> handleIncomingP2p(info) },
        onError = { message -> onReceiverError(message) },
        log = { Logs.i(TAG, it) },
    )

    private fun startReceiver(r: MtaBleReceiver) {
        quietly { r.start() }
    }

    private fun onReceiverError(message: String) {
        var recv: MtaBleReceiver? = null
        synchronized(lock) {
            if (!state.running) return
            recv = receiver
            receiver = null
            receiveGen++
            receiveBusy = false
            resetSpeedLocked()
            state = state.copy(
                running = false,
                discovering = false,
                statusText = message,
                statusTone = StatusTone.DANGER,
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
        quietly { recv?.stop() }
    }

    private fun handleIncomingP2p(info: MtaP2pInfo) {
        val gen: Int
        synchronized(lock) {
            if (state.role != LanRole.RECEIVE || !state.running) return
            if (receiver == null) return
            if (receiveBusy) {
                Logs.i(TAG, "receive busy, ignore incoming p2p id=${info.id}")
                return
            }
            receiveBusy = true
            receiveGen++
            gen = receiveGen
            receiveStartedAt = SystemClock.elapsedRealtime()
            lastReceiveEmit = 0L
            receiveSavedCount = 0
            resetSpeedLocked()
            state = state.copy(
                statusText = "正在连接发送方热点…",
                statusTone = StatusTone.ACCENT,
                peerName = "互传设备",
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
        executor.execute { runReceive(gen, info) }
    }

    private fun runReceive(gen: Int, info: MtaP2pInfo) {
        val joiner = MtaP2pJoiner(context.applicationContext) { Logs.i(TAG, it) }
        val client = MtaReceiveClient()
        synchronized(lock) {
            if (gen != receiveGen) return
            activeJoiner = joiner
            activeClient = client
        }
        var joined: MtaP2pJoinResult? = null
        try {
            val joinLatch = CountDownLatch(1)
            val joinRef = AtomicReference<MtaP2pJoinResult?>()
            val joinErr = AtomicReference<String?>()
            joiner.join(
                info = info,
                onReady = { result ->
                    if (joinRef.compareAndSet(null, result)) {
                        joinLatch.countDown()
                    } else {
                        quietly { result.release.invoke() }
                    }
                },
                onError = { message ->
                    joinErr.set(message)
                    joinLatch.countDown()
                },
            )
            if (!joinLatch.await(75, TimeUnit.SECONDS)) throw MtaTransferException("连接发送方热点超时")
            if (isReceiveCancelled(gen)) return
            val joinedResult = joinRef.get() ?: throw MtaTransferException(
                joinErr.get() ?: "无法连接发送方热点",
            )
            joined = joinedResult
            synchronized(lock) {
                if (gen != receiveGen) return
                state = state.copy(
                    statusText = "已连接，等待发送方发起传输…",
                    statusTone = StatusTone.ACCENT,
                    elapsedMs = (SystemClock.elapsedRealtime() - receiveStartedAt).coerceAtLeast(0L),
                )
                emit(state)
            }
            val result = client.receive(
                host = joinedResult.gateway,
                port = info.port,
                connectSocket = joinedResult.createSocket,
                acceptRequest = { request -> onReceiveRequest(gen, request) },
                textSink = { text -> onReceiveText(gen, text) },
                saveEntry = { baseName, input -> saveReceivedEntry(baseName, input) },
                onProgress = { got, total -> onReceiveProgress(gen, got, total) },
                cancelCheck = { isReceiveCancelled(gen) },
                log = { Logs.i(TAG, it) },
            )
            finishReceiveSuccess(gen, result)
        } catch (e: MtaCancelledException) {
            Logs.i(TAG, "receive cancelled: ${e.message}")
        } catch (e: Exception) {
            Logs.w(TAG, "receive failed: ${e.javaClass.simpleName}: ${e.message}")
            finishReceiveError(gen, receiveErrorMessage(e))
        } finally {
            quietly { joined?.release?.invoke() }
            synchronized(lock) {
                if (gen == receiveGen) {
                    activeJoiner = null
                    activeClient = null
                    receiveBusy = false
                }
            }
        }
    }

    private fun onReceiveRequest(gen: Int, request: MtaSendRequest): Boolean {
        synchronized(lock) {
            if (gen != receiveGen || !state.running) return false
            receiveSavedCount = 0
            receiveStartedAt = SystemClock.elapsedRealtime()
            lastReceiveEmit = 0L
            resetSpeedLocked()
            state = state.copy(
                statusText = "正在接收「${request.fileName}」",
                statusTone = StatusTone.ACCENT,
                peerName = request.senderName.ifBlank { "互传设备" },
                transferName = request.fileName,
                transferBytes = 0L,
                transferTotal = request.totalSize,
                progress = 0f,
                progressText = "",
                elapsedMs = 0L,
                speedKbPerSec = 0f,
                filesDone = 0,
                filesTotal = request.fileCount,
                speedCandles = emptyList(),
            )
            emit(state)
        }
        return true
    }

    private fun onReceiveText(gen: Int, text: String) {
        synchronized(lock) {
            if (gen != receiveGen) return
            state = state.copy(
                statusText = "正在接收文字…",
                statusTone = StatusTone.ACCENT,
                transferName = "文字",
                transferBytes = 0L,
                transferTotal = text.toByteArray(Charsets.UTF_8).size.toLong(),
                progress = 0f,
                progressText = "",
                elapsedMs = 0L,
                speedKbPerSec = 0f,
                filesDone = 0,
                filesTotal = 1,
                speedCandles = emptyList(),
            )
            emit(state)
        }
        store.receiveLanText(text)
        copyTextToClipboard(text)
    }

    private fun saveReceivedEntry(baseName: String, input: InputStream): Long {
        if (!tmpDir.exists()) tmpDir.mkdirs()
        val tmp = File(tmpDir, "recv_${System.nanoTime()}.part")
        var total = 0L
        try {
            FileOutputStream(tmp).use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    total += n
                }
            }
            val entry = store.receiveLanFile(tmp, baseName)
                ?: throw MtaTransferException("保存文件失败")
            synchronized(lock) {
                receiveSavedCount++
                if (state.running) {
                    state = state.copy(
                        filesDone = receiveSavedCount,
                        transferName = if (state.filesTotal > 1) entry.fileName else state.transferName,
                    )
                    emit(state)
                }
            }
            return total
        } finally {
            if (tmp.exists()) quietly { tmp.delete() }
        }
    }

    private fun onReceiveProgress(gen: Int, got: Long, total: Long) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (gen != receiveGen || !state.running) return
            if (got < total && now - lastReceiveEmit < 100L) return
            lastReceiveEmit = now
            val elapsed = (now - receiveStartedAt).coerceAtLeast(1L)
            val speed = got / 1024f / (elapsed / 1000f)
            val knownTotal = if (state.transferTotal > 0L) state.transferTotal else total
            val denominator = if (knownTotal > 0L) knownTotal else total
            state = state.copy(
                transferBytes = got,
                transferTotal = knownTotal,
                progress = if (denominator > 0L) {
                    (got.toFloat() / denominator.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                },
                elapsedMs = elapsed,
                speedKbPerSec = speed,
                progressText = "${formatBytes(got)} / ${formatBytes(denominator)} · ${formatLanSpeed(speed)}",
                filesDone = receiveSavedCount,
                speedCandles = sampleSpeedLocked(now, got, force = total > 0L && got >= total),
            )
            emit(state)
        }
    }

    private fun finishReceiveSuccess(gen: Int, result: MtaReceiveClient.Result) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (gen != receiveGen || !state.running) return
            receiveBusy = false
            val elapsed = (now - receiveStartedAt).coerceAtLeast(1L)
            val text = result.text
            if (text != null) {
                val size = text.toByteArray(Charsets.UTF_8).size.toLong()
                resetSpeedLocked()
                state = state.copy(
                    statusText = "已收到文字",
                    statusTone = StatusTone.ACCENT,
                    transferName = "文字",
                    transferBytes = size,
                    transferTotal = size,
                    progress = 1f,
                    elapsedMs = elapsed,
                    speedKbPerSec = 0f,
                    progressText = formatMtaElapsed(elapsed),
                    filesDone = 1,
                    filesTotal = 1,
                    speedCandles = emptyList(),
                )
            } else {
                val ok = result.complete
                val total = state.transferTotal
                val sampleBytes = if (ok) total else state.transferBytes
                val candles = sampleSpeedLocked(now, sampleBytes, force = true)
                val speed = if (total > 0L) total / 1024f / (elapsed / 1000f) else 0f
                state = state.copy(
                    statusText = if (ok) {
                        "已收到「${state.transferName.ifEmpty { "文件" }}」"
                    } else {
                        "文件未收齐，请重试"
                    },
                    statusTone = if (ok) StatusTone.ACCENT else StatusTone.DANGER,
                    transferBytes = if (ok) total else state.transferBytes,
                    progress = if (ok) 1f else state.progress,
                    elapsedMs = if (ok) elapsed else state.elapsedMs,
                    speedKbPerSec = if (ok) speed else state.speedKbPerSec,
                    progressText = if (total > 0L) {
                        "${formatBytes(sampleBytes)} / ${formatBytes(total)} · ${formatLanSpeed(if (ok) speed else state.speedKbPerSec)}"
                    } else {
                        formatMtaElapsed(elapsed)
                    },
                    filesDone = if (ok) state.filesTotal else state.filesDone,
                    speedCandles = candles,
                )
            }
            emit(state)
        }
    }

    private fun finishReceiveError(gen: Int, message: String) {
        synchronized(lock) {
            if (gen != receiveGen) return
            receiveBusy = false
            if (!state.running) return
            resetSpeedLocked()
            state = state.copy(
                statusText = message,
                statusTone = StatusTone.DANGER,
                progress = 0f,
                progressText = "",
                speedKbPerSec = 0f,
                speedCandles = emptyList(),
            )
            emit(state)
        }
    }

    private fun receiveErrorMessage(e: Exception): String = when (e) {
        is MtaTransferException -> e.message ?: "接收失败"
        is java.net.SocketTimeoutException -> "连接发送方超时"
        is java.net.ConnectException -> "无法连接发送方"
        is javax.net.ssl.SSLException -> "安全连接失败"
        else -> "接收失败：${e.message ?: "未知错误"}"
    }

    private fun copyTextToClipboard(text: String) {
        quietly {
            val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            manager?.setPrimaryClip(ClipData.newPlainText("NekoShare", text))
        }
    }

    private fun isReceiveCancelled(gen: Int): Boolean = synchronized(lock) {
        gen != receiveGen || !state.running
    }

    // ------------------------------------------------------------------ user actions

    fun setRole(role: LanRole) {
        var changed = false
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
            changed = true
        }
        if (changed) reconcile()
    }

    fun selectDevice(id: String) {
        synchronized(lock) {
            if (state.running || state.selectedId == id) return
            if (deviceMap[id] == null) return
            state = state.copy(
                selectedId = id,
                pinRequired = false,
                pinError = false,
                statusText = "",
                statusTone = StatusTone.NEUTRAL,
            )
            emit(state)
        }
    }

    fun refresh() {
        val shouldRestart: Boolean
        val sc: MtaBleScanner?
        synchronized(lock) {
            if (state.running) return
            shouldRestart = runtimeStarted && state.role == LanRole.SEND && scanner != null
            sc = scanner
        }
        if (!shouldRestart) {
            reconcile()
            return
        }
        quietly { sc?.pause() }
        quietly { sc?.resume() }
    }

    fun permissionDenied() {
        synchronized(lock) {
            if (state.running) return
            state = state.copy(
                statusText = "需要蓝牙与附近设备权限",
                statusTone = StatusTone.DANGER,
                discovering = false,
            )
            emit(state)
        }
    }

    /** Called after the runtime permission dialog was granted; retries the failed start. */
    fun permissionGranted() {
        var restartScan = false
        var oldScanner: MtaBleScanner? = null
        var newReceiver: MtaBleReceiver? = null
        var wantReceiver = false
        synchronized(lock) {
            if (runtimeStarted && state.role == LanRole.SEND && scanner != null) {
                oldScanner = scanner
                scanner = null
                restartScan = true
                state = state.copy(
                    discovering = true,
                    devices = emptyList(),
                    selectedId = null,
                    statusText = if (state.running) state.statusText else "正在搜索附近开启互传的设备…",
                    statusTone = if (state.running) state.statusTone else StatusTone.NEUTRAL,
                )
                emit(state)
            }
            val wantAdv = tabActive && foreground && state.role == LanRole.RECEIVE && state.running
            if (wantAdv && receiver == null) {
                val r = createReceiver()
                receiver = r
                newReceiver = r
                wantReceiver = true
            }
        }
        quietly { oldScanner?.stop() }
        if (restartScan) startScanner()
        if (wantReceiver) quietly { newReceiver?.start() }
    }

    fun toggle() {
        val role = synchronized(lock) { state.role }
        if (role == LanRole.RECEIVE) toggleReceive() else toggleSend()
    }

    private fun toggleReceive() {
        synchronized(lock) {
            if (state.running) {
                receiveGen++
                receiveBusy = false
                resetSpeedLocked()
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
                    speedCandles = emptyList(),
                )
                emit(state)
            } else {
                if (state.role != LanRole.RECEIVE) return
                receiveBusy = false
                resetSpeedLocked()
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
                emit(state)
            }
        }
        reconcile()
    }

    private fun toggleSend() {
        var srv: MtaSendServer? = null
        var gatt: MtaGattClient? = null
        var host: MtaP2pHost? = null
        val cancelling = synchronized(lock) {
            if (state.running) {
                sendCancelled = true
                sendGen++
                srv = activeServer
                activeServer = null
                gatt = activeGatt
                activeGatt = null
                host = activeHost
                activeHost = null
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
            quietly { srv?.cancelByUser() }
            quietly { gatt?.close() }
            quietly { host?.stop() }
            resumeScannerIfIdle()
            return
        }
        startSendTransfer()
    }

    private fun startSendTransfer() {
        val payload = try {
            preparePayload()
        } catch (e: MtaPrepException) {
            synchronized(lock) {
                if (!state.running) {
                    state = state.copy(statusText = e.message ?: "无法发送", statusTone = StatusTone.DANGER)
                    emit(state)
                }
            }
            return
        }
        var gen = 0
        var target: MtaDevice? = null
        synchronized(lock) {
            if (state.running || state.role != LanRole.SEND) return
            if (!runtimeStarted) {
                state = state.copy(statusText = "正在准备…", statusTone = StatusTone.ACCENT)
                emit(state)
                return
            }
            val selected = state.selectedId?.let { deviceMap[it] }
            if (selected == null) {
                state = state.copy(statusText = "先选择附近设备", statusTone = StatusTone.DANGER)
                emit(state)
                return
            }
            target = selected
            sendCancelled = false
            gen = ++sendGen
            sendStartedAt = SystemClock.elapsedRealtime()
            lastSendEmit = 0L
            resetSpeedLocked()
            state = state.copy(
                running = true,
                statusText = "正在连接 ${selected.name.ifBlank { "设备" }}…",
                statusTone = StatusTone.ACCENT,
                peerName = selected.name.ifBlank { "互传设备" },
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
        val selected = target ?: return
        startSendThread(gen, selected, payload)
    }

    private fun preparePayload(): MtaPayload {
        if (store.getOutboxMode() == OutboxMode.FILE) {
            val file = store.getOutgoingFile() ?: throw MtaPrepException("先选择要发送的文件")
            if (file.completed) throw MtaPrepException("这个文件已发送完成，请重新选择")
            if (file.totalSize <= 0L) throw MtaPrepException("文件为空")
            if (file.totalSize > 0xFFFFFFFFL) throw MtaPrepException("互传联盟暂不支持超过 4GB 的文件")
            val mime = runCatching { context.contentResolver.getType(file.uri.toUri()) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: "application/octet-stream"
            return MtaPayload(
                isText = false,
                name = file.name,
                size = file.totalSize,
                mime = mime,
                text = null,
                uri = file.uri,
            )
        }
        val text = store.getOutbox()
        if (text.isEmpty()) throw MtaPrepException("先输入要发送的文字")
        val bytes = text.toByteArray(Charsets.UTF_8)
        return MtaPayload(
            isText = true,
            name = "文字",
            size = bytes.size.toLong(),
            mime = "text/plain",
            text = text,
            uri = null,
        )
    }

    private fun updateSendStatus(gen: Int, text: String, tone: StatusTone) {
        synchronized(lock) {
            if (gen != sendGen || sendCancelled || !state.running) return
            state = state.copy(statusText = text, statusTone = tone)
            emit(state)
        }
    }

    private fun startSendThread(gen: Int, target: MtaDevice, payload: MtaPayload) {
        Thread({
            var server: MtaSendServer? = null
            var gatt: MtaGattClient? = null
            var host: MtaP2pHost? = null
            try {
                val identityForTls = synchronized(lock) {
                    if (gen != sendGen || sendCancelled) return@Thread
                    identity ?: MtaTls.identity(identityDir).also { identity = it }
                }
                val sc = synchronized(lock) { scanner }
                val btDevice = sc?.deviceFor(target.bleAddress)
                    ?: throw MtaTransferException("找不到这台蓝牙设备，请刷新后重试")
                Logs.i(
                    TAG,
                    "send start target=${target.bleAddress} name=${target.name} size=${payload.size} text=${payload.isText}",
                )
                // Android 9 / EMUI often fails connectGatt (status 133) while a
                // low-latency BLE scan is still running, so stop it first.
                quietly { sc.pause() }

                // Prepare payload (compute CRC first: the ZIP local header needs it up front)
                var effectiveSize = payload.size
                val sources: List<MtaZip.Source> = if (payload.isText) {
                    emptyList()
                } else {
                    updateSendStatus(gen, "正在准备文件…", StatusTone.ACCENT)
                    val crcAndSize = computeCrc(gen, payload)
                        ?: return@Thread
                    effectiveSize = crcAndSize.second
                    val uri = payload.uri?.toUri()
                    listOf(
                        MtaZip.Source(
                            name = payload.name,
                            size = effectiveSize,
                            crc = crcAndSize.first,
                            open = {
                                context.contentResolver.openInputStream(uri ?: throw IOException("文件路径无效"))
                                    ?: throw IOException("无法读取文件")
                            },
                        ),
                    )
                }
                if (isSendCancelled(gen)) return@Thread

                // 1. BLE GATT: connect and read DeviceInfo
                updateSendStatus(gen, "正在通过蓝牙连接 ${target.name.ifBlank { "设备" }}…", StatusTone.ACCENT)
                try {
                    Thread.sleep(600)
                } catch (_: InterruptedException) {
                }
                val gattLatch = CountDownLatch(1)
                val infoRef = AtomicReference<MtaDeviceInfo?>()
                val gattErr = AtomicReference<String?>()
                val gattClient = MtaGattClient(
                    context = context.applicationContext,
                    device = btDevice,
                    onDeviceInfo = { info ->
                        infoRef.set(info)
                        gattLatch.countDown()
                    },
                    onError = { message ->
                        gattErr.compareAndSet(null, message)
                        gattLatch.countDown()
                    },
                    log = { Logs.i(TAG, it) },
                )
                gatt = gattClient
                synchronized(lock) { if (gen == sendGen) activeGatt = gattClient }
                gattClient.connect()
                if (!gattLatch.await(45, TimeUnit.SECONDS)) throw MtaTransferException("连接蓝牙超时")
                val deviceInfo = infoRef.get()
                    ?: throw MtaTransferException(gattErr.get() ?: "连接蓝牙失败")
                if (isSendCancelled(gen)) return@Thread

                // 2. Wi-Fi Direct group
                updateSendStatus(gen, "正在建立直连热点…", StatusTone.ACCENT)
                val hostLatch = CountDownLatch(1)
                val groupRef = AtomicReference<MtaP2pGroup?>()
                val hostErr = AtomicReference<String?>()
                val p2pHost = MtaP2pHost(context.applicationContext) { Logs.i(TAG, it) }
                host = p2pHost
                synchronized(lock) { if (gen == sendGen) activeHost = p2pHost }
                p2pHost.createGroup(
                    onReady = { group ->
                        groupRef.set(group)
                        hostLatch.countDown()
                    },
                    onError = { message ->
                        hostErr.compareAndSet(null, message)
                        hostLatch.countDown()
                    },
                )
                if (!hostLatch.await(20, TimeUnit.SECONDS)) throw MtaTransferException("建立热点超时")
                val group = groupRef.get() ?: throw MtaTransferException(hostErr.get() ?: "建立热点失败")
                Logs.i(TAG, "p2p group ready ssid=${group.ssid} freq=${group.freq} owner=${group.ownerAddress}")
                if (isSendCancelled(gen)) return@Thread

                // 3. HTTPS + WSS server
                val taskId = Mta.newTaskId()
                val sendServer = MtaSendServer(
                    identity = identityForTls,
                    sources = sources,
                    senderId = deviceId,
                    senderName = alias,
                    taskId = taskId,
                    text = payload.text,
                    mimeType = payload.mime,
                    onProgress = { sent, total -> onSendProgress(gen, sent, total) },
                    log = { Logs.i(TAG, it) },
                )
                val port = sendServer.start()
                server = sendServer
                synchronized(lock) {
                    if (gen != sendGen) {
                        quietly { sendServer.close() }
                        return@Thread
                    }
                    activeServer = sendServer
                    state = state.copy(transferTotal = if (payload.isText) payload.size else effectiveSize)
                }

                // 4. Build P2pInfo (encrypt if the peer advertised a public key) and write via GATT
                var p2p = MtaP2pInfo(
                    id = deviceId,
                    ssid = group.ssid,
                    psk = group.psk,
                    mac = group.ownerAddress.ifEmpty { group.bssid },
                    port = port,
                    freq = group.freq,
                )
                val peerKey = deviceInfo.key?.takeIf { it.isNotEmpty() }
                if (peerKey != null) {
                    p2p = try {
                        MtaCrypto.encryptP2pInfo(p2p, peerKey)
                    } catch (e: Exception) {
                        throw MtaTransferException("加密直连信息失败：${e.message ?: "未知错误"}")
                    }
                }
                updateSendStatus(gen, "等待对方连接热点…", StatusTone.ACCENT)
                val writeLatch = CountDownLatch(1)
                val writeOk = AtomicBoolean(false)
                gattClient.writeP2p(p2p.toJson()) { ok ->
                    writeOk.set(ok)
                    writeLatch.countDown()
                }
                if (!writeLatch.await(15, TimeUnit.SECONDS)) throw MtaTransferException("发送直连信息超时")
                if (!writeOk.get()) throw MtaTransferException("发送直连信息失败")
                Logs.i(TAG, "p2p info written port=$port")
                if (isSendCancelled(gen)) return@Thread

                val result = sendServer.awaitResult(SEND_TIMEOUT_MS)
                if (isSendCancelled(gen)) return@Thread
                when (result.kind) {
                    MtaSendServer.Kind.SUCCESS -> finishSendSuccess(gen, payload, effectiveSize)
                    MtaSendServer.Kind.INCOMPLETE -> finishSendError(gen, "对方未收齐文件")
                    MtaSendServer.Kind.REJECTED -> finishSendError(gen, rejectText(result.reason))
                    MtaSendServer.Kind.CANCELLED -> Unit
                    MtaSendServer.Kind.FAILED -> finishSendError(
                        gen,
                        result.reason.ifBlank { "发送失败" },
                    )
                }
            } catch (e: Exception) {
                if (!isSendCancelled(gen)) {
                    Logs.w(TAG, "send failed: ${e.javaClass.simpleName}: ${e.message}")
                    finishSendError(gen, sendErrorMessage(e))
                }
            } finally {
                quietly { server?.close() }
                quietly { gatt?.close() }
                quietly { host?.stop() }
                val shouldResume = synchronized(lock) {
                    if (gen == sendGen) {
                        activeServer = null
                        activeGatt = null
                        activeHost = null
                    }
                    gen == sendGen && runtimeStarted && state.role == LanRole.SEND && !state.running
                }
                if (shouldResume) resumeScannerIfIdle()
            }
        }, "tietie-mta-send").apply { isDaemon = true }.start()
    }

    private fun resumeScannerIfIdle() {
        val sc = synchronized(lock) {
            if (!runtimeStarted || state.role != LanRole.SEND || state.running) return
            scanner
        }
        quietly { sc?.resume() }
    }

    /** Reads the outgoing file once to obtain its CRC32 and actual byte length. */
    private fun computeCrc(gen: Int, payload: MtaPayload): Pair<Long, Long>? {
        val crc = CRC32()
        var total = 0L
        val input = payload.uri?.toUri()?.let { context.contentResolver.openInputStream(it) }
            ?: throw MtaTransferException("无法读取文件")
        input.use { stream ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                if (isSendCancelled(gen)) return null
                val n = stream.read(buffer)
                if (n < 0) break
                crc.update(buffer, 0, n)
                total += n
            }
        }
        return crc.value to total
    }

    private fun isSendCancelled(gen: Int): Boolean {
        if (sendCancelled) return true
        synchronized(lock) { return gen != sendGen || !state.running }
    }

    private fun rejectText(reason: String): String = when {
        reason.isBlank() -> "对方拒绝了"
        reason.contains("refuse", ignoreCase = true) -> "对方拒绝了"
        reason.contains("no response", ignoreCase = true) -> "对方未响应"
        reason.contains("interrupt", ignoreCase = true) -> "对方已取消"
        else -> "对方已终止：$reason"
    }

    private fun sendErrorMessage(e: Exception): String = when (e) {
        is MtaTransferException -> e.message ?: "发送失败"
        is java.net.SocketTimeoutException -> "连接对方超时"
        is java.net.ConnectException -> "无法连接对方"
        is java.net.UnknownHostException -> "网络不可用"
        is javax.net.ssl.SSLException -> "安全连接失败"
        else -> "发送失败：${e.message ?: "未知错误"}"
    }

    private fun onSendProgress(gen: Int, sent: Long, total: Long) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (gen != sendGen || !state.running) return
            if (sent < total && now - lastSendEmit < 100L) return
            lastSendEmit = now
            val elapsed = (now - sendStartedAt).coerceAtLeast(1L)
            val speed = sent / 1024f / (elapsed / 1000f)
            val denominator = if (total > 0L) total else state.transferTotal
            state = state.copy(
                transferBytes = sent,
                transferTotal = denominator,
                progress = if (denominator > 0L) {
                    (sent.toFloat() / denominator.toFloat()).coerceIn(0f, 1f)
                } else {
                    1f
                },
                elapsedMs = elapsed,
                speedKbPerSec = speed,
                progressText = "${formatBytes(sent)} / ${formatBytes(denominator)} · ${formatLanSpeed(speed)}",
                speedCandles = sampleSpeedLocked(now, sent, force = sent >= total),
            )
            emit(state)
        }
    }

    private fun finishSendSuccess(gen: Int, payload: MtaPayload, effectiveSize: Long) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (gen != sendGen || sendCancelled) return
            activeServer = null
            activeGatt = null
            activeHost = null
            val elapsed = (now - sendStartedAt).coerceAtLeast(1L)
            val speed = payload.size / 1024f / (elapsed / 1000f)
            val inline = payload.isText
            val candles = if (inline) {
                resetSpeedLocked()
                emptyList()
            } else {
                sampleSpeedLocked(now, effectiveSize, force = true)
            }
            state = state.copy(
                running = false,
                statusText = if (payload.isText) "已发送文字" else "已发送「${payload.name}」",
                statusTone = StatusTone.ACCENT,
                transferName = payload.name,
                transferBytes = payload.size,
                transferTotal = payload.size,
                progress = 1f,
                elapsedMs = elapsed,
                speedKbPerSec = speed,
                progressText = if (inline) {
                    formatMtaElapsed(elapsed)
                } else {
                    "${formatMtaElapsed(elapsed)} · ${formatLanSpeed(speed)}"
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
            activeServer = null
            activeGatt = null
            activeHost = null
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
}

private fun formatMtaElapsed(ms: Long): String {
    if (ms <= 0L) return "0.0 s"
    val seconds = ms / 1000.0
    return if (seconds < 60.0) {
        String.format(Locale.US, "%.1f s", seconds)
    } else {
        val total = ms / 1000
        String.format(Locale.US, "%d:%02d", total / 60, total % 60)
    }
}
