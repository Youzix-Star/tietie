package io.github.youzixstar.tietie.mutualshare

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.WpsInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import io.github.youzixstar.tietie.quietly
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal data class MtaP2pGroup(
    val ssid: String,
    val psk: String,
    val freq: Int,
    val ownerAddress: String,
    val bssid: String,
)

/**
 * Creates an autonomous Wi-Fi Direct group (GO) that a peer phone can join
 * after receiving the P2pInfo credentials over BLE.
 */
internal class MtaP2pHost(
    private val context: Context,
    private val log: (String) -> Unit = {},
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    @Volatile
    private var active = false

    @SuppressLint("MissingPermission")
    fun createGroup(onReady: (MtaP2pGroup) -> Unit, onError: (String) -> Unit) {
        try {
            val mgr = context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
            if (mgr == null) {
                onError("这台设备不支持 Wi-Fi Direct")
                return
            }
            val ch = mgr.initialize(context.applicationContext, Looper.getMainLooper(), null)
            if (ch == null) {
                onError("无法初始化 Wi-Fi Direct")
                return
            }
            manager = mgr
            channel = ch
            active = true
            createGroupWithRetry(mgr, ch, onReady, onError, retried = false)
        } catch (e: SecurityException) {
            onError("缺少附近 Wi-Fi 设备权限")
        } catch (e: Exception) {
            onError("建立热点失败：${e.message ?: "未知错误"}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun createGroupWithRetry(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        onReady: (MtaP2pGroup) -> Unit,
        onError: (String) -> Unit,
        retried: Boolean,
    ) {
        mgr.createGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                log("Wi-Fi Direct 建组成功，读取分组信息")
                pollGroup(onReady, onError, SystemClock.elapsedRealtime() + 15_000)
            }

            override fun onFailure(reason: Int) {
                if (!retried && active && (reason == WifiP2pManager.BUSY || reason == WifiP2pManager.ERROR)) {
                    log("建组失败（${reasonText(reason)}），清理旧分组后重试")
                    try {
                        mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                            override fun onSuccess() = retryLater()
                            override fun onFailure(r: Int) = retryLater()
                        })
                    } catch (_: Exception) {
                        retryLater()
                    }
                } else {
                    active = false
                    onError("建立热点失败：${reasonText(reason)}")
                }
            }

            private fun retryLater() {
                if (!active) return
                mainHandler.postDelayed({
                    if (active) createGroupWithRetry(mgr, ch, onReady, onError, retried = true)
                }, 600)
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun pollGroup(
        onReady: (MtaP2pGroup) -> Unit,
        onError: (String) -> Unit,
        deadline: Long,
    ) {
        if (!active) return
        val mgr = manager
        val ch = channel
        if (mgr == null || ch == null) return
        if (SystemClock.elapsedRealtime() > deadline) {
            active = false
            onError("建立热点超时")
            return
        }
        try {
            @Suppress("DEPRECATION")
            mgr.requestGroupInfo(ch) { group ->
                if (!active) return@requestGroupInfo
                if (group != null && !group.networkName.isNullOrEmpty()) {
                    val ssid = group.networkName.orEmpty()
                    val psk = runCatching { group.passphrase }.getOrNull().orEmpty()
                    val freq = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        runCatching { group.frequency }.getOrDefault(0)
                    } else {
                        0
                    }
                    val owner = runCatching { group.owner?.deviceAddress }.getOrNull().orEmpty()
                    val bssid = p2pInterfaceMac()
                    active = false
                    onReady(
                        MtaP2pGroup(
                            ssid = ssid,
                            psk = psk,
                            freq = if (freq > 0) freq else 2412,
                            ownerAddress = owner,
                            bssid = bssid,
                        ),
                    )
                } else {
                    mainHandler.postDelayed({ pollGroup(onReady, onError, deadline) }, 350)
                }
            }
        } catch (e: Exception) {
            log("requestGroupInfo 失败: ${e.message}")
            mainHandler.postDelayed({ pollGroup(onReady, onError, deadline) }, 350)
        }
    }

    private fun p2pInterfaceMac(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return ""
            while (interfaces.hasMoreElements()) {
                val ni = interfaces.nextElement()
                if (!ni.name.contains("p2p", ignoreCase = true)) continue
                val mac = ni.hardwareAddress ?: continue
                if (mac.size == 6) {
                    return mac.joinToString(":") { String.format(Locale.US, "%02x", it.toInt() and 0xFF) }
                }
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        active = false
        mainHandler.removeCallbacksAndMessages(null)
        val mgr = manager
        val ch = channel
        manager = null
        channel = null
        if (mgr != null && ch != null) {
            quietly { mgr.removeGroup(ch, null) }
        }
    }

    private fun reasonText(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "设备不支持 Wi-Fi Direct"
        WifiP2pManager.BUSY -> "系统忙，请稍后重试"
        WifiP2pManager.NO_SERVICE_REQUESTS -> "等待系统确认"
        else -> "系统错误（$reason）"
    }
}

internal class MtaP2pJoinResult(
    val gateway: String,
    val createSocket: (String, Int) -> Socket,
    val release: () -> Unit,
)

/**
 * Joins the sender phone's P2P group. Android 10+ first asks the framework
 * for the direct SSID via WifiNetworkSpecifier (works like joining a normal
 * hotspot and gives us a bound Network); if that fails it falls back to
 * WifiP2pManager with the address exchanged over BLE.
 */
internal class MtaP2pJoiner(
    private val context: Context,
    private val log: (String) -> Unit = {},
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var cancelled = false
    private var cleanup: (() -> Unit)? = null

    fun join(
        info: MtaP2pInfo,
        onReady: (MtaP2pJoinResult) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            joinWithSpecifier(info, onReady, onError, allowFallback = true)
        } else {
            joinWithP2p(info, onReady, onError)
        }
    }

    fun cancel() {
        cancelled = true
        mainHandler.removeCallbacksAndMessages(null)
        val c = cleanup
        cleanup = null
        quietly { c?.invoke() }
    }

    private fun finishError(onError: (String) -> Unit, message: String) {
        if (cancelled) return
        val c = cleanup
        cleanup = null
        quietly { c?.invoke() }
        onError(message)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private fun joinWithSpecifier(
        info: MtaP2pInfo,
        onReady: (MtaP2pJoinResult) -> Unit,
        onError: (String) -> Unit,
        allowFallback: Boolean,
    ) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            if (allowFallback) joinWithP2p(info, onReady, onError) else onError("无法访问网络服务")
            return
        }
        val handled = AtomicBoolean(false)
        var callbackRef: ConnectivityManager.NetworkCallback? = null
        var timeoutRunnable: Runnable? = null
        val unregister: () -> Unit = {
            callbackRef?.let { cb -> quietly { cm.unregisterNetworkCallback(cb) } }
            callbackRef = null
            timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        }
        cleanup = unregister

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (cancelled || !handled.compareAndSet(false, true)) return
                unregister()
                val gateway = gatewayOf(cm, network)
                log("已连接对方热点，网关 $gateway")
                cleanup = {
                    quietly { cm.unregisterNetworkCallback(this) }
                }
                onReady(
                    MtaP2pJoinResult(
                        gateway = gateway,
                        createSocket = { host, port ->
                            val raw = network.socketFactory.createSocket()
                            raw.connect(InetSocketAddress(host, port), 8000)
                            raw
                        },
                        release = {
                            quietly { cm.unregisterNetworkCallback(this) }
                        },
                    ),
                )
            }

            override fun onUnavailable() {
                if (cancelled || !handled.compareAndSet(false, true)) return
                unregister()
                cleanup = null
                log("WifiNetworkSpecifier 不可用，改用 Wi-Fi Direct 连接")
                if (allowFallback) {
                    joinWithP2p(info, onReady, onError)
                } else {
                    onError("无法连接对方热点")
                }
            }
        }
        callbackRef = callback

        try {
            val builder = WifiNetworkSpecifier.Builder().setSsid(info.ssid)
            if (info.psk.isNotEmpty()) builder.setWpa2Passphrase(info.psk)
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(builder.build())
                .build()
            timeoutRunnable = Runnable {
                if (!cancelled && handled.compareAndSet(false, true)) {
                    unregister()
                    cleanup = null
                    log("连接热点超时，改用 Wi-Fi Direct 连接")
                    if (allowFallback) joinWithP2p(info, onReady, onError) else onError("连接对方热点超时")
                }
            }
            mainHandler.postDelayed(timeoutRunnable, 60_000)
            cm.requestNetwork(request, callback, mainHandler)
            log("正在请求连接热点 ${info.ssid}")
        } catch (e: SecurityException) {
            unregister()
            cleanup = null
            finishError(onError, "缺少 Wi-Fi 连接权限")
        } catch (e: Exception) {
            unregister()
            cleanup = null
            log("WifiNetworkSpecifier 失败: ${e.message}")
            if (allowFallback) joinWithP2p(info, onReady, onError) else onError("连接热点失败：${e.message}")
        }
    }

    private fun gatewayOf(cm: ConnectivityManager, network: Network): String {
        return try {
            val lp = cm.getLinkProperties(network)
            val route = lp?.routes?.firstOrNull { it.isDefaultRoute && !it.gateway?.hostAddress.isNullOrEmpty() }
            route?.gateway?.hostAddress ?: "192.168.49.1"
        } catch (_: Exception) {
            "192.168.49.1"
        }
    }

    @SuppressLint("MissingPermission")
    private fun joinWithP2p(
        info: MtaP2pInfo,
        onReady: (MtaP2pJoinResult) -> Unit,
        onError: (String) -> Unit,
    ) {
        try {
            val mgr = context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
            if (mgr == null) {
                finishError(onError, "这台设备不支持 Wi-Fi Direct")
                return
            }
            val ch = mgr.initialize(context.applicationContext, Looper.getMainLooper(), null)
            if (ch == null) {
                finishError(onError, "无法初始化 Wi-Fi Direct")
                return
            }
            val handled = AtomicBoolean(false)
            val deadline = SystemClock.elapsedRealtime() + 45_000
            var connectAttempted = false
            var discoverStartedAt = 0L

            val release: () -> Unit = {
                quietly { mgr.removeGroup(ch, null) }
            }
            cleanup = release

            fun fail(message: String) {
                if (!handled.compareAndSet(false, true)) return
                mainHandler.removeCallbacksAndMessages(null)
                val c = cleanup
                cleanup = null
                quietly { c?.invoke() }
                if (!cancelled) onError(message)
            }

            fun pollConnection() {
                if (cancelled || SystemClock.elapsedRealtime() > deadline) {
                    if (cancelled) return
                    fail("连接对方热点超时")
                    return
                }
                try {
                    mgr.requestConnectionInfo(ch) { ci: WifiP2pInfo? ->
                        if (handled.get() || cancelled) return@requestConnectionInfo
                        if (ci != null && ci.groupFormed && !ci.isGroupOwner) {
                            if (!handled.compareAndSet(false, true)) return@requestConnectionInfo
                            mainHandler.removeCallbacksAndMessages(null)
                            val gateway = ci.groupOwnerAddress?.hostAddress ?: "192.168.49.1"
                            log("Wi-Fi Direct 已入组，网关 $gateway")
                            onReady(
                                MtaP2pJoinResult(
                                    gateway = gateway,
                                    createSocket = { host, port ->
                                        Socket().also { it.connect(InetSocketAddress(host, port), 8000) }
                                    },
                                    release = release,
                                ),
                            )
                        } else {
                            mainHandler.postDelayed({ pollConnection() }, 400)
                        }
                    }
                } catch (_: Exception) {
                    mainHandler.postDelayed({ pollConnection() }, 400)
                }
            }

            fun connectTo(address: String) {
                if (connectAttempted || cancelled || handled.get()) return
                connectAttempted = true
                log("Wi-Fi Direct connect $address")
                try {
                    val config = WifiP2pConfig().apply {
                        deviceAddress = address
                        wps.setup = WpsInfo.PBC
                        groupOwnerIntent = 0
                    }
                    mgr.connect(
                        ch,
                        config,
                        object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {
                                log("Wi-Fi Direct 连接请求已发送")
                                mainHandler.postDelayed({ pollConnection() }, 400)
                            }

                            override fun onFailure(reason: Int) {
                                connectAttempted = false
                                log("Wi-Fi Direct connect 失败 reason=$reason")
                                fail("连接对方热点失败（$reason）")
                            }
                        },
                    )
                } catch (e: Exception) {
                    fail("连接对方热点失败：${e.message}")
                }
            }

            fun matchPeer(peer: WifiP2pDevice): Boolean {
                val addr = peer.deviceAddress?.lowercase(Locale.US) ?: return false
                val target = info.mac.lowercase(Locale.US)
                if (target.isEmpty()) return false
                if (addr == target) return true
                // BSSID of a P2P group interface is the P2P device address + 2.
                val guess = bumpMac(target, 2)
                return guess != null && addr == guess
            }

            fun pollPeers() {
                if (cancelled || handled.get()) return
                val now = SystemClock.elapsedRealtime()
                if (now > deadline) {
                    fail("没有发现对方热点")
                    return
                }
                try {
                    mgr.requestPeers(ch) { peerList ->
                        if (cancelled || handled.get()) return@requestPeers
                        val peer = peerList?.deviceList?.firstOrNull { matchPeer(it) }
                        if (peer != null) {
                            connectTo(peer.deviceAddress)
                        } else if (now - discoverStartedAt > 8000 && !connectAttempted) {
                            // Some ROMs do not report the GO in peers; try the exchanged address directly.
                            connectTo(info.mac)
                        } else {
                            mainHandler.postDelayed({ pollPeers() }, 500)
                        }
                    }
                } catch (_: Exception) {
                    mainHandler.postDelayed({ pollPeers() }, 500)
                }
            }

            mainHandler.postDelayed({ fail("连接对方热点超时") }, 45_000)
            discoverStartedAt = SystemClock.elapsedRealtime()
            try {
                mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        mainHandler.postDelayed({ pollPeers() }, 500)
                    }

                    override fun onFailure(reason: Int) {
                        log("discoverPeers 失败 reason=$reason，直接尝试 connect")
                        mainHandler.postDelayed({ connectTo(info.mac) }, 200)
                    }
                })
            } catch (_: Exception) {
                mainHandler.postDelayed({ connectTo(info.mac) }, 200)
            }
        } catch (e: SecurityException) {
            finishError(onError, "缺少附近 Wi-Fi 设备权限")
        } catch (e: Exception) {
            finishError(onError, "连接热点失败：${e.message}")
        }
    }

    private fun bumpMac(mac: String, delta: Int): String? {
        val parts = mac.split(':')
        if (parts.size != 6) return null
        val bytes = IntArray(6) { parts[it].toIntOrNull(16) ?: return null }
        var value = 0L
        for (b in bytes) value = (value shl 8) or b.toLong()
        value = (value + delta) and 0xFFFFFFFFFFFFL
        return (5 downTo 0).joinToString(":") { i ->
            String.format(Locale.US, "%02x", (value ushr (i * 8)) and 0xFF)
        }
    }
}
