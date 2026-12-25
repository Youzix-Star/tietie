package io.github.youzixstar.tietie.huaweishare

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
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
import io.github.youzixstar.tietie.lansend.formatLanSpeed
import java.io.File
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private class HsSendJob(
    val isText: Boolean,
    val name: String,
    val size: Long,
    val textBytes: ByteArray?,
    val uri: String?,
)

/**
 * Product-side manager for the clean-room Huawei Share compatible protocol.
 * It owns the identity, UDP discovery on 5684, the TCP receive listener on
 * 5684, one outgoing transfer and the receive loop. Lifecycle mirrors
 * [io.github.youzixstar.tietie.lansend.LanTransferManager]: runtime lives
 * while the tab is focused and the activity is resumed.
 */
class HuaweiShareTransferManager(
    private val context: Context,
    private val store: Store,
    private val emit: (LanUiState) -> Unit,
) {
    private companion object {
        const val TAG = "HSHARE"
        const val PORT = HsDiscovery.PORT
        const val PROBE_INTERVAL_MS = 2500L
        const val RATE_SAMPLE_MS = 200L
        const val STALE_DEVICE_MS = 30_000L
    }

    private val lock = Any()
    private var state = LanUiState()
    private var identity: HuaweiShareIdentity? = null
    private var udp: MulticastSocket? = null
    private var tcpListener: HsListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var runtimeStarted = false
    @Volatile
    private var runtimeAlive = false
    private var runtimeGen = 0
    private var tabActive = false
    private var foreground = true
    private var alias: String = defaultAlias()
    private var nics: List<HsNic> = emptyList()

    private var udpThread: Thread? = null
    private var acceptThread: Thread? = null
    private var probeFuture: ScheduledFuture<*>? = null

    // Outgoing transfer
    private var sendGen = 0
    private var activeSender: HuaweiShareSender? = null
    private var sendStartedAt = 0L
    private var lastSendEmit = 0L

    // Incoming transfer
    private var recvGen = 0
    @Volatile
    private var receiverBusy = false
    private var activeReceiverChannel: HsChannel? = null
    private var recvStartedAt = 0L
    private var lastRecvEmit = 0L

    // Speed candlestick sampling (one direction runs at a time)
    private val speedRecorder = SpeedCandleRecorder()
    private var rateSampleAt = 0L
    private var rateSampleBytes = 0L

    private val deviceMap = LinkedHashMap<String, LanDevice>()
    private val deviceSeen = HashMap<String, Long>()

    private val stagingDir = File(context.cacheDir, "huaweishare_incoming")
    private val mainHandler = Handler(Looper.getMainLooper())

    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "tietie-huaweishare").apply { isDaemon = true }
    }
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "tietie-huaweishare-timer").apply { isDaemon = true }
    }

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
        deviceSeen.clear()
        receiverBusy = false
        activeReceiverChannel = null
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
            statusText = "正在准备华为分享…",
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
        var socket: MulticastSocket? = null
        var listener: HsListener? = null
        var lockObj: WifiManager.MulticastLock? = null
        try {
            val dir = File(context.filesDir, "huaweishare")
            val id = HuaweiShareIdentity.loadOrCreate(File(dir, "identity.pem"))
            val currentNics = HsDiscovery.currentNics()
            synchronized(lock) {
                if (gen != runtimeGen || !runtimeStarted) return
                identity = id
                nics = currentNics
            }

            val mcast = try {
                val s = MulticastSocket(null as SocketAddress?)
                s.reuseAddress = true
                s.bind(InetSocketAddress(PORT))
                s.timeToLive = 1
                s.broadcast = true
                s.soTimeout = 500
                s
            } catch (e: Exception) {
                throw HsException("无法监听 UDP $PORT：${e.message ?: "端口被占用"}")
            }
            socket = mcast
            val groupAddress = runCatching { InetAddress.getByName(HsDiscovery.MULTICAST) }.getOrNull()
            if (groupAddress != null) {
                runCatching {
                    val all = NetworkInterface.getNetworkInterfaces()
                    for (ni in Collections.list(all)) {
                        try {
                            if (!ni.isUp || ni.isLoopback || !ni.supportsMulticast()) continue
                            val hasV4 = Collections.list(ni.inetAddresses).any { it is java.net.Inet4Address }
                            if (!hasV4) continue
                            mcast.joinGroup(InetSocketAddress(groupAddress, PORT), ni)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            val listenerInstance = HsListener.bind("0.0.0.0", PORT)
            listener = listenerInstance

            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            lockObj = try {
                wifi?.createMulticastLock("tietie-huaweishare")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (_: Exception) {
                null
            }

            var accepted = false
            synchronized(lock) {
                if (gen == runtimeGen && runtimeStarted) {
                    udp = mcast
                    tcpListener = listenerInstance
                    multicastLock = lockObj
                    runtimeAlive = true
                    state = state.copy(
                        localAlias = alias,
                        discovering = true,
                        statusText = when {
                            state.running && state.role == LanRole.RECEIVE -> state.statusText
                            state.role == LanRole.RECEIVE -> "点击下方按钮开始接收"
                            deviceMap.isEmpty() -> "正在搜索附近设备…"
                            else -> state.statusText
                        },
                        statusTone = if (state.role == LanRole.RECEIVE && !state.running) {
                            StatusTone.NEUTRAL
                        } else {
                            state.statusTone
                        },
                    )
                    emit(state)
                    accepted = true
                }
            }
            if (!accepted) {
                runCatching { mcast.close() }
                runCatching { listenerInstance.close() }
                runCatching { lockObj?.let { if (it.isHeld) it.release() } }
                return
            }

            val reader = Thread({ udpLoop(mcast, gen) }, "tietie-hshare-udp").apply { isDaemon = true }
            val acceptor = Thread({ acceptLoop(listenerInstance, gen) }, "tietie-hshare-tcp").apply { isDaemon = true }
            synchronized(lock) {
                if (gen == runtimeGen && runtimeStarted) {
                    udpThread = reader
                    acceptThread = acceptor
                } else {
                    runCatching { mcast.close() }
                    runCatching { listenerInstance.close() }
                    return
                }
            }
            reader.start()
            acceptor.start()

            val future = scheduler.scheduleWithFixedDelay(
                { runCatching { broadcastTick(gen) } },
                0L,
                PROBE_INTERVAL_MS,
                TimeUnit.MILLISECONDS,
            )
            synchronized(lock) {
                if (gen == runtimeGen && runtimeStarted) probeFuture = future else future.cancel(false)
            }
            Logs.i(
                TAG,
                "runtime ready gen=$gen udpPort=$PORT tcpPort=${listenerInstance.port} " +
                    "nics=${currentNics.size} identity=${id.deviceHash.take(8)} alias=$alias",
            )
        } catch (e: Exception) {
            Logs.e(TAG, "start runtime failed", e)
            runCatching { socket?.close() }
            runCatching { listener?.close() }
            runCatching { lockObj?.let { if (it.isHeld) it.release() } }
            synchronized(lock) {
                if (gen == runtimeGen && runtimeStarted) {
                    runtimeStarted = false
                    runtimeAlive = false
                    state = state.copy(
                        running = false,
                        discovering = false,
                        statusText = e.message ?: "华为分享启动失败",
                        statusTone = StatusTone.DANGER,
                    )
                    emit(state)
                }
            }
        }
    }

    private fun stopRuntime() {
        var socket: MulticastSocket? = null
        var listener: HsListener? = null
        var lockObj: WifiManager.MulticastLock? = null
        var channel: HsChannel? = null
        var sender: HuaweiShareSender? = null
        synchronized(lock) {
            if (!runtimeStarted) return
            runtimeStarted = false
            runtimeAlive = false
            runtimeGen++
            probeFuture?.cancel(false)
            probeFuture = null
            socket = udp
            udp = null
            listener = tcpListener
            tcpListener = null
            lockObj = multicastLock
            multicastLock = null
            udpThread = null
            acceptThread = null
            sendGen++
            sender = activeSender
            activeSender = null
            recvGen++
            channel = activeReceiverChannel
            activeReceiverChannel = null
            receiverBusy = false
            identity = null
            resetSpeedLocked()
            deviceMap.clear()
            deviceSeen.clear()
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
        runCatching { sender?.cancel() }
        runCatching { channel?.close() }
        runCatching { socket?.close() }
        runCatching { listener?.close() }
        runCatching { lockObj?.let { if (it.isHeld) it.release() } }
    }

    // ------------------------------------------------------------------ UDP discovery

    private fun udpLoop(socket: MulticastSocket, gen: Int) {
        val buffer = ByteArray(65536)
        while (true) {
            synchronized(lock) {
                if (gen != runtimeGen || !runtimeStarted || !runtimeAlive) return
            }
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                return
            }
            val host = packet.address?.hostAddress ?: continue
            if (host.contains(':')) continue
            val data = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
            runCatching { handleUdpPacket(socket, gen, data, packet.address, host, packet.port) }
        }
    }

    private fun handleUdpPacket(
        socket: MulticastSocket,
        gen: Int,
        data: ByteArray,
        from: InetAddress,
        host: String,
        fromPort: Int,
    ) {
        if (!HsDiscovery.isDiscoveryPacket(data)) return
        var currentNics = synchronized(lock) {
            if (gen != runtimeGen || !runtimeStarted) return
            nics
        }
        if (currentNics.isEmpty()) {
            currentNics = HsDiscovery.currentNics()
            synchronized(lock) { if (gen == runtimeGen) nics = currentNics }
        }
        val beacon = HsDiscovery.parseBeaconOrNull(data, host, currentNics) ?: return
        if (beacon.confirmable) {
            sendUdp(socket, HsDiscovery.ack(beacon.messageId), from, fromPort)
        }
        val first = data[0].toInt() and 0xFF
        val messageType = (first ushr 4) and 3
        if (messageType == 1) {
            // Probe from another searching device: answer only when we are an
            // armed receiver, advertising ourselves as available.
            val reply = synchronized(lock) {
                if (gen != runtimeGen || !runtimeStarted || state.role != LanRole.RECEIVE || !state.running) {
                    null
                } else {
                    val id = identity
                    if (id == null) null else {
                        val localIp = currentNics.firstOrNull { it.contains(host) }?.ip
                            ?: currentNics.firstOrNull()?.ip
                            ?: "0.0.0.0"
                        HsDiscovery.buildBeacon(localIp, PORT, id.nodeId, alias, discovering = false)
                    }
                }
            }
            if (reply != null) sendUdp(socket, reply, from, fromPort)
            return
        }
        val peer = beacon.peer
        if (!peer.accepts) return
        if (peer.id.isNotEmpty()) {
            val own = synchronized(lock) { identity?.nodeId }
            if (own != null && peer.id == own) return
        }
        val now = System.currentTimeMillis()
        val key = peer.id.ifEmpty { "${peer.host}:${peer.port}" }
        val model = when (peer.kind) {
            "phone" -> "华为手机"
            "tablet" -> "华为平板"
            "computer" -> "电脑"
            else -> "鸿蒙设备"
        }
        val device = LanDevice(
            id = key,
            alias = peer.name.ifBlank { "华为设备" },
            model = model,
            deviceType = peer.kind,
            ip = peer.host,
            port = peer.port,
            protocol = "huawei",
            fingerprint = peer.id,
        )
        synchronized(lock) {
            if (gen != runtimeGen || !runtimeStarted) return
            val old = deviceMap[key]
            deviceSeen[key] = now
            if (old == device) return
            deviceMap[key] = device
            if (old != null) {
                // Keep ordering stable on updates.
                val rebuilt = LinkedHashMap<String, LanDevice>()
                for ((k, v) in deviceMap) rebuilt[k] = v
                deviceMap.clear()
                deviceMap.putAll(rebuilt)
            }
            val devices = deviceMap.values.toList()
            state = state.copy(
                devices = devices,
                statusText = if (!state.running && state.role == LanRole.SEND) {
                    "发现 ${devices.size} 台设备"
                } else {
                    state.statusText
                },
                statusTone = if (!state.running && state.role == LanRole.SEND) {
                    StatusTone.ACCENT
                } else {
                    state.statusTone
                },
            )
            emit(state)
        }
    }

    private fun sendUdp(socket: MulticastSocket, data: ByteArray, address: InetAddress, port: Int) {
        runCatching {
            val packet = DatagramPacket(data, data.size, address, port)
            synchronized(socket) { socket.send(packet) }
        }
    }

    private fun broadcastTick(gen: Int) {
        val socket: MulticastSocket
        val id: HuaweiShareIdentity
        val role: LanRole
        val running: Boolean
        val name: String
        synchronized(lock) {
            if (gen != runtimeGen || !runtimeStarted || !runtimeAlive) return
            socket = udp ?: return
            id = identity ?: return
            role = state.role
            running = state.running
            name = alias
        }
        val wantProbe = role == LanRole.SEND
        val wantAdvertise = role == LanRole.RECEIVE && running
        if (wantProbe || wantAdvertise) {
            val currentNics = HsDiscovery.currentNics()
            if (currentNics.isNotEmpty()) {
                synchronized(lock) { if (gen == runtimeGen) nics = currentNics }
            }
            val targets = currentNics.ifEmpty { synchronized(lock) { nics } }
            val group = runCatching { InetAddress.getByName(HsDiscovery.MULTICAST) }.getOrNull()
            for (nic in targets) {
                val payload = HsDiscovery.buildBeacon(
                    localIp = nic.ip,
                    port = PORT,
                    identity = id.nodeId,
                    name = name,
                    discovering = wantProbe,
                )
                val ni = if (nic.interfaceName.isNotEmpty()) {
                    runCatching { NetworkInterface.getByName(nic.interfaceName) }.getOrNull()
                } else {
                    null
                }
                val broadcast = runCatching { InetAddress.getByName(nic.broadcast()) }.getOrNull()
                synchronized(socket) {
                    if (ni != null) runCatching { socket.networkInterface = ni }
                    if (group != null) {
                        runCatching { socket.send(DatagramPacket(payload, payload.size, group, PORT)) }
                    }
                    if (broadcast != null) {
                        runCatching { socket.send(DatagramPacket(payload, payload.size, broadcast, PORT)) }
                    }
                }
            }
        }
        cleanupStaleDevices(gen)
    }

    private fun cleanupStaleDevices(gen: Int) {
        val cutoff = System.currentTimeMillis() - STALE_DEVICE_MS
        synchronized(lock) {
            if (gen != runtimeGen || !runtimeStarted || state.running) return
            val stale = deviceSeen.filterValues { it < cutoff }.keys
            if (stale.isEmpty()) return
            var changed = false
            for (key in stale) {
                deviceSeen.remove(key)
                if (deviceMap.remove(key) != null) changed = true
            }
            if (!changed) return
            val devices = deviceMap.values.toList()
            val selected = state.selectedId?.takeIf { id -> devices.any { it.id == id } }
            state = state.copy(devices = devices, selectedId = selected)
            emit(state)
        }
    }

    // ------------------------------------------------------------------ actions

    fun setRole(role: LanRole) {
        synchronized(lock) {
            if (state.running || state.role == role) return
            resetSpeedLocked()
            state = state.copy(
                role = role,
                statusText = when {
                    role == LanRole.RECEIVE -> "点击下方按钮开始接收"
                    deviceMap.isNotEmpty() -> "发现 ${deviceMap.size} 台设备"
                    runtimeAlive -> "正在搜索附近设备…"
                    else -> state.statusText
                },
                statusTone = if (role == LanRole.SEND && deviceMap.isNotEmpty()) StatusTone.ACCENT else StatusTone.NEUTRAL,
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
            state = state.copy(
                selectedId = id,
                statusText = "",
                statusTone = StatusTone.NEUTRAL,
            )
            emit(state)
        }
    }

    fun refresh() {
        var start = false
        var gen = 0
        var runnable = false
        synchronized(lock) {
            if (!runtimeStarted && tabActive && foreground) {
                start = true
            } else if (runtimeStarted && runtimeAlive) {
                gen = runtimeGen
                runnable = true
            }
        }
        if (start) reconcile()
        if (runnable) executor.execute { runCatching { broadcastTick(gen) } }
    }

    fun permissionDenied() {
        synchronized(lock) {
            if (state.running) return
            state = state.copy(
                statusText = "需要本地网络权限",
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

    private fun toggleReceive() {
        var chan: HsChannel? = null
        synchronized(lock) {
            if (state.running) {
                recvGen++
                chan = activeReceiverChannel
                activeReceiverChannel = null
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
            } else {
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
            }
            emit(state)
        }
        runCatching { chan?.close() }
    }

    private fun toggleSend() {
        var sender: HuaweiShareSender? = null
        val cancelling = synchronized(lock) {
            if (state.running) {
                sendGen++
                sender = activeSender
                activeSender = null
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
            runCatching { sender?.cancel() }
            return
        }
        startSend()
    }

    private fun prepareJob(): HsSendJob {
        if (store.getOutboxMode() == OutboxMode.FILE) {
            val file = store.getOutgoingFile() ?: throw HsException("先选择文件")
            if (file.totalSize <= 0L) throw HsException("文件为空")
            val name = file.name.ifBlank { "file" }
            return HsSendJob(
                isText = false,
                name = name,
                size = file.totalSize,
                textBytes = null,
                uri = file.uri,
            )
        }
        val text = store.getOutbox()
        if (text.isEmpty()) throw HsException("先输入文字")
        val bytes = text.toByteArray(Charsets.UTF_8)
        return HsSendJob(
            isText = true,
            name = "文字.txt",
            size = bytes.size.toLong(),
            textBytes = bytes,
            uri = null,
        )
    }

    private fun startSend() {
        var target: LanDevice? = null
        synchronized(lock) {
            if (state.running || state.role != LanRole.SEND) return
            if (!runtimeStarted || identity == null || !runtimeAlive) {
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
            target = selected
        }
        val job = try {
            prepareJob()
        } catch (e: HsException) {
            synchronized(lock) {
                state = state.copy(statusText = e.message ?: "准备失败", statusTone = StatusTone.DANGER)
                emit(state)
            }
            return
        }
        val dest = target ?: return
        var gen = 0
        synchronized(lock) {
            if (state.running) return
            gen = ++sendGen
            sendStartedAt = 0L
            lastSendEmit = 0L
            resetSpeedLocked()
            state = state.copy(
                running = true,
                statusText = "正在准备文件…",
                statusTone = StatusTone.ACCENT,
                peerName = dest.alias,
                transferName = if (job.isText) "文字" else job.name,
                transferBytes = 0L,
                transferTotal = job.size,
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
        executor.execute { runSend(gen, dest, job) }
    }

    private fun runSend(gen: Int, target: LanDevice, job: HsSendJob) {
        val tmpDir = File(context.cacheDir, "huaweishare_outgoing").apply { mkdirs() }
        var tempFile: File? = null
        try {
            val id = synchronized(lock) {
                if (gen != sendGen || !runtimeStarted) return
                identity
            } ?: return
            val file = File(tmpDir, "send-${gen}-${System.nanoTime()}.bin")
            tempFile = file
            if (job.isText) {
                file.writeBytes(job.textBytes ?: ByteArray(0))
            } else {
                val uri = Uri.parse(job.uri)
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw HsException("无法读取文件")
                input.use { ins ->
                    file.outputStream().use { out -> ins.copyTo(out) }
                }
                if (file.length() <= 0L) throw HsException("文件为空")
            }
            val actualSize = file.length()
            val safeName = job.name.ifBlank { "file" }
            val outgoing = HsOutgoingFile(1, safeName, safeName, actualSize, file)
            val sender = HuaweiShareSender(
                identity = id,
                displayName = alias,
                peerIp = target.ip,
                peerPort = target.port,
                files = listOf(outgoing),
                log = { msg -> Logs.d(TAG, msg) },
                onStatus = { text ->
                    synchronized(lock) {
                        if (gen == sendGen && state.running) {
                            state = state.copy(statusText = text, statusTone = StatusTone.ACCENT)
                            emit(state)
                        }
                    }
                },
                onProgress = { sent, total -> onSendProgress(gen, sent, total) },
            )
            var cancelledBeforeStart = false
            synchronized(lock) {
                if (gen != sendGen || !state.running) {
                    cancelledBeforeStart = true
                } else {
                    activeSender = sender
                    sendStartedAt = SystemClock.elapsedRealtime()
                }
            }
            if (cancelledBeforeStart) {
                sender.cancel()
                return
            }
            sender.send()
            finishSendSuccess(gen, job, actualSize)
        } catch (e: Exception) {
            if (isSendCancelled(gen)) return
            Logs.w(TAG, "send failed: ${e.message}")
            finishSendError(gen, e.message ?: "发送失败")
        } finally {
            synchronized(lock) {
                if (gen == sendGen) {
                    activeSender = null
                    sendStartedAt = 0L
                }
            }
            runCatching { tempFile?.delete() }
        }
    }

    private fun isSendCancelled(gen: Int): Boolean = synchronized(lock) {
        gen != sendGen || !runtimeStarted
    }

    private fun onSendProgress(gen: Int, sent: Long, total: Long) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (gen != sendGen || !state.running) return
            if (sendStartedAt == 0L) return
            if (sent < total && now - lastSendEmit < 100L) return
            lastSendEmit = now
            val elapsed = (now - sendStartedAt).coerceAtLeast(1L)
            val speed = sent / 1024f / (elapsed / 1000f)
            state = state.copy(
                transferBytes = sent,
                transferTotal = total,
                progress = if (total > 0) (sent.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 1f,
                elapsedMs = elapsed,
                speedKbPerSec = speed,
                progressText = "${formatBytes(sent)} / ${formatBytes(total)} · ${formatLanSpeed(speed)}",
                speedCandles = sampleSpeedLocked(now, sent, force = sent >= total),
            )
            emit(state)
        }
    }

    private fun finishSendSuccess(gen: Int, job: HsSendJob, total: Long) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (gen != sendGen) return
            activeSender = null
            val elapsed = (now - sendStartedAt).coerceAtLeast(1L)
            val speed = total / 1024f / (elapsed / 1000f)
            val label = if (job.isText) "文字" else job.name
            state = state.copy(
                running = false,
                statusText = if (job.isText) "已发送文字" else "已发送「${job.name}」",
                statusTone = StatusTone.ACCENT,
                transferName = label,
                transferBytes = total,
                transferTotal = total,
                progress = 1f,
                elapsedMs = elapsed,
                speedKbPerSec = speed,
                progressText = "${formatElapsed(elapsed)} · ${formatLanSpeed(speed)}",
                filesDone = 1,
                filesTotal = 1,
                pinRequired = false,
                pinError = false,
                speedCandles = sampleSpeedLocked(now, total, force = true),
            )
            emit(state)
        }
    }

    private fun finishSendError(gen: Int, message: String) {
        synchronized(lock) {
            if (gen != sendGen) return
            activeSender = null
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

    // ------------------------------------------------------------------ TCP receive

    private fun acceptLoop(listener: HsListener, gen: Int) {
        while (true) {
            synchronized(lock) {
                if (gen != runtimeGen || !runtimeStarted || !runtimeAlive) return
            }
            val chan = listener.tryAccept()
            if (chan == null) {
                Thread.sleep(5)
                continue
            }
            val canAccept = synchronized(lock) {
                runtimeStarted && gen == runtimeGen && state.role == LanRole.RECEIVE &&
                    state.running && !receiverBusy
            }
            if (!canAccept) {
                runCatching { chan.close() }
                continue
            }
            val accepted = synchronized(lock) {
                if (runtimeStarted && gen == runtimeGen && state.role == LanRole.RECEIVE &&
                    state.running && !receiverBusy
                ) {
                    receiverBusy = true
                    activeReceiverChannel = chan
                    true
                } else {
                    false
                }
            }
            if (!accepted) {
                runCatching { chan.close() }
                continue
            }
            executor.execute { receiveSession(chan, gen) }
        }
    }

    private fun receiveSession(chan: HsChannel, gen: Int) {
        val id = synchronized(lock) {
            if (gen != runtimeGen || !runtimeStarted) null else identity
        }
        if (id == null) {
            runCatching { chan.close() }
            synchronized(lock) { receiverBusy = false }
            return
        }
        val startedAt = SystemClock.elapsedRealtime()
        var savedCount = 0
        var clipCount = 0
        val sessionGen: Int
        synchronized(lock) {
            sessionGen = ++recvGen
            recvStartedAt = startedAt
            lastRecvEmit = 0L
            receiverBusy = true
            activeReceiverChannel = chan
            resetSpeedLocked()
            state = state.copy(
                statusText = "正在接收…",
                statusTone = StatusTone.ACCENT,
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
        try {
            runCatching {
                if (stagingDir.exists()) stagingDir.listFiles()?.forEach { it.deleteRecursively() } else stagingDir.mkdirs()
            }
            val callbacks = HsReceiveCallbacks(
                onStatus = { text ->
                    synchronized(lock) {
                        if (gen == runtimeGen && sessionGen == recvGen && state.running) {
                            state = state.copy(statusText = text, statusTone = StatusTone.ACCENT)
                            emit(state)
                        }
                    }
                },
                onProgress = { received, total ->
                    val now = SystemClock.elapsedRealtime()
                    synchronized(lock) {
                        if (gen == runtimeGen && sessionGen == recvGen && state.running) {
                            val elapsed = (now - recvStartedAt).coerceAtLeast(1L)
                            val speed = received / 1024f / (elapsed / 1000f)
                            state = state.copy(
                                transferBytes = received,
                                transferTotal = total,
                                progress = if (total > 0) (received.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f,
                                elapsedMs = elapsed,
                                speedKbPerSec = speed,
                                progressText = "${formatBytes(received)} / ${formatBytes(total)} · ${formatLanSpeed(speed)}",
                                speedCandles = sampleSpeedLocked(now, received),
                            )
                            emit(state)
                        }
                    }
                },
                onFileSaved = { file ->
                    val entry = store.receiveLanFile(file, file.name)
                    if (entry != null) {
                        savedCount++
                        Logs.i(TAG, "received file '${entry.fileName}' ${entry.fileSize}B")
                        synchronized(lock) {
                            if (gen == runtimeGen && sessionGen == recvGen && state.running) {
                                state = state.copy(
                                    transferName = entry.fileName,
                                    filesDone = savedCount + clipCount,
                                    filesTotal = maxOf(state.filesTotal, savedCount + clipCount),
                                    statusText = "已收到「${entry.fileName}」",
                                    statusTone = StatusTone.ACCENT,
                                )
                                emit(state)
                            }
                        }
                    } else {
                        Logs.w(TAG, "failed to move received file '${file.name}' into store")
                    }
                },
                onClipboardText = { text ->
                    val error = writeClipboard(text)
                    if (error == null) {
                        clipCount++
                        store.receiveLanText(text)
                        synchronized(lock) {
                            if (gen == runtimeGen && sessionGen == recvGen && state.running) {
                                state = state.copy(
                                    statusText = "已收到文字并复制到剪贴板",
                                    statusTone = StatusTone.ACCENT,
                                    filesDone = savedCount + clipCount,
                                    filesTotal = maxOf(state.filesTotal, savedCount + clipCount),
                                )
                                emit(state)
                            }
                        }
                    }
                    error
                },
                isCancelled = {
                    synchronized(lock) {
                        gen != runtimeGen || sessionGen != recvGen || !runtimeStarted || !state.running
                    }
                },
            )
            val result = HuaweiShareReceiver.receive(
                channel = chan,
                identity = id,
                destination = stagingDir,
                displayName = alias,
                accept = true,
                timeoutMs = 30_000,
                callbacks = callbacks,
            )
            val now = SystemClock.elapsedRealtime()
            synchronized(lock) {
                if (gen == runtimeGen && sessionGen == recvGen && state.running) {
                    val elapsed = (now - recvStartedAt).coerceAtLeast(1L)
                    val clipInfo = result.clip
                    val status = when {
                        savedCount > 0 -> "已收到 $savedCount 个文件"
                        clipInfo != null && clipInfo.ok -> "已收到文字并复制到剪贴板"
                        clipInfo != null && clipInfo.skipped -> "已收到空文本，未改动剪贴板"
                        clipInfo != null -> clipInfo.reason
                        result.saved.isNotEmpty() -> "已收到 ${result.saved.size} 个文件"
                        else -> "接收完成"
                    }
                    val tone = if (clipInfo != null && !clipInfo.ok && !clipInfo.skipped && savedCount == 0) {
                        StatusTone.DANGER
                    } else {
                        StatusTone.ACCENT
                    }
                    val receivedItems = if (result.saved.isNotEmpty() && savedCount == 0) result.saved.size else savedCount + clipCount
                    val total = maxOf(state.transferTotal, result.bytes)
                    val speed = if (elapsed > 0L) result.bytes / 1024f / (elapsed / 1000f) else 0f
                    state = state.copy(
                        statusText = status,
                        statusTone = tone,
                        transferBytes = result.bytes,
                        transferTotal = total,
                        progress = 1f,
                        elapsedMs = elapsed,
                        speedKbPerSec = speed,
                        progressText = "${formatBytes(result.bytes)} · ${formatElapsed(elapsed)} · ${formatLanSpeed(speed)}",
                        filesDone = maxOf(state.filesDone, receivedItems),
                        filesTotal = maxOf(state.filesTotal, receivedItems),
                        speedCandles = sampleSpeedLocked(now, result.bytes, force = true),
                    )
                    emit(state)
                }
            }
        } catch (e: Exception) {
            Logs.w(TAG, "receive failed: ${e.message}")
            synchronized(lock) {
                if (gen == runtimeGen && sessionGen == recvGen && state.running) {
                    resetSpeedLocked()
                    state = state.copy(
                        statusText = e.message ?: "接收失败",
                        statusTone = StatusTone.DANGER,
                        progress = 0f,
                        progressText = "",
                        elapsedMs = 0L,
                        speedKbPerSec = 0f,
                        speedCandles = emptyList(),
                    )
                    emit(state)
                }
            }
        } finally {
            runCatching { chan.close() }
            synchronized(lock) {
                if (activeReceiverChannel === chan) activeReceiverChannel = null
                receiverBusy = false
            }
        }
    }

    private fun writeClipboard(text: String): String? {
        if (Looper.myLooper() == Looper.getMainLooper()) return copyToClipboard(text)
        val result = AtomicReference<String?>("剪贴板响应超时")
        val latch = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            result.set(copyToClipboard(text))
            latch.countDown()
        }
        return try {
            if (!latch.await(2, TimeUnit.SECONDS)) "剪贴板响应超时" else result.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            "剪贴板写入被中断"
        }
    }

    private fun copyToClipboard(text: String): String? {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return "剪贴板服务不可用"
        return try {
            manager.setPrimaryClip(ClipData.newPlainText("NekoShare", text))
            null
        } catch (e: Exception) {
            e.message ?: "写入剪贴板失败"
        }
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
