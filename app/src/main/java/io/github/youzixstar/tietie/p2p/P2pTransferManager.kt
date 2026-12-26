package io.github.youzixstar.tietie.p2p

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.WpsInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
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
import io.github.youzixstar.tietie.lansend.FileMeta
import io.github.youzixstar.tietie.lansend.LS_MAX_MESSAGE_BYTES
import io.github.youzixstar.tietie.lansend.LocalSendClient
import io.github.youzixstar.tietie.lansend.LocalSendDeviceInfo
import io.github.youzixstar.tietie.lansend.LocalSendIdentity
import io.github.youzixstar.tietie.lansend.LocalSendServer
import io.github.youzixstar.tietie.lansend.LocalSendServerListener
import io.github.youzixstar.tietie.lansend.LocalSendTarget
import io.github.youzixstar.tietie.lansend.PrepareResult
import io.github.youzixstar.tietie.lansend.PrepareUploadRequest
import io.github.youzixstar.tietie.lansend.UploadResult
import io.github.youzixstar.tietie.lansend.formatLanSpeed
import io.github.youzixstar.tietie.lansend.sha256OfStream
import io.github.youzixstar.tietie.mutualshare.MtaP2pHost
import io.github.youzixstar.tietie.quietly
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private class P2pPrepException(message: String) : Exception(message)

private class P2pPayload(
    val isText: Boolean,
    val name: String,
    val size: Long,
    val mime: String,
    val preview: String?,
    val textBytes: ByteArray?,
    val uri: String?,
)

/**
 * Wi-Fi Direct (P2P) transfer manager.
 *
 * The receive side creates a P2P group (acting as group owner) and serves the
 * LocalSend v2 HTTP API on the direct link; the send side discovers nearby P2P
 * devices, joins the receiver's group and uploads over that link. The UI state
 * is a [LanUiState] so the page reuses the LocalSend screens.
 */
class P2pTransferManager(
    private val context: Context,
    private val store: Store,
    private val emit: (LanUiState) -> Unit,
) {
    private companion object {
        const val TAG = "P2P"
        const val PORT = 53320
        const val RATE_SAMPLE_MS = 200L
        const val CONNECT_TIMEOUT_MS = 35_000L
        const val PEER_POLL_MS = 1200L
        const val REDISCOVER_MS = 12_000L
        const val EMPTY_PEERS_CLEAR_MS = 6_000L
    }

    private val lock = Any()
    private val alias: String = defaultAlias()
    private var state = LanUiState(localAlias = alias)
    private val identityDir = File(context.filesDir, "p2p")
    private val tmpDir = File(context.filesDir, "p2p_tmp")
    private var identity: LocalSendIdentity? = null
    private var client: LocalSendClient? = null
    private var server: LocalSendServer? = null
    private var host: MtaP2pHost? = null

    private var tabActive = false
    private var foreground = true
    private var receiveGen = 0
    private var sendGen = 0
    @Volatile
    private var sendCancelled = false
    private var activeConn: HttpURLConnection? = null
    private var sendStartedAt = 0L
    private var lastSendEmit = 0L

    private var connectedAddress: String? = null
    private var groupOwnerAddress: String? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var receiverRegistered = false
    private var lastDiscoverAt = 0L
    private var emptyPeersSince = 0L
    private var discoverRetries = 0

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    Logs.i(TAG, "broadcast: peers changed")
                    requestPeersOnce()
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    Logs.i(TAG, "broadcast: connection changed")
                    logConnectionInfo()
                }
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val wifiState = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    Logs.i(TAG, "broadcast: p2p state=$wifiState")
                }
                WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                    val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(
                            WifiP2pManager.EXTRA_WIFI_P2P_DEVICE,
                            android.net.wifi.p2p.WifiP2pDevice::class.java,
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE)
                    }
                    Logs.i(TAG, "broadcast: this device name=${device?.deviceName} status=${device?.status}")
                }
            }
        }
    }

    private val executor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "tietie-p2p").apply { isDaemon = true }
    }

    private val deviceMap = LinkedHashMap<String, LanDevice>()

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

    private fun defaultAlias(): String {
        val model = runCatching { Build.MODEL?.trim() }.getOrNull().orEmpty()
        return model.ifEmpty { "Android" }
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
        if (!changed) return
        if (active) {
            ensureP2p()
            registerP2pReceiver()
            if (foreground && synchronized(lock) { state.role } == LanRole.SEND) {
                startDiscovery(clear = false)
            }
        } else {
            unregisterP2pReceiver()
            stopAll()
        }
    }

    fun onPause() {
        synchronized(lock) { foreground = false }
        stopAll()
    }

    fun onResume() {
        synchronized(lock) { foreground = true }
        if (tabActive && synchronized(lock) { state.role } == LanRole.SEND) startDiscovery(clear = false)
    }

    fun stop() {
        synchronized(lock) {
            tabActive = false
            foreground = false
        }
        unregisterP2pReceiver()
        stopAll()
    }

    private fun stopAll() {
        var oldServer: LocalSendServer? = null
        var oldHost: MtaP2pHost? = null
        var oldConn: HttpURLConnection? = null
        synchronized(lock) {
            sendCancelled = true
            sendGen++
            receiveGen++
            oldServer = server
            server = null
            oldHost = host
            host = null
            oldConn = activeConn
            activeConn = null
            connectedAddress = null
            groupOwnerAddress = null
            resetReceiveTrackingLocked()
            deviceMap.clear()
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
                localAlias = alias,
            )
            emit(state)
        }
        mainHandler.removeCallbacks(pollPeersRunnable)
        stopPeerDiscovery()
        quietly { oldConn?.disconnect() }
        quietly { oldServer?.cancelActiveSession() }
        quietly { oldServer?.stop() }
        quietly { oldHost?.stop() }
        removeSenderGroup()
    }

    // ------------------------------------------------------------------ Wi-Fi Direct plumbing

    @SuppressLint("MissingPermission")
    private fun ensureP2p(): WifiP2pManager? {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Logs.w(TAG, "ensureP2p called off main thread")
        }
        p2pManager?.let { return it }
        val mgr = context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (mgr == null) {
            failAll("这台设备不支持 Wi-Fi Direct")
            return null
        }
        val ch = try {
            mgr.initialize(context.applicationContext, Looper.getMainLooper(), null)
        } catch (e: Exception) {
            Logs.e(TAG, "initialize WifiP2pManager failed", e)
            null
        }
        if (ch == null) {
            failAll("无法初始化 Wi-Fi Direct")
            return null
        }
        p2pManager = mgr
        p2pChannel = ch
        return mgr
    }

    private fun failAll(message: String) {
        synchronized(lock) {
            state = state.copy(running = false, discovering = false, statusText = message, statusTone = StatusTone.DANGER)
            emit(state)
        }
    }

    @SuppressLint("MissingPermission")
    private fun removeSenderGroup(onDone: (() -> Unit)? = null) {
        mainHandler.post {
            val mgr = p2pManager
            val ch = p2pChannel
            if (mgr == null || ch == null) {
                onDone?.invoke()
                return@post
            }
            val doRemove: () -> Unit = {
                try {
                    mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            Logs.i(TAG, "removeGroup ok")
                            onDone?.invoke()
                        }

                        override fun onFailure(reason: Int) {
                            Logs.i(TAG, "removeGroup failed reason=$reason")
                            onDone?.invoke()
                        }
                    })
                } catch (e: Exception) {
                    Logs.w(TAG, "removeGroup error: ${e.message}")
                    onDone?.invoke()
                }
            }
            try {
                mgr.cancelConnect(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        Logs.i(TAG, "cancelConnect ok")
                        mainHandler.postDelayed(doRemove, 150)
                    }

                    override fun onFailure(reason: Int) {
                        Logs.i(TAG, "cancelConnect failed reason=$reason")
                        mainHandler.postDelayed(doRemove, 150)
                    }
                })
            } catch (e: Exception) {
                Logs.w(TAG, "cancelConnect error: ${e.message}")
                doRemove()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun logConnectionInfo() {
        val mgr = p2pManager
        val ch = p2pChannel
        if (mgr == null || ch == null) return
        try {
            @Suppress("DEPRECATION")
            mgr.requestConnectionInfo(ch) { info ->
                Logs.i(
                    TAG,
                    "connection info: formed=${info?.groupFormed == true} isGO=${info?.isGroupOwner} " +
                        "owner=${info?.groupOwnerAddress?.hostAddress}",
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun wifiEnabled(): Boolean {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        return wm == null || wm.isWifiEnabled
    }

    private fun reasonText(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "设备不支持 Wi-Fi Direct"
        WifiP2pManager.BUSY -> "系统忙，请稍后重试"
        WifiP2pManager.NO_SERVICE_REQUESTS -> "等待系统确认"
        WifiP2pManager.ERROR -> "对方未就绪（请确认对方已点「接收」并停留在接收页）"
        else -> "系统错误（$reason）"
    }

    // ------------------------------------------------------------------ discovery (send role)

    private fun registerP2pReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        try {
            ContextCompat.registerReceiver(
                context.applicationContext,
                p2pReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
            Logs.i(TAG, "p2p receiver registered")
        } catch (e: Exception) {
            Logs.w(TAG, "register receiver failed: ${e.message}")
        }
    }

    private fun unregisterP2pReceiver() {
        if (!receiverRegistered) return
        try {
            context.applicationContext.unregisterReceiver(p2pReceiver)
        } catch (_: Exception) {
        }
        receiverRegistered = false
    }

    private fun stopPeerDiscovery() {
        mainHandler.removeCallbacks(pollPeersRunnable)
        val mgr = p2pManager
        val ch = p2pChannel
        if (mgr != null && ch != null) {
            try {
                mgr.stopPeerDiscovery(ch, null)
            } catch (_: Exception) {
            }
        }
        synchronized(lock) {
            lastDiscoverAt = 0L
            emptyPeersSince = 0L
        }
    }

    private fun startDiscovery(clear: Boolean = true) {
        val mgr = ensureP2p() ?: return
        val ch = p2pChannel ?: return
        synchronized(lock) {
            if (!tabActive || !foreground || state.role != LanRole.SEND || state.running) return
            if (!wifiEnabled()) {
                state = state.copy(
                    discovering = false,
                    devices = emptyList(),
                    selectedId = null,
                    statusText = "请先开启 Wi-Fi",
                    statusTone = StatusTone.DANGER,
                )
                emit(state)
                return
            }
            if (clear) {
                deviceMap.clear()
                state = state.copy(
                    discovering = true,
                    devices = emptyList(),
                    selectedId = null,
                    localAlias = alias,
                    statusText = "正在搜索附近设备…",
                    statusTone = StatusTone.NEUTRAL,
                )
            } else {
                state = state.copy(
                    discovering = true,
                    localAlias = alias,
                    statusText = if (state.devices.isEmpty()) "正在搜索附近设备…" else state.statusText,
                    statusTone = if (state.devices.isEmpty()) StatusTone.NEUTRAL else state.statusTone,
                )
            }
            emptyPeersSince = 0L
            emit(state)
        }
        Logs.i(TAG, "startDiscovery clear=$clear")
        synchronized(lock) { discoverRetries = 0 }
        discoverPeers(mgr, ch)
        mainHandler.removeCallbacks(pollPeersRunnable)
        mainHandler.post(pollPeersRunnable)
    }

    @SuppressLint("MissingPermission")
    private fun discoverPeers(mgr: WifiP2pManager, ch: WifiP2pManager.Channel) {
        synchronized(lock) { lastDiscoverAt = SystemClock.elapsedRealtime() }
        try {
            mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    Logs.i(TAG, "discoverPeers started")
                }

                override fun onFailure(reason: Int) {
                    Logs.w(TAG, "discoverPeers failed reason=$reason")
                    val shouldRetry = synchronized(lock) {
                        if (tabActive && foreground && state.role == LanRole.SEND && !state.running &&
                            reason == WifiP2pManager.BUSY && discoverRetries < 2
                        ) {
                            discoverRetries++
                            true
                        } else {
                            false
                        }
                    }
                    if (shouldRetry) {
                        Logs.i(TAG, "discover busy, retry #$discoverRetries after cleanup")
                        removeSenderGroup {
                            mainHandler.postDelayed({
                                val still = synchronized(lock) {
                                    tabActive && foreground && state.role == LanRole.SEND && !state.running
                                }
                                if (still) discoverPeers(mgr, ch)
                            }, 500)
                        }
                        return
                    }
                    synchronized(lock) {
                        if (tabActive && foreground && state.role == LanRole.SEND && !state.running) {
                            state = state.copy(
                                statusText = "搜索失败：${reasonText(reason)}",
                                statusTone = StatusTone.DANGER,
                            )
                            emit(state)
                        }
                    }
                }
            })
        } catch (e: SecurityException) {
            synchronized(lock) {
                state = state.copy(
                    discovering = false,
                    statusText = "缺少附近 Wi-Fi 设备权限",
                    statusTone = StatusTone.DANGER,
                )
                emit(state)
            }
        } catch (e: Exception) {
            Logs.w(TAG, "discoverPeers error: ${e.message}")
        }
    }

    private fun requestPeersOnce() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { requestPeersOnce() }
            return
        }
        val mgr = p2pManager
        val ch = p2pChannel
        if (mgr == null || ch == null) return
        try {
            @Suppress("DEPRECATION")
            mgr.requestPeers(ch) { peerList ->
                val peers = peerList?.deviceList.orEmpty()
                val now = SystemClock.elapsedRealtime()
                synchronized(lock) {
                    if (!tabActive || !foreground || state.role != LanRole.SEND || state.running) {
                        return@requestPeers
                    }
                    val next = LinkedHashMap<String, LanDevice>()
                    for (peer in peers) {
                        val address = peer.deviceAddress ?: continue
                        if (address.isBlank()) continue
                        val name = peer.deviceName?.trim().orEmpty().ifEmpty { "Android 设备" }
                        next[address] = LanDevice(
                            id = address,
                            alias = name,
                            model = "Wi-Fi Direct",
                            deviceType = "mobile",
                            ip = "",
                            port = 0,
                            protocol = "http",
                        )
                    }
                    if (next.isNotEmpty()) {
                        emptyPeersSince = 0L
                        if (next != deviceMap) {
                            deviceMap.clear()
                            deviceMap.putAll(next)
                            Logs.i(
                                TAG,
                                "peers found n=${next.size}: " +
                                    next.values.joinToString { "${it.alias}@${it.id}" },
                            )
                        }
                    } else if (deviceMap.isNotEmpty()) {
                        if (emptyPeersSince == 0L) {
                            emptyPeersSince = now
                        } else if (now - emptyPeersSince >= EMPTY_PEERS_CLEAR_MS) {
                            Logs.i(TAG, "peers lost, clearing device list")
                            deviceMap.clear()
                            emptyPeersSince = 0L
                        }
                    }
                    val devices = deviceMap.values.toList()
                    var selected = state.selectedId?.takeIf { id -> devices.any { it.id == id } }
                    if (selected == null && devices.size == 1) {
                        selected = devices.first().id
                        Logs.i(TAG, "auto-selected only peer ${devices.first().alias}@$selected")
                    }
                    if (devices != state.devices || selected != state.selectedId) {
                        state = state.copy(devices = devices, selectedId = selected)
                        emit(state)
                    }
                }
            }
        } catch (e: SecurityException) {
            Logs.w(TAG, "requestPeers SecurityException")
            synchronized(lock) {
                state = state.copy(
                    discovering = false,
                    statusText = "缺少附近 Wi-Fi 设备权限",
                    statusTone = StatusTone.DANGER,
                )
                emit(state)
            }
        } catch (_: Exception) {
            // Keep polling; transient framework errors are common while scanning.
        }
    }

    private val pollPeersRunnable = object : Runnable {
        override fun run() {
            val active = synchronized(lock) {
                tabActive && foreground && state.role == LanRole.SEND && !state.running && state.discovering
            }
            if (!active) return
            val mgr = p2pManager
            val ch = p2pChannel
            if (mgr == null || ch == null) return
            mainHandler.postDelayed(this, PEER_POLL_MS)
            requestPeersOnce()
            val now = SystemClock.elapsedRealtime()
            val shouldRediscover = synchronized(lock) {
                active && state.devices.isEmpty() && now - lastDiscoverAt >= REDISCOVER_MS
            }
            if (shouldRediscover) {
                Logs.i(TAG, "rediscover peers (no devices after ${now - lastDiscoverAt}ms)")
                discoverPeers(mgr, ch)
            }
        }
    }

    // ------------------------------------------------------------------ user actions

    fun setRole(role: LanRole) {
        var needStop = false
        var startScan = false
        synchronized(lock) {
            if (state.running || state.role == role) return
            needStop = connectedAddress != null || groupOwnerAddress != null || host != null || server != null
            sendCancelled = true
            sendGen++
            receiveGen++
            resetReceiveTrackingLocked()
            deviceMap.clear()
            connectedAddress = null
            groupOwnerAddress = null
            state = state.copy(
                role = role,
                discovering = false,
                devices = emptyList(),
                selectedId = null,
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
                localAlias = alias,
            )
            emit(state)
            startScan = role == LanRole.SEND && tabActive && foreground
        }
        if (role != LanRole.SEND) {
            stopPeerDiscovery()
        }
        if (needStop) {
            var oldServer: LocalSendServer? = null
            var oldHost: MtaP2pHost? = null
            synchronized(lock) {
                oldServer = server
                server = null
                oldHost = host
                host = null
            }
            quietly { oldServer?.cancelActiveSession() }
            quietly { oldServer?.stop() }
            quietly { oldHost?.stop() }
            removeSenderGroup()
        }
        if (startScan) startDiscovery()
    }

    fun selectDevice(id: String) {
        var resetGroup = false
        synchronized(lock) {
            if (state.running || state.selectedId == id) return
            if (state.devices.none { it.id == id }) return
            resetGroup = connectedAddress != null && connectedAddress != id
            if (resetGroup) {
                connectedAddress = null
                groupOwnerAddress = null
            }
            state = state.copy(
                selectedId = id,
                statusText = "",
                statusTone = StatusTone.NEUTRAL,
                pinRequired = false,
                pinError = false,
            )
            emit(state)
        }
        if (resetGroup) removeSenderGroup()
    }

    fun refresh() {
        val active = synchronized(lock) {
            tabActive && foreground && state.role == LanRole.SEND && !state.running
        }
        if (active) startDiscovery(clear = true)
    }

    fun permissionDenied() {
        synchronized(lock) {
            if (state.running) return
            state = state.copy(
                statusText = "需要附近 Wi-Fi 设备权限",
                statusTone = StatusTone.DANGER,
                discovering = false,
            )
            emit(state)
        }
    }

    fun toggle() {
        val role = synchronized(lock) { state.role }
        if (role == LanRole.RECEIVE) toggleReceive() else toggleSend()
    }

    // ------------------------------------------------------------------ receive role

    private fun toggleReceive() {
        var oldServer: LocalSendServer? = null
        var oldHost: MtaP2pHost? = null
        val start: Boolean
        val gen: Int
        synchronized(lock) {
            if (state.running) {
                receiveGen++
                oldServer = server
                server = null
                oldHost = host
                host = null
                resetReceiveTrackingLocked()
                state = state.copy(
                    running = false,
                    discovering = false,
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
                    localAlias = alias,
                )
                emit(state)
                start = false
                gen = receiveGen
            } else {
                if (!wifiEnabled()) {
                    state = state.copy(statusText = "请先开启 Wi-Fi", statusTone = StatusTone.DANGER)
                    emit(state)
                    return
                }
                receiveGen++
                gen = receiveGen
                resetReceiveTrackingLocked()
                state = state.copy(
                    running = true,
                    discovering = false,
                    devices = emptyList(),
                    selectedId = null,
                    statusText = "正在建立直连热点…",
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
                    localAlias = alias,
                )
                emit(state)
                start = true
            }
        }
        if (!start) {
            quietly { oldServer?.cancelActiveSession() }
            quietly { oldServer?.stop() }
            quietly { oldHost?.stop() }
            return
        }
        startReceive(gen)
    }

    private fun startReceive(gen: Int) {
        executor.execute {
            try {
                val id = LocalSendIdentity.loadOrCreate(identityDir)
                val srv = LocalSendServer(tmpDir, serverListener)
                val boundPort = srv.start(PORT)
                var accepted = false
                synchronized(lock) {
                    if (gen == receiveGen && state.running && state.role == LanRole.RECEIVE) {
                        identity = id
                        server = srv
                        accepted = true
                    }
                }
                if (!accepted) {
                    quietly { srv.stop() }
                    return@execute
                }
                Logs.i(TAG, "receive server ready port=$boundPort")
                mainHandler.post {
                    val stillActive = synchronized(lock) {
                        gen == receiveGen && state.running && state.role == LanRole.RECEIVE
                    }
                    if (!stillActive) return@post
                    stopPeerDiscovery()
                    val p2pHost = MtaP2pHost(context.applicationContext) { msg -> Logs.i(TAG, msg) }
                    synchronized(lock) {
                        if (gen == receiveGen && state.running) {
                            host = p2pHost
                        } else {
                            quietly { p2pHost.stop() }
                            return@synchronized
                        }
                    }
                    Logs.i(TAG, "createGroup requested")
                    p2pHost.createGroup(
                        onReady = { group ->
                            Logs.i(TAG, "group ready ssid=${group.ssid} freq=${group.freq} owner=${group.ownerAddress}")
                            synchronized(lock) {
                                if (gen == receiveGen && state.running && state.role == LanRole.RECEIVE) {
                                    state = state.copy(
                                        statusText = "等待对方连接…（请让对方在「发送」页选择本机）",
                                        statusTone = StatusTone.ACCENT,
                                        localAlias = alias,
                                    )
                                    emit(state)
                                }
                            }
                        },
                        onError = { message ->
                            Logs.w(TAG, "createGroup failed: $message")
                            var failedServer: LocalSendServer? = null
                            var failedHost: MtaP2pHost? = null
                            synchronized(lock) {
                                if (gen == receiveGen) {
                                    failedServer = server
                                    server = null
                                    failedHost = host
                                    host = null
                                    state = state.copy(
                                        running = false,
                                        discovering = false,
                                        statusText = message,
                                        statusTone = StatusTone.DANGER,
                                    )
                                    emit(state)
                                }
                            }
                            quietly { failedServer?.stop() }
                            quietly { failedHost?.stop() }
                        },
                    )
                }
            } catch (e: Exception) {
                Logs.e(TAG, "start receive failed", e)
                synchronized(lock) {
                    if (gen == receiveGen) {
                        state = state.copy(
                            running = false,
                            discovering = false,
                            statusText = "启动失败：${e.message ?: "未知错误"}",
                            statusTone = StatusTone.DANGER,
                        )
                        emit(state)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ send role

    private fun toggleSend() {
        var oldConn: HttpURLConnection? = null
        val cancelling = synchronized(lock) {
            if (state.running) {
                sendCancelled = true
                sendGen++
                oldConn = activeConn
                activeConn = null
                connectedAddress = null
                groupOwnerAddress = null
                resetSpeedLocked()
                state = state.copy(
                    running = false,
                    discovering = false,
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
            quietly { oldConn?.disconnect() }
            removeSenderGroup {
                if (synchronized(lock) { tabActive && foreground && state.role == LanRole.SEND }) {
                    mainHandler.postDelayed({ startDiscovery(clear = false) }, 150)
                }
            }
            return
        }
        startSend()
    }

    private fun startSend() {
        var selected: LanDevice? = null
        var payload: P2pPayload? = null
        var gen = 0
        synchronized(lock) {
            if (state.running || state.role != LanRole.SEND) return
            selected = state.selectedId?.let { deviceMap[it] }
            if (selected == null) {
                Logs.i(TAG, "send pressed without selected device (devices=${state.devices.size})")
                state = state.copy(statusText = "请先在上方列表选择对方设备", statusTone = StatusTone.DANGER)
                emit(state)
                return
            }
            if (!wifiEnabled()) {
                state = state.copy(statusText = "请先开启 Wi-Fi", statusTone = StatusTone.DANGER)
                emit(state)
                return
            }
            payload = try {
                preparePayload()
            } catch (e: P2pPrepException) {
                state = state.copy(statusText = e.message ?: "准备失败", statusTone = StatusTone.DANGER)
                emit(state)
                return
            }
            sendCancelled = false
            gen = ++sendGen
            sendStartedAt = SystemClock.elapsedRealtime()
            lastSendEmit = 0L
            resetSpeedLocked()
            state = state.copy(
                running = true,
                discovering = false,
                statusText = "正在连接 ${selected.alias}…（约需 5–15 秒）",
                statusTone = StatusTone.ACCENT,
                peerName = selected.alias,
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
                localAlias = alias,
            )
            emit(state)
        }
        val device = selected ?: return
        val data = payload ?: return
        stopPeerDiscovery()
        val cached = synchronized(lock) {
            connectedAddress == device.id && groupOwnerAddress != null
        }
        val owner = synchronized(lock) { groupOwnerAddress }
        if (cached && !owner.isNullOrBlank()) {
            startSendThread(gen, device, LocalSendTarget(owner, PORT, "http"), data)
        } else {
            connectAndSend(gen, device, data)
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectAndSend(gen: Int, device: LanDevice, payload: P2pPayload) {
        val mgr = ensureP2p() ?: run {
            finishSendError(gen, "这台设备不支持 Wi-Fi Direct")
            return
        }
        val ch = p2pChannel ?: run {
            finishSendError(gen, "无法初始化 Wi-Fi Direct")
            return
        }
        val startedAt = SystemClock.elapsedRealtime()
        val deadline = startedAt + CONNECT_TIMEOUT_MS
        var connectAttempted = false
        var connected = false
        var busyRetries = 0
        var lastFormed = -1
        var lastConnectEmit = 0L

        fun active(): Boolean = synchronized(lock) {
            gen == sendGen && state.running && !sendCancelled
        }

        val hadGroup = synchronized(lock) { connectedAddress != null || groupOwnerAddress != null }
        if (hadGroup) {
            synchronized(lock) {
                connectedAddress = null
                groupOwnerAddress = null
            }
        }

        lateinit var pollConnection: () -> Unit
        pollConnection = poll@{
            if (!active() || connected) return@poll
            val now = SystemClock.elapsedRealtime()
            if (now > deadline) {
                finishSendError(gen, "连接超时，请确认对方停留在「接收」页后重试")
                return@poll
            }
            if (now - lastConnectEmit >= 2000L) {
                lastConnectEmit = now
                val waited = ((now - startedAt) / 1000L).coerceAtLeast(0L)
                Logs.i(TAG, "connecting… waited=${waited}s formed=$lastFormed")
                synchronized(lock) {
                    if (active()) {
                        state = state.copy(
                            statusText = "正在连接 ${device.alias}… 已等待 $waited 秒，请勿停止",
                            statusTone = StatusTone.ACCENT,
                        )
                        emit(state)
                    }
                }
            }
            try {
                @Suppress("DEPRECATION")
                mgr.requestConnectionInfo(ch) { info ->
                    if (!active() || connected) return@requestConnectionInfo
                    val formed = if (info != null && info.groupFormed) 1 else 0
                    if (formed != lastFormed) {
                        lastFormed = formed
                        Logs.i(
                            TAG,
                            "connection info formed=$formed isGO=${info?.isGroupOwner} " +
                                "owner=${info?.groupOwnerAddress?.hostAddress}",
                        )
                    }
                    if (info != null && info.groupFormed) {
                        val owner = info.groupOwnerAddress?.hostAddress
                        if (info.isGroupOwner) {
                            finishSendError(gen, "连接失败：未能加入对方分组")
                        } else if (!owner.isNullOrBlank()) {
                            connected = true
                            synchronized(lock) {
                                connectedAddress = device.id
                                groupOwnerAddress = owner
                            }
                            Logs.i(TAG, "connected peer=${device.id} owner=$owner")
                            startSendThread(gen, device, LocalSendTarget(owner, PORT, "http"), payload)
                        } else {
                            mainHandler.postDelayed({ pollConnection() }, 500)
                        }
                    } else {
                        mainHandler.postDelayed({ pollConnection() }, 500)
                    }
                }
            } catch (_: Exception) {
                mainHandler.postDelayed({ pollConnection() }, 500)
            }
        }

        lateinit var doConnect: () -> Unit
        doConnect = connect@{
            if (!active() || connectAttempted) return@connect
            connectAttempted = true
            val config = WifiP2pConfig().apply {
                deviceAddress = device.id
                wps.setup = WpsInfo.PBC
                groupOwnerIntent = 0
            }
            try {
                mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        Logs.i(TAG, "connect request sent to ${device.id}")
                        mainHandler.postDelayed({ pollConnection() }, 500)
                    }

                    override fun onFailure(reason: Int) {
                        Logs.w(TAG, "connect failed reason=$reason")
                        if (!active()) return
                        if (reason == WifiP2pManager.BUSY && busyRetries < 4 &&
                            SystemClock.elapsedRealtime() < deadline
                        ) {
                            busyRetries++
                            connectAttempted = false
                            Logs.i(TAG, "connect busy, clearing stale link then retry #$busyRetries")
                            synchronized(lock) {
                                if (active()) {
                                    state = state.copy(
                                        statusText = "系统忙，正在清理上次连接…（重试 $busyRetries）",
                                        statusTone = StatusTone.ACCENT,
                                    )
                                    emit(state)
                                }
                            }
                            removeSenderGroup {
                                if (active()) mainHandler.postDelayed({ doConnect() }, 700)
                            }
                        } else {
                            finishSendError(gen, "连接失败：${reasonText(reason)}")
                        }
                    }
                })
            } catch (e: SecurityException) {
                finishSendError(gen, "缺少附近 Wi-Fi 设备权限")
            } catch (e: Exception) {
                finishSendError(gen, "连接失败：${e.message ?: "未知错误"}")
            }
        }

        mainHandler.postDelayed({
            if (active() && !connected) finishSendError(gen, "连接超时，请确认对方停留在「接收」页后重试")
        }, CONNECT_TIMEOUT_MS)
        if (hadGroup) {
            removeSenderGroup {
                if (active()) mainHandler.postDelayed({ doConnect() }, 400)
            }
        } else {
            doConnect()
        }
    }

    private fun preparePayload(): P2pPayload {
        if (store.getOutboxMode() == OutboxMode.FILE) {
            val file = store.getOutgoingFile() ?: throw P2pPrepException("先选择文件")
            if (file.totalSize <= 0L) throw P2pPrepException("文件为空")
            val mime = runCatching { context.contentResolver.getType(file.uri.toUri()) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: "application/octet-stream"
            return P2pPayload(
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
        if (text.isEmpty()) throw P2pPrepException("先输入文字")
        val bytes = text.toByteArray(Charsets.UTF_8)
        return P2pPayload(
            isText = true,
            name = "文字.txt",
            size = bytes.size.toLong(),
            mime = "text/plain",
            preview = text.takeIf { bytes.size <= LS_MAX_MESSAGE_BYTES },
            textBytes = bytes,
            uri = null,
        )
    }

    private fun openPayload(payload: P2pPayload): InputStream? {
        return if (payload.isText) {
            ByteArrayInputStream(payload.textBytes ?: ByteArray(0))
        } else {
            payload.uri?.toUri()?.let { context.contentResolver.openInputStream(it) }
        }
    }

    private fun startSendThread(gen: Int, device: LanDevice, target: LocalSendTarget, payload: P2pPayload) {
        Thread({
            val cl: LocalSendClient
            val ourInfo: LocalSendDeviceInfo
            synchronized(lock) {
                if (gen != sendGen || !state.running || sendCancelled) return@Thread
                var id = identity
                if (id == null) {
                    id = LocalSendIdentity.loadOrCreate(identityDir)
                    identity = id
                }
                var c = client
                if (c == null) {
                    c = LocalSendClient(id)
                    client = c
                }
                cl = c
                ourInfo = localInfoLocked()
            }
            val fileId = UUID.randomUUID().toString()
            val checksum = if (store.isLanChecksum()) {
                runCatching { openPayload(payload)?.let { sha256OfStream(it) } }.getOrNull()
            } else {
                null
            }
            val meta = FileMeta(
                id = fileId,
                fileName = payload.name,
                size = payload.size,
                fileType = payload.mime,
                sha256 = checksum,
                preview = payload.preview,
            )
            val request = PrepareUploadRequest(
                info = ourInfo,
                files = mapOf(fileId to meta),
            )
            val onConnection: (HttpURLConnection) -> Unit = { connection ->
                synchronized(lock) {
                    if (gen == sendGen && state.running && !sendCancelled) {
                        activeConn = connection
                        state = state.copy(statusText = "等待对方接收…", statusTone = StatusTone.ACCENT)
                        emit(state)
                    } else {
                        quietly { connection.disconnect() }
                    }
                }
            }
            var activeSessionId: String? = null
            try {
                val prepared = cl.prepareUpload(target, request, null, onConnection)
                if (isSendCancelled(gen)) {
                    (prepared as? PrepareResult.Accepted)?.let { cancelPeerSession(cl, target, it.sessionId) }
                    return@Thread
                }
                when (prepared) {
                    is PrepareResult.Accepted -> {
                        val token = prepared.files[fileId]
                        if (token == null) {
                            cancelPeerSession(cl, target, prepared.sessionId)
                            finishSendError(gen, "对方未接收")
                            return@Thread
                        }
                        val sessionId = prepared.sessionId
                        activeSessionId = sessionId
                        val label = if (payload.isText) "文字" else payload.name
                        synchronized(lock) {
                            if (gen != sendGen || !state.running) return@Thread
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
                            target = target,
                            sessionId = sessionId,
                            fileId = fileId,
                            token = token,
                            size = payload.size,
                            openStream = { openPayload(payload) },
                            onProgress = { sent -> onSendProgress(gen, sent, payload.size) },
                            isCancelled = { isSendCancelled(gen) },
                            onConnection = { connection ->
                                synchronized(lock) {
                                    if (gen == sendGen && state.running) activeConn = connection
                                }
                            },
                        )
                        if (isSendCancelled(gen)) {
                            cancelPeerSession(cl, target, sessionId)
                            return@Thread
                        }
                        when (result) {
                            UploadResult.Done -> finishSendSuccess(gen, payload, inline = false)
                            UploadResult.Cancelled -> cancelPeerSession(cl, target, sessionId)
                            is UploadResult.Failed -> {
                                val message = if (result.code == 422) "对方校验失败" else uploadErrorMessage(result.code)
                                finishSendError(gen, message)
                                cancelPeerSession(cl, target, sessionId)
                            }
                        }
                    }

                    PrepareResult.NoContent -> finishSendSuccess(gen, payload, inline = true)
                    is PrepareResult.PinRequired -> finishSendError(gen, "对方需要 PIN 码")
                    is PrepareResult.Failed -> finishSendError(gen, prepareErrorMessage(prepared.code))
                }
            } catch (e: Exception) {
                if (isSendCancelled(gen)) return@Thread
                Logs.w(TAG, "send failed: ${e.javaClass.simpleName}: ${e.message}")
                activeSessionId?.let { sid -> cancelPeerSession(cl, target, sid) }
                finishSendError(gen, "连接失败")
            }
        }, "tietie-p2p-send").apply { isDaemon = true }.start()
    }

    private fun cancelPeerSession(client: LocalSendClient, target: LocalSendTarget, sessionId: String) {
        executor.execute { quietly { client.cancel(target, sessionId) } }
    }

    private fun isSendCancelled(gen: Int): Boolean {
        if (sendCancelled) return true
        synchronized(lock) { return gen != sendGen || !state.running }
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

    private fun finishSendSuccess(gen: Int, payload: P2pPayload, inline: Boolean) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (gen != sendGen || sendCancelled || !state.running) return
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
        // Resume peer polling so the next transfer can pick another device.
        resumeDiscoveryAfterSend(rediscover = false)
    }

    private fun finishSendError(gen: Int, message: String) {
        synchronized(lock) {
            if (gen != sendGen || sendCancelled || !state.running) return
            activeConn = null
            connectedAddress = null
            groupOwnerAddress = null
            resetSpeedLocked()
            state = state.copy(
                running = false,
                discovering = tabActive && foreground && state.role == LanRole.SEND,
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
        removeSenderGroup {
            resumeDiscoveryAfterSend(rediscover = true)
        }
    }

    private fun resumeDiscoveryAfterSend(rediscover: Boolean) {
        if (!synchronized(lock) { tabActive && foreground && state.role == LanRole.SEND }) return
        synchronized(lock) {
            state = state.copy(discovering = true)
            emptyPeersSince = 0L
        }
        if (rediscover) {
            val mgr = p2pManager
            val ch = p2pChannel
            if (mgr != null && ch != null) {
                Logs.i(TAG, "resume discovery after send")
                discoverPeers(mgr, ch)
            }
        }
        mainHandler.removeCallbacks(pollPeersRunnable)
        mainHandler.post(pollPeersRunnable)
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

    // ------------------------------------------------------------------ server callbacks

    private fun localInfoLocked(): LocalSendDeviceInfo {
        return LocalSendDeviceInfo(
            alias = alias.ifBlank { "Android" },
            version = io.github.youzixstar.tietie.lansend.LS_PROTOCOL_VERSION,
            deviceModel = runCatching { Build.MODEL?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() },
            deviceType = "mobile",
            fingerprint = identity?.fingerprint ?: "",
            port = PORT,
            protocol = "http",
            download = false,
            announce = null,
        )
    }

    private val serverListener = object : LocalSendServerListener {
        override fun localInfo(): LocalSendDeviceInfo = synchronized(lock) { localInfoLocked() }

        override fun isReceiving(): Boolean = synchronized(lock) {
            state.role == LanRole.RECEIVE && state.running
        }

        override fun onDeviceRegistered(ip: String, info: LocalSendDeviceInfo) {
            // Direct P2P link: the sender is the only peer; nothing to announce.
        }

        override fun onMessageReceived(
            ip: String,
            info: LocalSendDeviceInfo,
            text: String,
            files: List<FileMeta>,
        ): Boolean {
            synchronized(lock) {
                if (!(state.role == LanRole.RECEIVE && state.running)) return false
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
                if (!(state.role == LanRole.RECEIVE && state.running)) return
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
