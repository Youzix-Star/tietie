package io.github.youzixstar.tietie

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.ComponentName
import android.app.role.RoleManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.cardemulation.CardEmulation
import android.nfc.tech.IsoDep
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.edit
import io.github.youzixstar.tietie.audio.AudioTransferManager
import io.github.youzixstar.tietie.hotspot.HotspotTransferManager
import io.github.youzixstar.tietie.light.LightTransferManager
import io.github.youzixstar.tietie.lansend.LanTransferManager
import io.github.youzixstar.tietie.mutualshare.MtaTransferManager
import io.github.youzixstar.tietie.p2p.P2pTransferManager
import io.github.youzixstar.tietie.webshare.WebTransferManager
import io.github.youzixstar.tietie.ui.HotspotActions
import io.github.youzixstar.tietie.ui.WebActions
import io.github.youzixstar.tietie.ui.LanActions
import io.github.youzixstar.tietie.ui.QrActions
import io.github.youzixstar.tietie.qrxfer.QrTransferManager
import io.github.youzixstar.tietie.protocol.Apdus
import io.github.youzixstar.tietie.protocol.FileEvent
import io.github.youzixstar.tietie.protocol.FileNames
import io.github.youzixstar.tietie.protocol.Initiator
import io.github.youzixstar.tietie.protocol.Protocol
import io.github.youzixstar.tietie.protocol.ProtocolException
import io.github.youzixstar.tietie.ui.TieTieApp
import io.github.youzixstar.tietie.ui.TieTieTheme
import io.github.youzixstar.tietie.ui.welcome.WelcomeScreen
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * TieTie's single screen: a Miuix OS4 glass interface plus the NFC reader flow.
 *
 * One phone taps "去贴" and enters NFC reader mode; the other stays passive
 * and answers through [NfcCardService] (HCE). Every tap exchanges one envelope
 * in each direction: text, or one 32 KiB chunk of a file plus progress
 * acknowledgements.
 */
class MainActivity : ComponentActivity() {

    private companion object {
        const val TAG = "APP"
    }

    private lateinit var store: Store
    private var nfcAdapter: NfcAdapter? = null
    private var initialOutboxText: String = ""

    /** Guards [readerActive] and [exchanging] across UI and NFC threads. */
    private val readerLock = Any()

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Delayed reader-mode teardown, cancelled when user starts/cancels immediately. */
    private var pendingReaderOff: Runnable? = null

    /** Show the system-setting guide at most once per failure kind per launch. */
    private val shownNfcHelp = HashSet<NfcIssue>()

    @Volatile
    private var readerActive = false

    @Volatile
    private var exchanging = false

    private var uiState by mutableStateOf(TieTieUiState())

    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refreshFromStore() }

    private val openDocument =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) handlePickedFile(uri)
        }

    private lateinit var audioManager: AudioTransferManager
    private var pendingAudioStart = false
    private lateinit var lightManager: LightTransferManager

    private val recordAudioPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!pendingAudioStart) return@registerForActivityResult
            pendingAudioStart = false
            if (granted) {
                audioManager.start()
            } else {
                audioManager.permissionDenied()
            }
        }

    private lateinit var qrManager: QrTransferManager
    private lateinit var qrActions: QrActions
    private var pendingQrStart = false

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!pendingQrStart) return@registerForActivityResult
            pendingQrStart = false
            if (granted) {
                qrManager.start()
            } else {
                qrManager.permissionDenied()
            }
        }

    private lateinit var lanManager: LanTransferManager
    private lateinit var lanActions: LanActions

    private lateinit var mtaManager: MtaTransferManager
    private lateinit var mtaActions: LanActions
    private var pendingMtaStart = false

    private lateinit var p2pManager: P2pTransferManager
    private lateinit var p2pActions: LanActions
    private var pendingP2pStart = false
    private var p2pTabActive = false

    private lateinit var webManager: WebTransferManager
    private lateinit var webActions: WebActions

    private lateinit var hotspotManager: HotspotTransferManager
    private lateinit var hotspotActions: HotspotActions
    private var readerHotspotJoin = false
    private var pendingHotspotHostStart = false

    private val mtaPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            val allGranted = grants.isNotEmpty() && grants.values.all { it }
            if (allGranted) {
                Logs.i(TAG, "MTA permissions granted")
                mtaManager.permissionGranted()
                if (pendingMtaStart) {
                    pendingMtaStart = false
                    mtaManager.toggle()
                }
            } else {
                pendingMtaStart = false
                Logs.i(TAG, "MTA permissions denied: $grants")
                mtaManager.permissionDenied()
            }
        }

    private fun requiredMtaPermissions(): Array<String> {
        val list = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list += Manifest.permission.BLUETOOTH_SCAN
            list += Manifest.permission.BLUETOOTH_CONNECT
            list += Manifest.permission.BLUETOOTH_ADVERTISE
            list += Manifest.permission.NEARBY_WIFI_DEVICES
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list += Manifest.permission.BLUETOOTH_SCAN
            list += Manifest.permission.BLUETOOTH_CONNECT
            list += Manifest.permission.BLUETOOTH_ADVERTISE
            list += Manifest.permission.ACCESS_FINE_LOCATION
            list += Manifest.permission.ACCESS_COARSE_LOCATION
        } else {
            list += Manifest.permission.ACCESS_FINE_LOCATION
            list += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 37) {
            list += Manifest.permission.ACCESS_LOCAL_NETWORK
        }
        return list.toTypedArray()
    }

    private fun hasMtaPermissions(): Boolean = requiredMtaPermissions().all { permission ->
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun onMtaTabActive(active: Boolean) {
        mtaManager.setTabActive(active)
        if (active && !hasMtaPermissions()) {
            Logs.i(TAG, "requesting MTA permissions on tab open")
            mtaPermissionLauncher.launch(requiredMtaPermissions())
        }
    }

    private fun onMtaToggle() {
        val mta = uiState.mta
        if (mta.running) {
            Logs.i(TAG, "user action: stop mta role=${mta.role}")
            mtaManager.toggle()
            return
        }
        if (hasMtaPermissions()) {
            Logs.i(TAG, "user action: start mta role=${mta.role}")
            mtaManager.toggle()
        } else {
            pendingMtaStart = true
            Logs.i(TAG, "requesting MTA permissions for toggle role=${mta.role}")
            mtaPermissionLauncher.launch(requiredMtaPermissions())
        }
    }

    private val p2pPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            val allGranted = grants.isNotEmpty() && grants.values.all { it }
            if (allGranted) {
                Logs.i(TAG, "P2P permissions granted tabActive=$p2pTabActive")
                if (p2pTabActive) {
                    p2pManager.setTabActive(true)
                    if (pendingP2pStart) {
                        pendingP2pStart = false
                        p2pManager.toggle()
                    }
                } else {
                    pendingP2pStart = false
                }
            } else {
                pendingP2pStart = false
                Logs.i(TAG, "P2P permissions denied: $grants")
                if (p2pTabActive) p2pManager.permissionDenied()
            }
        }

    private fun requiredP2pPermissions(): Array<String> {
        val list = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list += Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            list += Manifest.permission.ACCESS_FINE_LOCATION
            list += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 37) {
            list += Manifest.permission.ACCESS_LOCAL_NETWORK
        }
        return list.toTypedArray()
    }

    private fun hasP2pPermissions(): Boolean = requiredP2pPermissions().all { permission ->
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun onP2pTabActive(active: Boolean) {
        p2pTabActive = active
        if (!active) {
            p2pManager.setTabActive(false)
            return
        }
        if (hasP2pPermissions()) {
            p2pManager.setTabActive(true)
        } else {
            Logs.i(TAG, "requesting P2P permissions on tab open")
            p2pPermissionLauncher.launch(requiredP2pPermissions())
        }
    }

    private fun onP2pToggle() {
        val p2p = uiState.p2p
        if (p2p.running) {
            Logs.i(TAG, "user action: stop p2p role=${p2p.role}")
            p2pManager.toggle()
            return
        }
        if (hasP2pPermissions()) {
            Logs.i(TAG, "user action: start p2p role=${p2p.role}")
            p2pManager.setTabActive(true)
            p2pManager.toggle()
        } else {
            pendingP2pStart = true
            Logs.i(TAG, "requesting P2P permissions for toggle role=${p2p.role}")
            p2pPermissionLauncher.launch(requiredP2pPermissions())
        }
    }

    // Android 17 起局域网发现与连接需要运行时「本地网络」权限，旧系统隐式授予。
    private val localNetworkPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                Logs.i(TAG, "user action: start lan after LOCAL_NETWORK granted")
                lanManager.toggle()
            } else {
                Logs.i(TAG, "LOCAL_NETWORK permission denied")
                lanManager.permissionDenied()
            }
        }

    private val webLocalNetworkPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                Logs.i(TAG, "user action: start web after LOCAL_NETWORK granted")
                webManager.toggle()
            } else {
                Logs.i(TAG, "LOCAL_NETWORK permission denied for web")
                webManager.permissionDenied()
            }
        }

    private fun webStateRunning(): Boolean = uiState.web.running

    private fun hasLocalNetworkPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 37) return true
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_LOCAL_NETWORK,
        ) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("InlinedApi")
    private fun onWebToggle() {
        val web = uiState.web
        if (web.running) {
            Logs.i(TAG, "user action: stop web role=${web.role}")
            webManager.toggle()
            return
        }
        if (hasLocalNetworkPermission()) {
            Logs.i(TAG, "user action: start web role=${web.role}")
            webManager.toggle()
        } else {
            Logs.i(TAG, "requesting ACCESS_LOCAL_NETWORK permission for web")
            webLocalNetworkPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
    }

    @SuppressLint("InlinedApi")
    private fun onLanToggle() {
        val lan = uiState.lan
        if (lan.running) {
            Logs.i(TAG, "user action: stop lan role=${lan.role}")
            lanManager.toggle()
            return
        }
        if (hasLocalNetworkPermission()) {
            Logs.i(TAG, "user action: start lan role=${lan.role}")
            lanManager.toggle()
        } else {
            Logs.i(TAG, "requesting ACCESS_LOCAL_NETWORK permission for lan")
            localNetworkPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
    }

    private val hotspotHostPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            if (pendingHotspotHostStart && hasHotspotHostPermissions()) {
                pendingHotspotHostStart = false
                hotspotManager.startHost()
            } else {
                pendingHotspotHostStart = false
                hotspotManager.permissionDenied()
            }
        }

    @SuppressLint("InlinedApi")
    private fun requiredHotspotHostPermissions(): Array<String> {
        val list = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list += Manifest.permission.NEARBY_WIFI_DEVICES
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            list += Manifest.permission.ACCESS_FINE_LOCATION
            list += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 37) {
            list += Manifest.permission.ACCESS_LOCAL_NETWORK
        }
        return list.toTypedArray()
    }

    private fun hasHotspotHostPermissions(): Boolean = requiredHotspotHostPermissions().all { p ->
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
    }

    private fun onHotspotHostToggle() {
        if (hotspotManager.isHostRunning()) {
            hotspotManager.stopHost()
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            hotspotManager.startHost() // Emits the Android 8.0 requirement hint.
            return
        }
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        if (wm != null && !wm.isWifiEnabled) {
            hotspotManager.notifyWifiDisabled()
            hotspotManager.openWifiSettings()
            return
        }
        if (hasHotspotHostPermissions()) {
            hotspotManager.startHost()
        } else {
            pendingHotspotHostStart = true
            hotspotHostPermissionLauncher.launch(requiredHotspotHostPermissions())
        }
    }

    private fun onHotspotTapJoin() {
        val scanning: Boolean
        synchronized(readerLock) { scanning = readerActive }
        if (scanning) {
            cancelReading()
        } else {
            readerHotspotJoin = true
            hotspotManager.startJoinFromNfc()
            startReading(hotspotPurpose = true)
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Logs.installCrashHandler(File(filesDir, "logs"))
        logEnvironment("onCreate")
        store = Store.get(this)
        store.setTransferListener {
            mainHandler.post { refreshFromStore() }
        }
        audioManager = AudioTransferManager(this, store) { audioState ->
            postUi {
                uiState = uiState.copy(audio = audioState)
                keepScreenOn(audioState.running || uiState.web.running || uiState.qr.running || uiState.lan.running || uiState.mta.running || uiState.p2p.running || uiState.light.running || readerActive)
            }
        }
        lightManager = LightTransferManager(this, store) { lightState ->
            postUi {
                uiState = uiState.copy(light = lightState)
                keepScreenOn(lightState.running || uiState.audio.running || uiState.web.running || uiState.qr.running || uiState.lan.running || uiState.mta.running || uiState.p2p.running || readerActive)
            }
        }
        qrManager = QrTransferManager(this, store) { qrState ->
            postUi {
                uiState = uiState.copy(qr = qrState)
                keepScreenOn(qrState.running || uiState.audio.running || uiState.web.running || uiState.lan.running || uiState.mta.running || uiState.p2p.running || uiState.light.running || readerActive)
            }
        }
        qrActions = QrActions(
            onRoleChange = { role -> qrManager.setRole(role) },
            onToggle = { onQrToggle() },
            onFpsChange = { fps -> qrManager.setFps(fps) },
            onFrameBytesChange = { bytes -> qrManager.setFrameBytes(bytes) },
            onQrBytes = { bytes -> qrManager.onFrameBytes(bytes) },
            onDecoderStats = { captureFps, decodeFps ->
                qrManager.onDecoderStats(captureFps, decodeFps)
            },
            onSentFrames = { frames -> qrManager.onSentFrames(frames) },
            sendSession = { qrManager.currentSendSession() },
        )
        lanManager = LanTransferManager(this, store) { lanState ->
            postUi {
                uiState = uiState.copy(lan = lanState)
                keepScreenOn(lanState.running || uiState.audio.running || uiState.web.running || uiState.qr.running || uiState.mta.running || uiState.p2p.running || uiState.light.running || readerActive)
            }
        }
        lanActions = LanActions(
            onRoleChange = { role -> lanManager.setRole(role) },
            onToggle = { onLanToggle() },
            onSelectDevice = { id -> lanManager.selectDevice(id) },
            onRefresh = { lanManager.refresh() },
            onTabActive = { active -> lanManager.setTabActive(active) },
            onPinSubmit = { pin -> lanManager.submitPin(pin) },
            onPinDismiss = { lanManager.dismissPin() },
            onHttpsChange = { enabled -> lanManager.setHttps(enabled) },
            onChecksumChange = { enabled -> lanManager.setChecksum(enabled) },
            onToggleLinkShare = { lanManager.toggleLinkShare() },
            onDownloadSelected = { lanManager.downloadSelected() },
            onManualConnect = { raw -> lanManager.connectManual(raw) },
        )
        mtaManager = MtaTransferManager(this, store) { mtaState ->
            postUi {
                uiState = uiState.copy(mta = mtaState)
                keepScreenOn(
                    mtaState.running || uiState.audio.running || uiState.web.running ||
                        uiState.qr.running || uiState.lan.running || uiState.p2p.running || readerActive,
                )
            }
        }
        mtaActions = LanActions(
            onRoleChange = { role -> mtaManager.setRole(role) },
            onToggle = { onMtaToggle() },
            onSelectDevice = { id -> mtaManager.selectDevice(id) },
            onRefresh = { mtaManager.refresh() },
            onTabActive = { active -> onMtaTabActive(active) },
            onPinSubmit = { },
            onPinDismiss = { },
        )
        p2pManager = P2pTransferManager(this, store) { p2pState ->
            postUi {
                uiState = uiState.copy(p2p = p2pState)
                keepScreenOn(
                    p2pState.running || uiState.audio.running || uiState.qr.running ||
                        uiState.web.running || uiState.lan.running || uiState.mta.running || readerActive,
                )
            }
        }
        p2pActions = LanActions(
            onRoleChange = { role -> p2pManager.setRole(role) },
            onToggle = { onP2pToggle() },
            onSelectDevice = { id -> p2pManager.selectDevice(id) },
            onRefresh = { p2pManager.refresh() },
            onTabActive = { active -> onP2pTabActive(active) },
            onPinSubmit = { },
            onPinDismiss = { },
        )
        webManager = WebTransferManager(this, store) { webState ->
            postUi {
                uiState = uiState.copy(web = webState)
                keepScreenOn(
                    webState.running || uiState.audio.running || uiState.qr.running ||
                        uiState.lan.running || uiState.mta.running || uiState.p2p.running || readerActive,
                )
            }
        }
        webActions = WebActions(
            onRoleChange = { role -> webManager.setRole(role) },
            onToggle = { onWebToggle() },
            onTabActive = { active -> webManager.setTabActive(active) },
        )
        hotspotManager = HotspotTransferManager(this, webManager) { hotspotState ->
            postUi {
                uiState = uiState.copy(hotspot = hotspotState)
                keepScreenOn(
                    hotspotState.active || webStateRunning() || uiState.audio.running ||
                        uiState.qr.running || uiState.lan.running || uiState.p2p.running || readerActive,
                )
            }
        }
        hotspotActions = HotspotActions(
            onRoleChange = { role -> hotspotManager.setRole(role) },
            onToggleHost = { onHotspotHostToggle() },
            onTapJoin = { onHotspotTapJoin() },
            onCancelJoin = { hotspotManager.cancelJoin() },
            onOpenJoinedUrl = { hotspotManager.openJoinedUrl() },
            onOpenWifiSettings = { hotspotManager.openWifiSettings() },
            onCopy = { text -> copyText(text) },
            onAcceptPendingInvite = { hotspotManager.acceptPendingInvite() },
            onDismissPendingInvite = { hotspotManager.dismissPendingInvite() },
            onTabActive = { active -> hotspotManager.setTabActive(active) },
        )
        nfcAdapter = NfcAdapter.getDefaultAdapter(this)
        initialOutboxText = store.getOutbox()
        Logs.i(
            TAG,
            "onCreate initialOutbox=${initialOutboxText.toByteArray(Charsets.UTF_8).size}B " +
                "mode=${store.getOutboxMode()} outgoing=${store.getOutgoingFile()} incoming=${store.getIncomingFile()} " +
                "history=${store.getHistory().size} savedState=${savedInstanceState != null}",
        )
        refreshFromStore()

        val welcomePrefs = getSharedPreferences("tietie_welcome", Context.MODE_PRIVATE)
        setContent {
            var welcomeDone by remember { mutableStateOf(welcomePrefs.getBoolean("seen", false)) }
            if (!welcomeDone) {
                TieTieTheme(monet = uiState.monet) {
                    WelcomeScreen(
                        dark = isSystemInDarkTheme(),
                        onEnter = {
                            Logs.i(TAG, "welcome screen entered")
                            welcomePrefs.edit { putBoolean("seen", true) }
                            welcomeDone = true
                        },
                    )
                }
            } else {
                TieTieApp(
                state = uiState,
                onOutboxTextChange = { text ->
                    store.setOutbox(text)
                    uiState = uiState.copy(outboxText = text)
                },
                onModeSelected = { mode -> store.setOutboxMode(mode) },
                onTapAction = { onTapPressed() },
                onPickFile = { openDocument.launch(arrayOf("*/*")) },
                onClearOutgoingFile = { store.clearOutgoingFile() },
                onRestartOutgoingFile = { store.restartOutgoingFile() },
                onClearHistory = {
                    Logs.i(TAG, "user action: clear history")
                    store.clearHistory()
                    setStatus("记录已清空", StatusTone.NEUTRAL)
                    refreshFromStore()
                },
                onOpenFile = { entry -> openReceivedFile(entry) },
                onShareFile = { entry -> shareReceivedFile(entry) },
                onCopyText = { text -> copyText(text) },
                onOpenNfcSettings = { openNfcSettings() },
                onShowNfcHelp = {
                    postUi { uiState = uiState.copy(showNfcHelp = true) }
                },
                onDismissNfcHelp = {
                    postUi { uiState = uiState.copy(showNfcHelp = false) }
                },
                onChunkKbChange = { kb ->
                    store.setChunkKb(kb)
                    refreshFromStore()
                },
                onAutoUpdateChange = { enabled ->
                    store.setAutoUpdateEnabled(enabled)
                    refreshFromStore()
                },
                onMonetChange = { enabled ->
                    store.setMonetEnabled(enabled)
                    refreshFromStore()
                },
                onLanHttpsChange = { enabled -> lanManager.setHttps(enabled) },
                onLanChecksumChange = { enabled -> lanManager.setChecksum(enabled) },
                onAudioRoleChange = { role -> audioManager.setRole(role) },
                onAudioToggle = { onAudioToggle() },
                onLightRoleChange = { role -> lightManager.setRole(role) },
                onLightToggle = { onLightToggle() },
                webActions = webActions,
                qrActions = qrActions,
                lanActions = lanActions,
                mtaActions = mtaActions,
                p2pActions = p2pActions,
                hotspotActions = hotspotActions,
            )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        getSharedPreferences(Store.PREFS_NAME, Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(prefsListener)
        refreshFromStore()
        val busy = synchronized(readerLock) { exchanging }
        Logs.i(
            TAG,
            "onResume readerActive=$readerActive exchanging=$busy " +
                "nfc=${nfcAdapter?.let { "present enabled=${it.isEnabled}" } ?: "absent"}",
        )
        // Keep this app as the foreground-preferred HCE service while visible.
        // Do NOT call unsetPreferredService() here/onPause: Android 16/17 has a
        // bug where that kills the HostApduService; the system clears the
        // preference automatically once the activity leaves the foreground.
        ensureHceRegistered("onResume")
        if (readerActive) {
            setStatus("贴到对方手机背面", StatusTone.ACCENT)
        } else if (busy) {
            setStatus("正在交换…", StatusTone.ACCENT)
        } else {
            refreshIdleStatus()
        }
        lanManager.onResume()
        mtaManager.onResume()
        p2pManager.onResume()
        webManager.onResume()
        hotspotManager.onResume()
        updateRuntime()
    }

    override fun onPause() {
        Logs.i(TAG, "onPause readerActive=$readerActive exchanging=$exchanging")
        super.onPause()
        getSharedPreferences(Store.PREFS_NAME, Context.MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(prefsListener)
        val wasHotspotScan = synchronized(readerLock) {
            val activeScan = readerHotspotJoin && !exchanging
            readerActive = false
            readerHotspotJoin = false
            activeScan
        }
        if (wasHotspotScan) hotspotManager.cancelJoin()
        disableReaderMode()
        audioManager.stop()
        lightManager.stop()
        qrManager.stop()
        lanManager.onPause()
        mtaManager.onPause()
        p2pManager.onPause()
        webManager.onPause()
        hotspotManager.onPause()
        keepScreenOn(false)
        updateRuntime()
    }

    override fun onDestroy() {
        Logs.i(TAG, "onDestroy")
        audioManager.stop()
        lightManager.stop()
        qrManager.stop()
        lanManager.stop()
        mtaManager.stop()
        p2pManager.stop()
        hotspotManager.stop()
        webManager.stop()
        store.setTransferListener(null)
        disableReaderMode()
        super.onDestroy()
    }

    /**
     * Registers our AID dynamically and makes [NfcCardService] the preferred
     * foreground HCE service. Some OEM builds (notably HyperOS) ignore or
     * delay the static manifest AID route until the service is also selected
     * as preferred or refreshed at runtime, so log every routing probe.
     */
    private fun ensureHceRegistered(event: String) {
        val adapter = nfcAdapter ?: return
        try {
            val cardEmulation = CardEmulation.getInstance(adapter)
            val component = ComponentName(this, NfcCardService::class.java)
            val aidHex = Apdus.hex(Protocol.AID)
            val dynamicBefore = runCatching {
                cardEmulation.getAidsForService(component, CardEmulation.CATEGORY_OTHER)
            }.fold(
                onSuccess = { it?.joinToString(",") ?: "null" },
                onFailure = { "error(${it.javaClass.simpleName})" },
            )
            var registerResult: Boolean? = null
            if (dynamicBefore != aidHex) {
                registerResult = runCatching {
                    cardEmulation.registerAidsForService(
                        component,
                        CardEmulation.CATEGORY_OTHER,
                        listOf(aidHex),
                    )
                }.getOrElse { e ->
                    Logs.e(TAG, "HCE registerAidsForService($event) failed", e)
                    false
                }
            }
            val dynamicAfter = runCatching {
                cardEmulation.getAidsForService(component, CardEmulation.CATEGORY_OTHER)
            }.fold(
                onSuccess = { it?.joinToString(",") ?: "null" },
                onFailure = { "error(${it.javaClass.simpleName})" },
            )
            val preferred = runCatching {
                cardEmulation.setPreferredService(this, component)
            }.getOrElse { e ->
                Logs.e(TAG, "HCE setPreferredService($event) failed", e)
                false
            }
            val selectionMode = runCatching {
                cardEmulation.getSelectionModeForCategory(CardEmulation.CATEGORY_OTHER)
            }.getOrDefault(-1)
            val isDefault = runCatching {
                cardEmulation.isDefaultServiceForCategory(
                    component,
                    CardEmulation.CATEGORY_OTHER,
                )
            }.getOrDefault(false)
            val fgAllowed = runCatching {
                cardEmulation.categoryAllowsForegroundPreference(CardEmulation.CATEGORY_OTHER)
            }.getOrDefault(false)
            Logs.i(
                TAG,
                "HCE routing($event): aid=$aidHex dynamicBefore=$dynamicBefore " +
                    "registerResult=${registerResult ?: "skipped"} dynamicAfter=$dynamicAfter " +
                    "preferredSet=$preferred selectionMode=$selectionMode isDefault=$isDefault " +
                    "fgAllowed=$fgAllowed",
            )
            if (!preferred) {
                Logs.w(
                    TAG,
                    "HCE preferred service rejected by system: $component; " +
                        "requires activity resumed/focused and may be blocked by OEM NFC policy",
                )
            }
        } catch (e: RuntimeException) {
            Logs.e(TAG, "HCE routing setup($event) failed", e)
        }
    }

    /**
     * Logs device, build and NFC/HCE configuration once per Activity creation.
     *
     * Every probe is defensive: diagnostics must never be able to crash
     * startup. In particular `Settings.Secure` keys such as
     * `nfc_payment_default_component` throw [SecurityException] on Android 12+
     * for normal apps, so they are read through [runCatching].
     */
    private fun logEnvironment(event: String) {
        try {
            logEnvironmentUnsafe(event)
        } catch (e: Exception) {
            Logs.e(TAG, "logEnvironment failed", e)
        } catch (e: LinkageError) {
            // 诊断代码引用了旧系统不存在的 API 时也绝不能拖垮启动。
            Logs.e(TAG, "logEnvironment failed with LinkageError", e)
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun logWalletRole() {
        val roleManager = runCatching { getSystemService(RoleManager::class.java) }.getOrNull() ?: return
        val walletAvailable = runCatching {
            roleManager.isRoleAvailable(RoleManager.ROLE_WALLET)
        }.getOrDefault(false)
        val walletSelfHeld = runCatching {
            roleManager.isRoleHeld(RoleManager.ROLE_WALLET)
        }.getOrDefault(false)
        Logs.i(
            TAG,
            "walletRole: available=$walletAvailable selfHeld=$walletSelfHeld",
        )
    }

    private fun logEnvironmentUnsafe(event: String) {
        Logs.i(TAG, "===== TieTie v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) $event =====")
        Logs.i(
            TAG,
            "device=${Build.MANUFACTURER}/${Build.MODEL} device=${Build.DEVICE} hardware=${Build.HARDWARE} " +
                "android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} " +
                "abi=${Build.SUPPORTED_ABIS.joinToString(",")}",
        )
        val pm = packageManager
        val features = listOf(
            "nfc" to PackageManager.FEATURE_NFC,
            "nfc.hce" to PackageManager.FEATURE_NFC_HOST_CARD_EMULATION,
            "nfc.hce.nfcf" to PackageManager.FEATURE_NFC_HOST_CARD_EMULATION_NFCF,
        ).joinToString(" ") { (label, feature) ->
            "$label=${runCatching { pm.hasSystemFeature(feature) }.getOrDefault(false)}"
        }
        Logs.i(TAG, "features: $features")
        val adapter = runCatching { NfcAdapter.getDefaultAdapter(this) }.getOrNull()
        if (adapter == null) {
            Logs.w(TAG, "NfcAdapter is null (no NFC hardware or service unavailable)")
        } else {
            val enabled = runCatching { adapter.isEnabled }.getOrDefault(false)
            val secureNfcApi = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            val secureSupported = secureNfcApi &&
                runCatching { adapter.isSecureNfcSupported }.getOrDefault(false)
            val secureEnabled = secureNfcApi &&
                runCatching { adapter.isSecureNfcEnabled }.getOrDefault(false)
            Logs.i(
                TAG,
                "NfcAdapter: enabled=$enabled secureNfcSupported=$secureSupported " +
                    "secureNfcEnabled=$secureEnabled",
            )
        }
        val defaultPayment = runCatching {
            Settings.Secure.getString(contentResolver, "nfc_payment_default_component")
        }.fold(
            onSuccess = { it ?: "null" },
            onFailure = { "unreadable(${it.javaClass.simpleName})" },
        )
        Logs.i(TAG, "NFC default payment component=$defaultPayment")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            logWalletRole()
        } else {
            Logs.i(TAG, "walletRole: unavailable on API ${Build.VERSION.SDK_INT} (requires 35+)")
        }
        try {
            val component = ComponentName(this, NfcCardService::class.java)
            val setting = when (pm.getComponentEnabledSetting(component)) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> "ENABLED"
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> "DISABLED"
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER -> "DISABLED_USER"
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> "DISABLED_UNTIL_USED"
                else -> "DEFAULT"
            }
            val resolved = pm.resolveService(
                android.content.Intent("android.nfc.cardemulation.action.HOST_APDU_SERVICE")
                    .setComponent(component),
                0,
            )
            Logs.i(
                TAG,
                "HCE service ${component.flattenToShortString()} setting=$setting " +
                    "resolved=${resolved != null}",
            )
        } catch (e: Exception) {
            Logs.e(TAG, "failed to inspect HCE service registration", e)
        }
        try {
            val hceIntent = Intent("android.nfc.cardemulation.action.HOST_APDU_SERVICE")
            // queryIntentServices(Intent, ResolveInfoFlags) 是 API 33+；旧系统走
            // 已废弃的 int flags 重载，否则会抛 NoClassDefFoundError 直接闪退。
            val hceServices = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentServices(hceIntent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentServices(hceIntent, 0)
            }.mapNotNull { it.serviceInfo }
            Logs.i(
                TAG,
                "HCE services declared: count=${hceServices.size} " +
                    hceServices.take(12).joinToString("; ") {
                        "${it.packageName}/${it.name} exported=${it.exported} enabled=${it.enabled}"
                    },
            )
        } catch (e: Exception) {
            Logs.e(TAG, "failed to list HCE services", e)
        }
        val logFile = Logs.currentFile()
        Logs.i(TAG, "logFile=${logFile?.absolutePath} existingBytes=${Logs.totalBytes()}")
    }

    // ------------------------------------------------------------------ state helpers

    private fun postUi(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            runOnUiThread(block)
        }
    }

    private fun refreshFromStore() {
        postUi {
            uiState = uiState.copy(
                history = store.getHistory(),
                outboxMode = store.getOutboxMode(),
                outboxText = store.getOutbox(),
                outgoingFile = store.getOutgoingFile(),
                incomingFile = store.getIncomingFile(),
                hasNfc = nfcAdapter != null,
                nfcEnabled = nfcAdapter?.isEnabled == true,
                scanning = readerActive,
                exchanging = exchanging,
                chunkKb = store.getChunkKb(),
                autoUpdate = store.isAutoUpdateEnabled(),
                monet = store.isMonetEnabled(),
            )
        }
    }

    private fun updateRuntime() {
        postUi {
            uiState = uiState.copy(
                scanning = readerActive,
                exchanging = exchanging,
                hasNfc = nfcAdapter != null,
                nfcEnabled = nfcAdapter?.isEnabled == true,
            )
        }
    }

    private fun setStatus(text: String, tone: StatusTone) {
        postUi { uiState = uiState.copy(statusText = text, statusTone = tone) }
    }

    private fun onAudioToggle() {
        val audio = uiState.audio
        if (audio.running) {
            Logs.i(TAG, "user action: stop audio role=${audio.role}")
            audioManager.stop()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            Logs.i(TAG, "user action: start audio role=${audio.role}")
            audioManager.start()
        } else {
            Logs.i(TAG, "requesting RECORD_AUDIO permission for audio role=${audio.role}")
            pendingAudioStart = true
            recordAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun onLightToggle() {
        val light = uiState.light
        if (light.running) {
            Logs.i(TAG, "user action: stop light role=" + light.role)
            lightManager.stop()
        } else {
            Logs.i(TAG, "user action: start light role=" + light.role)
            lightManager.start()
        }
    }

    private fun onQrToggle() {
        val qr = uiState.qr
        if (qr.running) {
            Logs.i(TAG, "user action: stop qr role=${qr.role}")
            qrManager.stop()
            return
        }
        val needsCamera = qr.role == QrRole.RECEIVE
        if (!needsCamera || ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            Logs.i(TAG, "user action: start qr role=${qr.role}")
            qrManager.start()
        } else {
            Logs.i(TAG, "requesting CAMERA permission for qr receive")
            pendingQrStart = true
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun refreshIdleStatus() {
        val adapter = nfcAdapter
        when {
            adapter == null -> setStatus("这台手机没有 NFC", StatusTone.DANGER)
            !adapter.isEnabled -> setStatus("NFC 未开启", StatusTone.ACCENT)
            else -> setStatus("准备就绪", StatusTone.NEUTRAL)
        }
    }

    // ------------------------------------------------------------------ tap / reader mode

    private fun onTapPressed() {
        val scanning: Boolean
        val busy: Boolean
        synchronized(readerLock) {
            scanning = readerActive
            busy = exchanging
        }
        if (busy) return
        if (scanning) {
            cancelReading()
        } else {
            startReading(hotspotPurpose = false)
        }
    }

    private fun startReading(hotspotPurpose: Boolean = false) {
        val adapter = nfcAdapter
        Logs.i(TAG, "startReading requested adapter=${adapter != null} enabled=${adapter?.isEnabled}")
        if (adapter == null) {
            setStatus("这台手机没有 NFC", StatusTone.DANGER)
            if (hotspotPurpose) hotspotManager.markTapFailed("这台手机没有 NFC")
            return
        }
        if (!adapter.isEnabled) {
            Logs.w(TAG, "startReading aborted: NFC is disabled")
            setStatus("NFC 未开启", StatusTone.ACCENT)
            if (hotspotPurpose) hotspotManager.markTapFailed("NFC 未开启，请先开启 NFC")
            openNfcSettings()
            return
        }
        cancelPendingReaderOff()
        synchronized(readerLock) {
            if (readerActive || exchanging) {
                Logs.w(TAG, "startReading ignored: readerActive=$readerActive exchanging=$exchanging")
                return
            }
            readerActive = true
            readerHotspotJoin = hotspotPurpose
        }
        uiState = uiState.copy(nfcIssue = null, showNfcHelp = false)
        updateRuntime()
        setStatus("贴到对方手机背面", StatusTone.ACCENT)
        keepScreenOn(true)
        hideKeyboard()
        try {
            val flags = NfcAdapter.FLAG_READER_NFC_A or
                NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK or
                NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS
            Logs.i(TAG, "enableReaderMode flags=0x${Integer.toHexString(flags)} (NFC_A|SKIP_NDEF_CHECK|NO_PLATFORM_SOUNDS)")
            adapter.enableReaderMode(
                this,
                { tag -> onTagDiscovered(tag) },
                flags,
                null,
            )
            Logs.i(TAG, "reader mode enabled")
        } catch (e: RuntimeException) {
            Logs.e(TAG, "enableReaderMode failed", e)
            synchronized(readerLock) {
                readerActive = false
                readerHotspotJoin = false
            }
            if (hotspotPurpose) hotspotManager.markTapFailed("无法进入 NFC 读卡模式")
            keepScreenOn(false)
            updateRuntime()
            setStatus("无法进入读卡模式", StatusTone.DANGER)
        }
    }

    private fun cancelReading() {
        val wasHotspotPurpose: Boolean
        synchronized(readerLock) {
            if (exchanging) return
            wasHotspotPurpose = readerHotspotJoin
            readerActive = false
            readerHotspotJoin = false
        }
        if (wasHotspotPurpose) hotspotManager.cancelJoin()
        Logs.i(TAG, "reader cancelled by user")
        disableReaderMode()
        keepScreenOn(false)
        updateRuntime()
        setStatus("已取消", StatusTone.NEUTRAL)
    }

    /** Called on the NFC callback thread when a tag is discovered. */
    private fun onTagDiscovered(tag: Tag) {
        synchronized(readerLock) {
            if (!readerActive || exchanging) {
                Logs.w(TAG, "onTagDiscovered ignored: readerActive=$readerActive exchanging=$exchanging")
                return
            }
            exchanging = true
        }
        updateRuntime()
        setStatus("正在交换…", StatusTone.ACCENT)
        Logs.i(
            TAG,
            "onTagDiscovered id=${Apdus.hex(tag.id)} techs=${tag.techList?.joinToString(",")} " +
                "tag=$tag",
        )

        val hotspotPurpose = synchronized(readerLock) { readerHotspotJoin }
        val session = try {
            if (hotspotPurpose) store.beginPassiveOutgoingSession() else store.beginOutgoingSession()
        } catch (e: RuntimeException) {
            Logs.e(TAG, "beginOutgoingSession failed in onTagDiscovered", e)
            postUi { finishReading("读取本地内容失败", null, null) }
            return
        }
        Logs.i(
            TAG,
            "tap session ready payload=${session.bytes.size}B readFailed=${session.readFailed} " +
                Logs.envelopeSummary(session.bytes),
        )

        Thread({
            val startedNs = System.nanoTime()
            var error: String? = null
            var summary: ReceiveSummary? = null
            var issue: NfcIssue? = null
            var isoDep: IsoDep? = null
            try {
                val iso = IsoDep.get(tag) ?: throw IOException("tag has no IsoDep technology")
                isoDep = iso
                // Some devices return null here even though the SDK 37 stubs mark
                // these getters @NonNull; reading them directly would make Kotlin's
                // null check throw before the exchange even starts.
                val historicalBytes = runCatching { iso.historicalBytes }.getOrNull()
                val hiLayerResponse = runCatching { iso.hiLayerResponse }.getOrNull()
                Logs.i(
                    TAG,
                    "IsoDep acquired historicalBytes=${Apdus.hex(historicalBytes)} " +
                        "hiLayerResponse=${Apdus.hex(hiLayerResponse)} maxTransceive=${iso.maxTransceiveLength}",
                )
                val connectStart = System.nanoTime()
                iso.connect()
                iso.setTimeout(5000)
                Logs.i(
                    TAG,
                    "IsoDep connected in ${(System.nanoTime() - connectStart) / 1_000_000}ms; timeout=${iso.timeout}ms",
                )
                val received = Initiator { command -> iso.transceive(command) }.exchange(session.bytes)
                Logs.i(
                    TAG,
                    "exchange returned ${received.size}B ${Logs.envelopeSummary(received)}",
                )
                summary = store.receiveFromPeer(session, received)
                Logs.i(
                    TAG,
                    "receiveFromPeer summary: legacy=${summary.legacy} text=${summary.textReceived}(${summary.textBytes}B) " +
                        "fileEvent=${summary.fileEvent} file=${summary.fileName} ${summary.fileReceived}/${summary.fileTotal}",
                )
                store.completeOutgoingSession(session)
                Logs.i(TAG, "tap exchange success in ${(System.nanoTime() - startedNs) / 1_000_000}ms")
            } catch (e: ProtocolException) {
                if (e.sw == 0x6A82) issue = NfcIssue.PEER_WALLET_6A82
                error = protocolErrorMessage(e.sw)
                Logs.w(
                    TAG,
                    "tap failed with ProtocolException sw=${String.format(Locale.US, "%04X", e.sw)}: ${e.message}",
                    e,
                )
            } catch (e: IOException) {
                if (e.message?.contains("no IsoDep technology") == true) {
                    issue = NfcIssue.PEER_MIFARE_NO_ISODEP
                    error = "对方手机在模拟门禁卡"
                } else {
                    error = "连接中断，贴紧重试"
                }
                Logs.e(TAG, "tap failed with IOException: ${e.javaClass.simpleName}: ${e.message}", e)
            } catch (e: RuntimeException) {
                error = "读取失败，重贴一次"
                Logs.e(TAG, "tap failed with RuntimeException: ${e.javaClass.simpleName}: ${e.message}", e)
            } finally {
                try {
                    isoDep?.close()
                    Logs.d(TAG, "IsoDep closed")
                } catch (e: IOException) {
                    Logs.w(TAG, "IsoDep close failed", e)
                }
            }

            val finalError = error
            val finalSummary = summary
            val finalIssue = issue
            Logs.i(
                TAG,
                "exchange thread finishing after ${(System.nanoTime() - startedNs) / 1_000_000}ms " +
                    "error=${finalError ?: "none"} issue=${finalIssue ?: "none"} summary=${finalSummary != null}",
            )
            postUi { finishReading(finalError, finalSummary, session, finalIssue) }
        }, "tietie-nfc-exchange").start()
    }

    /** UI-thread completion of one exchange attempt. */
    private fun finishReading(
        error: String?,
        summary: ReceiveSummary?,
        session: OutgoingSession?,
        issue: NfcIssue? = null,
    ) {
        Logs.i(
            TAG,
            "finishReading error=${error ?: "none"} issue=${issue ?: "none"} summary=$summary " +
                "outgoingFile=${store.getOutgoingFile()} incomingFile=${store.getIncomingFile()}",
        )
        val wasHotspotPurpose: Boolean
        synchronized(readerLock) {
            wasHotspotPurpose = readerHotspotJoin
            readerActive = false
            exchanging = false
            readerHotspotJoin = false
        }
        // Keep reader mode alive for a moment after finishing: both phones are
        // usually still touching, and releasing reader mode right away lets the
        // system NFC dispatcher grab the peer's wallet tag and pop up its dialog.
        scheduleDisableReaderMode()
        keepScreenOn(false)
        if (error != null) {
            val firstTime = issue != null && shownNfcHelp.add(issue)
            uiState = uiState.copy(
                statusText = error,
                statusTone = StatusTone.DANGER,
                nfcIssue = issue,
                showNfcHelp = uiState.showNfcHelp || firstTime,
            )
        } else {
            val readFailed = session?.readFailed == true
            uiState = uiState.copy(
                statusText = buildSuccessMessage(summary, readFailed),
                statusTone = if (readFailed) StatusTone.DANGER else StatusTone.ACCENT,
                nfcIssue = null,
                showNfcHelp = false,
            )
        }
        if (wasHotspotPurpose) {
            val invite = summary?.hotspotInvite
            when {
                error != null -> hotspotManager.markTapFailed(error)
                invite != null -> hotspotManager.join(invite)
                else -> hotspotManager.markTapFailed("对方未开启热点，请先让对方开热点")
            }
        } else if (error == null && summary?.hotspotInvite != null) {
            hotspotManager.presentPendingInvite(summary.hotspotInvite)
        }
        refreshFromStore()
        updateRuntime()
    }

    private fun buildSuccessMessage(summary: ReceiveSummary?, readFailed: Boolean): String {
        val parts = ArrayList<String>()
        if (summary?.textReceived == true) {
            parts += if (summary.textBytes == 0) {
                "收到空内容"
            } else {
                "收到文字 ${summary.textBytes} 字节"
            }
        }
        if (summary != null) {
            when (summary.fileEvent) {
                FileEvent.COMPLETED -> parts += "收到文件「${summary.fileName}」"
                FileEvent.STARTED, FileEvent.PROGRESS ->
                    parts += "正在收「${summary.fileName}」${formatBytes(summary.fileReceived)} / ${formatBytes(summary.fileTotal)}"
                FileEvent.GAP, FileEvent.REJECTED ->
                    parts += "文件分片异常，下一贴重试"
                else -> Unit
            }
        }
        if (readFailed) {
            parts += "读取本地文件失败"
        }

        val mode = store.getOutboxMode()
        val outgoing = store.getOutgoingFile()
        if (mode == OutboxMode.FILE && outgoing != null) {
            if (outgoing.completed) {
                parts += "「${outgoing.name}」已发送"
            } else {
                parts += "「${outgoing.name}」已发送 ${formatBytes(outgoing.sentOffset)} / ${formatBytes(outgoing.totalSize)}"
            }
        }
        if (parts.isEmpty()) {
            parts += "已交换"
        }

        val outgoingPending =
            !readFailed && mode == OutboxMode.FILE && outgoing != null && !outgoing.completed
        val peerFilePending = summary != null && (
            summary.fileEvent == FileEvent.STARTED ||
                summary.fileEvent == FileEvent.PROGRESS ||
                summary.fileEvent == FileEvent.GAP ||
                summary.fileEvent == FileEvent.REJECTED
            )
        val text = parts.joinToString(" · ")
        return if (outgoingPending || peerFilePending) {
            "$text · 再贴一次继续"
        } else {
            text
        }
    }

    private fun protocolErrorMessage(sw: Int): String = when (sw) {
        Protocol.SW_UNSUPPORTED, Protocol.SW_GENERIC ->
            "对方未打开 NekoShare，或设备不兼容"
        Protocol.SW_TOO_LARGE -> "内容超出对方上限"
        Protocol.SW_BAD_CRC, Protocol.SW_BAD_LENGTH,
        Protocol.SW_BAD_SEQUENCE, Protocol.SW_BAD_STATE -> "交换中断，贴紧重试"
        0x6A82 -> "对方钱包抢了 NFC（6A82）"
        else -> "交换失败（SW=" + String.format(Locale.US, "%04X", sw) + "）"
    }

    private fun scheduleDisableReaderMode(delayMs: Long = 2000L) {
        cancelPendingReaderOff()
        val runnable = Runnable {
            pendingReaderOff = null
            disableReaderModeNow()
            Logs.i(TAG, "reader mode released after grace period")
        }
        pendingReaderOff = runnable
        mainHandler.postDelayed(runnable, delayMs)
        Logs.i(TAG, "reader mode grace period ${delayMs}ms before release")
    }

    private fun cancelPendingReaderOff() {
        pendingReaderOff?.let { mainHandler.removeCallbacks(it) }
        pendingReaderOff = null
    }

    private fun disableReaderMode() {
        cancelPendingReaderOff()
        disableReaderModeNow()
    }

    private fun disableReaderModeNow() {
        val adapter = nfcAdapter ?: return
        try {
            adapter.disableReaderMode(this)
        } catch (_: RuntimeException) {
            // Reader mode was not enabled or the adapter went away; safe to ignore.
        }
    }

    private fun keepScreenOn(enabled: Boolean) {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(window.decorView.windowToken, 0)
    }

    private fun openNfcSettings() {
        Logs.i(TAG, "opening NFC settings")
        try {
            startActivity(Intent(Settings.ACTION_NFC_SETTINGS))
        } catch (e: ActivityNotFoundException) {
            Logs.w(TAG, "ACTION_NFC_SETTINGS not available, trying wireless settings", e)
            try {
                startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
            } catch (e2: ActivityNotFoundException) {
                Logs.e(TAG, "no NFC settings activity available", e2)
                Toast.makeText(this, "请到系统设置里打开 NFC", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ------------------------------------------------------------------ file pick / open / share

    private fun handlePickedFile(uri: Uri) {
        Logs.i(TAG, "file picked uri=$uri")
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            // Some providers do not offer persistable grants; the current session still works.
            Logs.w(TAG, "persistable uri permission not granted (continuing)", e)
        }
        val meta = queryFileMeta(uri)
        Logs.i(TAG, "picked file meta=$meta")
        if (meta == null) {
            Logs.e(TAG, "file pick failed: cannot read metadata for $uri")
            setStatus("无法读取该文件", StatusTone.DANGER)
            return
        }
        var size = meta.second
        if (size < 0L) {
            size = countStreamBytes(uri)
            Logs.i(TAG, "picked file size missing in metadata; counted=$size")
        }
        if (size <= 0L) {
            Logs.e(TAG, "file pick rejected: empty/unknown size=$size name=${meta.first}")
            setStatus("不能发送空文件", StatusTone.DANGER)
            return
        }
        val safeName = FileNames.sanitize(meta.first)
        Logs.i(TAG, "file pick accepted: rawName='${meta.first}' safeName='$safeName' size=$size")
        try {
            store.setOutgoingFile(uri.toString(), safeName, size)
        } catch (e: RuntimeException) {
            Logs.e(TAG, "setOutgoingFile failed", e)
            setStatus("保存文件失败", StatusTone.DANGER)
            return
        }
        setStatus("已选择「$safeName」", StatusTone.NEUTRAL)
        refreshFromStore()
    }

    private fun queryFileMeta(uri: Uri): Pair<String, Long>? {
        val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return try {
            contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                val name = if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                    cursor.getString(nameIndex)
                } else {
                    null
                }
                val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    cursor.getLong(sizeIndex)
                } else {
                    -1L
                }
                (name ?: "file") to size
            }
        } catch (e: Exception) {
            Logs.e(TAG, "queryFileMeta failed uri=$uri", e)
            null
        }
    }

    private fun countStreamBytes(uri: Uri): Long {
        try {
            val statSize = contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
            if (statSize != null && statSize > 0L) return statSize
        } catch (e: Exception) {
            Logs.w(TAG, "countStreamBytes stat failed uri=$uri", e)
        }
        return try {
            contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                }
                total
            } ?: -1L
        } catch (e: Exception) {
            Logs.e(TAG, "countStreamBytes failed uri=$uri", e)
            -1L
        }
    }

    private fun resolveReceivedUri(entry: HistoryEntry): Pair<Uri, String>? {
        val path = entry.filePath ?: return null
        val file = File(path)
        if (!file.isFile) return null
        return try {
            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
            val mime = contentResolver.getType(uri)
                ?: MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(file.extension.lowercase(Locale.US))
                ?: "*/*"
            uri to mime
        } catch (e: Exception) {
            Logs.e(TAG, "resolveReceivedUri failed path=${entry.filePath}", e)
            null
        }
    }

    private fun openReceivedFile(entry: HistoryEntry) {
        Logs.i(TAG, "open received file name='${entry.fileName}' path=${entry.filePath}")
        val resolved = resolveReceivedUri(entry)
        if (resolved == null) {
            Logs.w(TAG, "open failed: received file missing name='${entry.fileName}' path=${entry.filePath}")
            setStatus("文件已不存在", StatusTone.DANGER)
            return
        }
        val (uri, mime) = resolved
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Logs.e(TAG, "no activity to open file mime=$mime", e)
            setStatus("没有可打开该文件的应用", StatusTone.NEUTRAL)
        }
    }

    private fun shareReceivedFile(entry: HistoryEntry) {
        Logs.i(TAG, "share received file name='${entry.fileName}' path=${entry.filePath}")
        val resolved = resolveReceivedUri(entry)
        if (resolved == null) {
            Logs.w(TAG, "share failed: received file missing name='${entry.fileName}'")
            setStatus("文件已不存在", StatusTone.DANGER)
            return
        }
        val (uri, mime) = resolved
        val intent = Intent(Intent.ACTION_SEND)
            .setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(Intent.createChooser(intent, "分享文件"))
        } catch (e: ActivityNotFoundException) {
            Logs.e(TAG, "no activity to share file mime=$mime", e)
            setStatus("没有可分享的应用", StatusTone.NEUTRAL)
        }
    }

    private fun copyText(text: String) {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (manager == null) {
            Logs.w(TAG, "copyText failed: clipboard service unavailable")
            return
        }
        manager.setPrimaryClip(ClipData.newPlainText("NekoShare", text))
        Logs.i(TAG, "copied text to clipboard (${text.toByteArray(Charsets.UTF_8).size}B)")
        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
    }
}
