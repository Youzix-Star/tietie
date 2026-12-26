package io.github.youzixstar.tietie.hotspot

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import io.github.youzixstar.tietie.HotspotRole
import io.github.youzixstar.tietie.HotspotUiState
import io.github.youzixstar.tietie.Logs
import io.github.youzixstar.tietie.StatusTone
import io.github.youzixstar.tietie.quietly
import io.github.youzixstar.tietie.protocol.TransferEnvelope
import io.github.youzixstar.tietie.protocol.TransferEnvelope.HotspotSecurity
import io.github.youzixstar.tietie.webshare.WebTransferManager
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Hosts a system local-only hotspot (no mobile data used) and pairs it with the
 * web-share HTTP server, then hands the SSID/password/port to a tapping peer over
 * an NFC hotspot-invite envelope. The peer joins via [WifiNetworkSpecifier] and
 * opens the host's browser transfer page.
 */
class HotspotTransferManager(
    context: Context,
    private val webManager: WebTransferManager,
    private val emitCallback: (HotspotUiState) -> Unit,
) {
    private companion object {
        const val TAG = "HOTSPOT"
        const val JOIN_TIMEOUT_MS = 60_000L
        const val PROBE_RETRY_MS = 1_500L
        const val MAX_PROBE_ATTEMPTS = 12
        // WebShareServer binds PREFERRED_PORT (8080) with up to 24 attempts.
        const val HOTSPOT_PORT_START = 8080
        const val HOTSPOT_PORT_COUNT = 24
    }

    private val appContext = context.applicationContext
    private val wifiManager = appContext.getSystemService(WifiManager::class.java)
    private val connectivityManager = appContext.getSystemService(ConnectivityManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "tietie-hotspot-io").apply { isDaemon = true }
    }

    private val lock = Any()
    private var state = HotspotUiState()
    private var tabActive = false
    private var hostGen = 0
    private var hostSession26: HostSession26? = null
    private var webStartedByHotspot = false
    private var publishedPort = 0

    private var joinSession: JoinSession29? = null
    private var joinGen = 0

    // ------------------------------------------------------------------ state helpers

    private fun emit(next: HotspotUiState) {
        state = next
        emitCallback(next)
    }

    private fun update(block: (HotspotUiState) -> HotspotUiState) {
        synchronized(lock) {
            emit(block(state))
        }
    }

    // ------------------------------------------------------------------ lifecycle / role

    fun setRole(role: HotspotRole) {
        val current = state.role
        if (current == role) return
        stopSessionsInternal(clearInvite = true)
        synchronized(lock) {
            emit(HotspotUiState(role = role))
        }
    }

    fun setTabActive(active: Boolean) {
        val changed = synchronized(lock) {
            val prev = tabActive
            tabActive = active
            prev != active
        }
        if (!active) {
            stopSessionsInternal(clearInvite = true)
            webManager.setHotspotListener(null)
            webManager.setHotspotKeepAlive(false)
        } else if (changed) {
            Logs.i(TAG, "hotspot page became active role=${state.role}")
        }
    }

    fun onResume() {
        // Sessions intentionally survive transient pauses (permission / Wi-Fi dialogs).
    }

    fun onPause() {
        // Keep hotspot + HTTP server alive while peer connects or while screen briefly turns off.
    }

    fun stop() {
        stopSessionsInternal(clearInvite = true)
        webManager.setHotspotListener(null)
        webManager.stopServerForHotspot()
    }

    fun notifyWifiDisabled() {
        update {
            it.copy(
                hostActive = false,
                hostStarting = false,
                statusText = "请先打开系统 Wi-Fi（本地热点不消耗移动流量）",
                statusTone = StatusTone.DANGER,
            )
        }
    }

    fun permissionDenied() {
        update {
            it.copy(
                hostActive = false,
                hostStarting = false,
                statusText = "需要附近设备 / 定位权限才能开启本地热点",
                statusTone = StatusTone.DANGER,
            )
        }
    }

    // ------------------------------------------------------------------ host side

    fun isHostRunning(): Boolean = synchronized(lock) { state.hostActive }

    /** Toggles hosting. Caller must ensure hotspot runtime permissions and Wi-Fi are ready. */
    fun toggleHost() {
        if (state.hostActive) {
            stopHost()
        } else {
            startHost()
        }
    }

    fun stopHost() {
        hostGen++
        stopSessionsInternal(clearInvite = true)
        webManager.setHotspotListener(null)
        webManager.setHotspotKeepAlive(false)
        webStartedByHotspot = false
        synchronized(lock) {
            emit(HotspotUiState(role = HotspotRole.HOST, statusText = "已停止本地热点", statusTone = StatusTone.NEUTRAL))
        }
    }

    fun startHost() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            update {
                it.copy(
                    hostActive = false,
                    hostStarting = false,
                    statusText = "开热点需要 Android 8.0 及以上系统",
                    statusTone = StatusTone.DANGER,
                )
            }
            return
        }
        if (!hasHotspotHostPermission()) {
            permissionDenied()
            return
        }
        stopJoinInternal()
        val gen = ++hostGen
        stopHostSessionOnly()
        publishedPort = 0
        webStartedByHotspot = false
        update {
            it.copy(
                role = HotspotRole.HOST,
                hostActive = true,
                hostStarting = true,
                peerTapped = false,
                ssid = "",
                passphrase = "",
                securityLabel = "",
                url = "",
                statusText = "正在开启本地热点…",
                statusTone = StatusTone.ACCENT,
            )
        }
        try {
            val session = HostSession26(gen)
            hostSession26 = session
            session.start()
        } catch (e: SecurityException) {
            Logs.w(TAG, "startLocalOnlyHotspot SecurityException", e)
            failHostStart(gen, "缺少开启热点权限，请授权后重试")
        } catch (e: IllegalStateException) {
            Logs.w(TAG, "startLocalOnlyHotspot IllegalStateException", e)
            failHostStart(gen, "无法开启热点，请开启 Wi-Fi 与系统定位开关后重试")
        } catch (e: RuntimeException) {
            Logs.e(TAG, "startLocalOnlyHotspot failed", e)
            failHostStart(gen, "开启热点失败，请稍后重试")
        }
    }

    private fun hasHotspotHostPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun failHostStart(gen: Int, message: String) {
        if (gen != hostGen) return
        stopHostSessionOnly()
        webManager.setHotspotListener(null)
        webManager.setHotspotKeepAlive(false)
        if (webStartedByHotspot) {
            webStartedByHotspot = false
            webManager.stopServerForHotspot()
        }
        synchronized(lock) {
            emit(state.copy(hostActive = false, hostStarting = false, statusText = message, statusTone = StatusTone.DANGER))
        }
    }

    private fun handleHotspotStopped(gen: Int, message: String, tone: StatusTone) {
        if (gen != hostGen) return
        stopHostSessionOnly()
        HotspotInviteHolder.setInvite(null)
        publishedPort = 0
        webManager.setHotspotListener(null)
        webManager.setHotspotKeepAlive(false)
        if (webStartedByHotspot) {
            webStartedByHotspot = false
            webManager.stopServerForHotspot()
        }
        synchronized(lock) {
            emit(state.copy(hostActive = false, hostStarting = false, statusText = message, statusTone = tone))
        }
    }

    private fun stopHostSessionOnly() {
        val session = synchronized(lock) {
            val s = hostSession26
            hostSession26 = null
            s
        }
        session?.stop()
    }

    private fun stopSessionsInternal(clearInvite: Boolean) {
        hostGen++
        stopHostSessionOnly()
        if (clearInvite) HotspotInviteHolder.setInvite(null)
        publishedPort = 0
        stopJoinInternal()
        if (webStartedByHotspot) {
            webStartedByHotspot = false
            webManager.stopServerForHotspot()
        } else {
            webManager.setHotspotKeepAlive(false)
        }
    }

    private fun onWebStateForHotspot(gen: Int, web: io.github.youzixstar.tietie.WebUiState) {
        mainHandler.post {
            if (gen != hostGen || !state.hostActive) return@post
            val session = synchronized(lock) { hostSession26 } ?: return@post
            val creds = session.credentials ?: return@post
            if (web.running && web.port > 0 && web.urls.isNotEmpty()) {
                if (publishedPort == web.port && HotspotInviteHolder.currentInvite != null) return@post
                publishedPort = web.port
                val primaryUrl = web.urls.firstOrNull().orEmpty()
                val ipHint = primaryUrl.substringAfter("://", "").substringBefore(":")
                val security = when (creds.security) {
                    HotspotSecurity.OPEN -> HotspotSecurity.OPEN
                    HotspotSecurity.WPA3 -> HotspotSecurity.WPA3
                    else -> HotspotSecurity.WPA2
                }
                val invite = TransferEnvelope.Payload.HotspotInvite(
                    ssid = creds.ssid,
                    passphrase = creds.passphrase,
                    security = security,
                    port = web.port,
                    hostName = web.localAlias,
                    hostIpHint = ipHint,
                )
                HotspotInviteHolder.setInvite(invite) {
                    mainHandler.post {
                        if (gen == hostGen && state.hostActive) {
                            update { s -> s.copy(peerTapped = true, statusText = "对方已获取热点信息，等待连入…") }
                        }
                    }
                }
                Logs.i(TAG, "hotspot invite ready ssid='${creds.ssid}' port=${web.port} urls=${web.urls}")
                update {
                    it.copy(
                        hostStarting = false,
                        peerTapped = false,
                        statusText = "热点已就绪，等对方贴一下手机",
                        statusTone = StatusTone.ACCENT,
                    )
                }
            } else if (!web.running && web.statusText.isNotEmpty() &&
                web.statusText != "正在开启…" && !web.statusText.startsWith("已停止")
            ) {
                handleHotspotStopped(gen, "网页服务未就绪：${web.statusText}", StatusTone.DANGER)
            }
        }
    }

    private inner class HostSession26(private val gen: Int) {
        var reservation: WifiManager.LocalOnlyHotspotReservation? = null
            private set

        var credentials: ApCredentials? = null
            private set

        @RequiresApi(Build.VERSION_CODES.O)
        @SuppressLint("MissingPermission") // Explicitly guarded by hasHotspotHostPermission() and MainActivity checks.
        fun start() {
            val cb = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                mainHandler.post {
                    if (gen != hostGen) {
                        quietly { res.close() }
                        return@post
                    }
                    reservation = res
                    val parsed = readCredentials(res)
                    credentials = parsed
                    Logs.i(TAG, "hotspot started gen=$gen ssid='${parsed.ssid}' security=${parsed.security}")
                    update {
                        it.copy(
                            ssid = parsed.ssid,
                            passphrase = parsed.passphrase,
                            securityLabel = securityLabelOf(parsed.security),
                            statusText = "热点已开启，正在启动网页服务…",
                            statusTone = StatusTone.ACCENT,
                        )
                    }
                    // Keep HTTP server alive while peer joins/downloads and across brief pauses.
                    webStartedByHotspot = !webManager.isServerRunning()
                    webManager.setHotspotListener { web -> onWebStateForHotspot(gen, web) }
                    webManager.setHotspotKeepAlive(true)
                    webManager.startForHotspot()
                }
            }

            override fun onStopped() {
                mainHandler.post {
                    Logs.i(TAG, "hotspot onStopped gen=$gen currentGen=$hostGen")
                    handleHotspotStopped(gen, "本地热点已关闭", StatusTone.NEUTRAL)
                }
            }

            override fun onFailed(reason: Int) {
                mainHandler.post {
                    Logs.w(TAG, "hotspot onFailed gen=$gen reason=$reason")
                    failHostStart(gen, hotspotFailureReason(reason))
                }
            }
        }

            if (!hasHotspotHostPermission()) {
                throw SecurityException("hotspot permission not granted")
            }
            wifiManager?.startLocalOnlyHotspot(cb, mainHandler)
                ?: throw IllegalStateException("wifi manager unavailable")
        }

        fun stop() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val res = reservation
            reservation = null
            if (res != null) quietly { res.close() }
        }

        @RequiresApi(Build.VERSION_CODES.O)
        private fun readCredentials(res: WifiManager.LocalOnlyHotspotReservation): ApCredentials {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val config = res.softApConfiguration
                val ssid = if (Build.VERSION.SDK_INT >= 33) {
                    config.wifiSsid?.bytes?.let { String(it, Charsets.UTF_8) }.orEmpty()
                } else {
                    @Suppress("DEPRECATION")
                    unquote(config.ssid.orEmpty())
                }
                val psk = config.passphrase.orEmpty()
                val secType = config.securityType
                val security = when (secType) {
                    android.net.wifi.SoftApConfiguration.SECURITY_TYPE_OPEN -> HotspotSecurity.OPEN
                    android.net.wifi.SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> HotspotSecurity.WPA3
                    // WPA3 transition mode also accepts WPA2 clients reliably.
                    else -> if (psk.length >= 8) HotspotSecurity.WPA2 else HotspotSecurity.OPEN
                }
                return ApCredentials(ssid, psk, security)
            } else {
                @Suppress("DEPRECATION")
                val cfg = res.wifiConfiguration
                val ssid = unquote(cfg?.SSID.orEmpty())
                val psk = unquote(cfg?.preSharedKey.orEmpty())
                val security = if (psk.length >= 8) HotspotSecurity.WPA2 else HotspotSecurity.OPEN
                return ApCredentials(ssid, psk, security)
            }
        }

        private fun unquote(value: String): String {
            val v = value.trim()
            return if (v.length >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
                v.substring(1, v.length - 1)
            } else {
                v
            }
        }

        private fun hotspotFailureReason(reason: Int): String = when (reason) {
            WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL -> "无可用热点信道，请重试（码 $reason）"
            WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE -> "热点模式冲突，请关闭冲突的 Wi-Fi 功能后重试（码 $reason）"
            WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED -> "系统策略禁止开启本地热点（码 $reason）"
            else -> "开启本地热点失败（码 $reason），请重试"
        }
    }

    private data class ApCredentials(
        val ssid: String,
        val passphrase: String,
        val security: HotspotSecurity,
    )

    private fun securityLabelOf(security: HotspotSecurity): String = when (security) {
        HotspotSecurity.OPEN -> "开放"
        HotspotSecurity.WPA2 -> "WPA2"
        HotspotSecurity.WPA3 -> "WPA3"
    }

    // ------------------------------------------------------------------ join side

    fun startJoinFromNfc() {
        update {
            it.copy(
                role = HotspotRole.JOIN,
                joining = true,
                connected = false,
                url = "",
                statusText = "贴到对方手机背面…",
                statusTone = StatusTone.ACCENT,
            )
        }
    }

    fun markTapFailed(reason: String) {
        update {
            it.copy(
                joining = false,
                statusText = reason,
                statusTone = StatusTone.DANGER,
            )
        }
    }

    fun cancelJoin() {
        stopJoinInternal()
        update {
            it.copy(
                joining = false,
                connected = false,
                statusText = "已取消连接",
                statusTone = StatusTone.NEUTRAL,
            )
        }
    }

    private fun stopJoinInternal() {
        joinGen++
        val session = synchronized(lock) {
            val s = joinSession
            joinSession = null
            s
        }
        session?.close()
    }

    /** Handles a QR scanned on the join page (Wi-Fi QR or web URL). */
    fun joinFromQr(raw: String) {
        when (val parsed = parseHotspotQr(raw)) {
            is HotspotQrPayload.Wifi -> joinScannedWifi(parsed.credential)
            is HotspotQrPayload.Url -> openScannedUrl(parsed.url)
            is HotspotQrPayload.Invalid -> markTapFailed(parsed.reason)
        }
    }

    private fun joinScannedWifi(cred: WifiQrCredential) {
        if (cred.ssid.isEmpty()) {
            markTapFailed("二维码里没有 Wi-Fi 名称")
            return
        }
        Logs.i(TAG, "joinFromQr ssid='${cred.ssid}' security=${cred.security}")
        stopJoinInternal()
        val gen = ++joinGen
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            update {
                it.copy(
                    role = HotspotRole.JOIN,
                    joining = false,
                    connected = false,
                    manualOnly = true,
                    ssid = cred.ssid,
                    passphrase = cred.passphrase,
                    securityLabel = securityLabelOf(cred.security),
                    url = "",
                    pendingInvite = null,
                    statusText = "已扫码识别热点，当前系统需手动在 Wi-Fi 设置里连接",
                    statusTone = StatusTone.NEUTRAL,
                )
            }
            openWifiSettings()
            return
        }
        val cm = connectivityManager
        if (cm == null) {
            markTapFailed("网络服务不可用")
            return
        }
        update {
            it.copy(
                role = HotspotRole.JOIN,
                joining = true,
                connected = false,
                manualOnly = false,
                ssid = cred.ssid,
                passphrase = cred.passphrase,
                securityLabel = securityLabelOf(cred.security),
                url = "",
                pendingInvite = null,
                statusText = "已扫码识别热点，正在请求连接…",
                statusTone = StatusTone.ACCENT,
            )
        }
        try {
            val session = JoinSession29(
                gen = gen,
                cm = cm,
                ssid = cred.ssid,
                passphrase = cred.passphrase,
                security = cred.security,
                hidden = cred.hidden,
                port = 0,
                hostIpHint = "",
            )
            joinSession = session
            session.start()
        } catch (e: SecurityException) {
            Logs.w(TAG, "requestNetwork SecurityException", e)
            markTapFailed("系统拒绝自动连接热点，请检查网络权限")
        } catch (e: RuntimeException) {
            Logs.e(TAG, "requestNetwork failed", e)
            markTapFailed("发起热点连接失败，请重试")
        }
    }

    private fun openScannedUrl(url: String) {
        if (state.connected) {
            update {
                it.copy(
                    url = url,
                    statusText = "已识别网页地址，正在打开浏览器…",
                    statusTone = StatusTone.ACCENT,
                )
            }
        } else {
            update {
                it.copy(
                    statusText = "已打开网页地址；若无法访问，请先扫「扫码连热点」二维码",
                    statusTone = StatusTone.NEUTRAL,
                )
            }
        }
        openBrowser(url)
    }

    /** Joins a hotspot received over NFC. Must be called on main thread. */
    fun join(invite: TransferEnvelope.Payload.HotspotInvite) {
        if (invite.ssid.isEmpty() || invite.port !in 1..65535) {
            markTapFailed("对方的热点邀请无效")
            return
        }
        stopJoinInternal()
        val gen = ++joinGen
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            // Android 8/9 cannot join programmatically via WifiNetworkSpecifier: show manual credentials.
            update {
                it.copy(
                    role = HotspotRole.JOIN,
                    joining = false,
                    connected = false,
                    manualOnly = true,
                    ssid = invite.ssid,
                    passphrase = invite.passphrase,
                    securityLabel = securityLabelOf(invite.security),
                    url = "",
                    statusText = "当前系统需手动在 Wi-Fi 设置里连接下方热点",
                    statusTone = StatusTone.NEUTRAL,
                )
            }
            openWifiSettings()
            return
        }
        val cm = connectivityManager
        if (cm == null) {
            markTapFailed("网络服务不可用")
            return
        }
        update {
            it.copy(
                role = HotspotRole.JOIN,
                joining = true,
                connected = false,
                manualOnly = false,
                ssid = invite.ssid,
                passphrase = invite.passphrase,
                securityLabel = securityLabelOf(invite.security),
                url = "",
                pendingInvite = null,
                statusText = "已拿到热点信息，正在请求连接…",
                statusTone = StatusTone.ACCENT,
            )
        }
        try {
            val session = JoinSession29(
                gen = gen,
                cm = cm,
                ssid = invite.ssid,
                passphrase = invite.passphrase,
                security = invite.security,
                hidden = false,
                port = invite.port,
                hostIpHint = invite.hostIpHint,
            )
            joinSession = session
            session.start()
        } catch (e: SecurityException) {
            Logs.w(TAG, "requestNetwork SecurityException", e)
            markTapFailed("系统拒绝自动连接热点，请检查网络权限")
        } catch (e: RuntimeException) {
            Logs.e(TAG, "requestNetwork failed", e)
            markTapFailed("发起热点连接失败，请重试")
        }
    }

    // ------------------------------------------------------------------ pending invite from normal NFC tab

    fun presentPendingInvite(invite: TransferEnvelope.Payload.HotspotInvite) {
        update { it.copy(pendingInvite = invite) }
    }

    fun dismissPendingInvite() {
        update { it.copy(pendingInvite = null) }
    }

    fun acceptPendingInvite() {
        val invite = state.pendingInvite ?: return
        update { it.copy(pendingInvite = null, role = HotspotRole.JOIN) }
        join(invite)
    }

    // ------------------------------------------------------------------ url opening & wifi settings

    fun openJoinedUrl() {
        val url = state.url
        if (url.isEmpty()) return
        openBrowser(url)
    }

    private fun openBrowser(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, url.toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Logs.w(TAG, "no browser found for $url", e)
            update { it.copy(statusText = "没有可用浏览器，请复制链接手动打开", statusTone = StatusTone.NEUTRAL) }
        } catch (e: RuntimeException) {
            // Background start restrictions if user pressed Home; URL + manual button remain available.
            Logs.w(TAG, "cannot open browser right now: ${e.message}")
        }
    }

    fun openWifiSettings() {
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_WIFI)
            } else {
                Intent(Settings.ACTION_WIFI_SETTINGS)
            }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            quietly { appContext.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    private inner class JoinSession29(
        private val gen: Int,
        private val cm: ConnectivityManager,
        private val ssid: String,
        private val passphrase: String,
        private val security: HotspotSecurity,
        private val hidden: Boolean,
        private val port: Int,
        private val hostIpHint: String,
    ) {
        private var network: Network? = null
        @Volatile
        private var gatewayIp: String = ""

        @Volatile
        private var probeRunning = false

        private var probeAttempts = 0

        private val timeoutRunnable = Runnable {
            if (gen != joinGen || state.url.isNotEmpty()) return@Runnable
            Logs.w(TAG, "join timeout gen=$gen ssid='$ssid'")
            stopJoinInternal()
            update { it.copy(joining = false, connected = false, statusText = "连接热点超时，请靠近后重试", statusTone = StatusTone.DANGER) }
        }

        private val probeRetryRunnable = Runnable {
            if (gen != joinGen || state.url.isNotEmpty()) return@Runnable
            scheduleProbeIfReady()
        }

        private val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) {
                if (gen != joinGen) return
                network = n
                Logs.i(TAG, "join onAvailable ssid='$ssid'")
                update { it.copy(statusText = "热点已连上，正在查找网页服务…", statusTone = StatusTone.ACCENT) }
                scheduleProbeIfReady()
            }

            override fun onLinkPropertiesChanged(n: Network, linkProperties: LinkProperties) {
                if (gen != joinGen) return
                val gateway = extractGatewayIpv4(linkProperties)
                if (!gateway.isNullOrEmpty()) {
                    gatewayIp = gateway
                    scheduleProbeIfReady()
                }
            }

            override fun onLost(n: Network) {
                if (gen != joinGen || network !== n) return
                network = null
                mainHandler.removeCallbacks(timeoutRunnable)
                mainHandler.removeCallbacks(probeRetryRunnable)
                update {
                    it.copy(
                        joining = false,
                        connected = false,
                        statusText = "已离开对方热点，可点「去贴」或「扫一扫」重新连接",
                        statusTone = StatusTone.NEUTRAL,
                    )
                }
            }

            override fun onUnavailable() {
                if (gen != joinGen) return
                mainHandler.removeCallbacks(timeoutRunnable)
                mainHandler.removeCallbacks(probeRetryRunnable)
                update { it.copy(joining = false, connected = false, statusText = "未能连上热点，请靠近对方重试", statusTone = StatusTone.DANGER) }
            }
        }

        @RequiresApi(Build.VERSION_CODES.Q)
        fun start() {
            val builder = WifiNetworkSpecifier.Builder()
                .setSsid(ssid)
                .setIsHiddenSsid(hidden)
            when (security) {
                HotspotSecurity.WPA2 -> builder.setWpa2Passphrase(passphrase)
                HotspotSecurity.WPA3 -> builder.setWpa3Passphrase(passphrase)
                HotspotSecurity.OPEN -> Unit
            }
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .setNetworkSpecifier(builder.build())
                .build()
            cm.requestNetwork(request, callback, mainHandler)
            mainHandler.postDelayed(timeoutRunnable, JOIN_TIMEOUT_MS)
        }

        fun close() {
            mainHandler.removeCallbacks(timeoutRunnable)
            mainHandler.removeCallbacks(probeRetryRunnable)
            try {
                cm.unregisterNetworkCallback(callback)
            } catch (_: IllegalArgumentException) {
                // Callback was never registered or already unregistered.
            }
        }

        private fun scheduleProbeIfReady() {
            if (probeRunning || state.url.isNotEmpty()) return
            if (gatewayIp.isEmpty() && hostIpHint.isEmpty()) {
                // Link properties may not have arrived yet; onLinkPropertiesChanged will retry.
                return
            }
            val targetNetwork = network ?: return
            mainHandler.removeCallbacks(probeRetryRunnable)
            probeRunning = true
            ioExecutor.execute {
                val url = findHotspotUrl(targetNetwork)
                mainHandler.post {
                    probeRunning = false
                    if (gen != joinGen) return@post
                    if (url != null) {
                        mainHandler.removeCallbacks(timeoutRunnable)
                        mainHandler.removeCallbacks(probeRetryRunnable)
                        Logs.i(TAG, "hotspot probe succeeded at $url")
                        update {
                            it.copy(
                                joining = false,
                                connected = true,
                                url = url,
                                statusText = "已连入热点并找到对方网页",
                                statusTone = StatusTone.ACCENT,
                            )
                        }
                        openBrowser(url)
                    } else if (state.url.isEmpty()) {
                        probeAttempts++
                        if (probeAttempts <= MAX_PROBE_ATTEMPTS) {
                            update {
                                if (it.url.isEmpty()) {
                                    it.copy(
                                        statusText = "已连上热点，正在查找对方网页服务…",
                                        statusTone = StatusTone.ACCENT,
                                    )
                                } else {
                                    it
                                }
                            }
                            mainHandler.postDelayed(probeRetryRunnable, PROBE_RETRY_MS)
                        } else {
                            update {
                                if (it.url.isEmpty()) {
                                    it.copy(
                                        statusText = "已连上热点但还没找到网页服务，可点下方按钮重试或稍等",
                                        statusTone = StatusTone.ACCENT,
                                    )
                                } else {
                                    it
                                }
                            }
                        }
                    }
                }
            }
        }

        private fun findHotspotUrl(targetNetwork: Network): String? {
            val hosts = LinkedHashSet<String>()
            if (gatewayIp.isNotEmpty()) hosts.add(gatewayIp)
            if (hostIpHint.isNotEmpty()) hosts.add(hostIpHint)
            if (hosts.isEmpty()) return null
            if (port > 0) {
                for (host in hosts) {
                    if (gen != joinGen) return null
                    if (probeHttp(targetNetwork, host, port)) return "http://$host:$port/"
                }
                return null
            }
            // Port unknown (scanned Wi-Fi QR): host web server binds 8080..8103.
            val ports = (HOTSPOT_PORT_START until HOTSPOT_PORT_START + HOTSPOT_PORT_COUNT).toList()
            val found = AtomicReference<String?>(null)
            val latch = CountDownLatch(hosts.size * ports.size)
            for (host in hosts) {
                for (p in ports) {
                    ioExecutor.execute {
                        try {
                            if (found.get() == null &&
                                probeHttp(
                                    targetNetwork,
                                    host,
                                    p,
                                    connectTimeoutMs = 450,
                                    readTimeoutMs = 900,
                                )
                            ) {
                                found.compareAndSet(null, "http://$host:$p/")
                            }
                        } finally {
                            latch.countDown()
                        }
                    }
                }
            }
            latch.await(5, TimeUnit.SECONDS)
            return found.get()
        }

        private fun probeHttp(
            targetNetwork: Network,
            host: String,
            port: Int,
            connectTimeoutMs: Int = 2000,
            readTimeoutMs: Int = 2500,
        ): Boolean {
            val url = "http://$host:$port/api/state"
            var conn: HttpURLConnection? = null
            return try {
                conn = targetNetwork.openConnection(URL(url)) as HttpURLConnection
                conn.connectTimeout = connectTimeoutMs
                conn.readTimeout = readTimeoutMs
                conn.useCaches = false
                conn.setRequestProperty("Connection", "close")
                val code = conn.responseCode
                quietly { conn.inputStream?.close() }
                code == HttpURLConnection.HTTP_OK
            } catch (e: Exception) {
                Logs.d(TAG, "probe failed $url: ${e.javaClass.simpleName}: ${e.message}")
                false
            } finally {
                quietly { conn?.disconnect() }
            }
        }

        private fun extractGatewayIpv4(linkProperties: LinkProperties): String? {
            for (route in linkProperties.routes) {
                val gw = route.gateway as? Inet4Address ?: continue
                if (route.isDefaultRoute) {
                    val addr = gw.hostAddress?.substringBefore('%')?.trim().orEmpty()
                    if (addr.isNotEmpty()) return addr
                }
            }
            // Fallback: any IPv4 gateway route (some ROMs omit default route on no-internet APs).
            for (route in linkProperties.routes) {
                val gw = route.gateway as? Inet4Address ?: continue
                val addr = gw.hostAddress?.substringBefore('%')?.trim().orEmpty()
                if (addr.isNotEmpty()) return addr
            }
            return null
        }

        fun retryOpen() {
            val existing = state.url
            if (existing.isNotEmpty()) {
                openBrowser(existing)
            } else {
                probeAttempts = 0
                scheduleProbeIfReady()
            }
        }
    }

    fun retryJoinProbeOrOpen() {
        val session = synchronized(lock) { joinSession }
        if (session != null) session.retryOpen() else if (state.url.isNotEmpty()) openJoinedUrl()
    }

}
