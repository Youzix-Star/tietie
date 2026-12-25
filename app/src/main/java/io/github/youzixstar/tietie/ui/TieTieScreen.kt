package io.github.youzixstar.tietie.ui

import android.app.Activity
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.TabRow
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField as MiuixTextField
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassFloatingActionButton
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassIconDropdownMenu
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.glass.GlassPopupAnchor
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Device
import top.yukonga.miuix.kmp.icon.symbol.File
import top.yukonga.miuix.kmp.icon.symbol.Image
import top.yukonga.miuix.kmp.icon.symbol.Scan
import top.yukonga.miuix.kmp.icon.symbol.More
import top.yukonga.miuix.kmp.icon.symbol.SoundWave
import top.yukonga.miuix.kmp.icon.symbol.UploadCloud
import top.yukonga.miuix.kmp.icon.symbol.Wlan
import top.yukonga.miuix.kmp.material.GlassDefaults
import top.yukonga.miuix.kmp.material.GlassStyle
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import org.audiofax.core.Profiles
import java.io.File
import java.util.Locale
import io.github.youzixstar.tietie.AudioRole
import io.github.youzixstar.tietie.BuildConfig
import io.github.youzixstar.tietie.HistoryEntry
import io.github.youzixstar.tietie.ImageFaxRole
import io.github.youzixstar.tietie.HistoryKind
import io.github.youzixstar.tietie.LanRole
import io.github.youzixstar.tietie.NfcIssue
import io.github.youzixstar.tietie.OutboxMode
import io.github.youzixstar.tietie.QrRole
import io.github.youzixstar.tietie.UpdateChecker
import io.github.youzixstar.tietie.UpdateInfo
import io.github.youzixstar.tietie.OutgoingFile
import io.github.youzixstar.tietie.R
import io.github.youzixstar.tietie.StatusTone
import io.github.youzixstar.tietie.Store
import io.github.youzixstar.tietie.TieTieUiState
import io.github.youzixstar.tietie.formatBytes
import io.github.youzixstar.tietie.formatTime
import io.github.youzixstar.tietie.protocol.IncomingFile
import io.github.youzixstar.tietie.protocol.Protocol
import io.github.youzixstar.tietie.protocol.Utf8
import io.github.youzixstar.tietie.qrxfer.QrSettings
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import top.yukonga.miuix.kmp.nav.core.NavCornerClipMode
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.NavDisplayEffects
import top.yukonga.miuix.kmp.nav.core.NavKey
import top.yukonga.miuix.kmp.nav.core.rememberNavBackStack
import top.yukonga.miuix.kmp.nav.core.rememberNavSystemCornerRadius
import top.yukonga.miuix.kmp.nav.transition.NavTransitions

@Serializable
private sealed interface TieTieRoute : NavKey {
    @Serializable
    data object Main : TieTieRoute

    @Serializable
    data object About : TieTieRoute

    @Serializable
    data object Licenses : TieTieRoute

    @Serializable
    data object Logs : TieTieRoute
}

@Composable
fun TieTieApp(
    state: TieTieUiState,
    onOutboxTextChange: (String) -> Unit,
    onModeSelected: (OutboxMode) -> Unit,
    onTapAction: () -> Unit,
    onPickFile: () -> Unit,
    onClearOutgoingFile: () -> Unit,
    onRestartOutgoingFile: () -> Unit,
    onClearHistory: () -> Unit,
    onOpenFile: (HistoryEntry) -> Unit,
    onShareFile: (HistoryEntry) -> Unit,
    onCopyText: (String) -> Unit,
    onOpenNfcSettings: () -> Unit,
    onShowNfcHelp: () -> Unit,
    onDismissNfcHelp: () -> Unit,
    onChunkKbChange: (Int) -> Unit,
    onAutoUpdateChange: (Boolean) -> Unit,
    onMonetChange: (Boolean) -> Unit,
    onAudioRoleChange: (AudioRole) -> Unit,
    onAudioToggle: () -> Unit,
    imageFaxActions: ImageFaxActions,
    qrActions: QrActions,
    lanActions: LanActions,
    huaweiActions: LanActions,
) {
    TieTieTheme(monet = state.monet) {
        val isDark = isSystemInDarkTheme()
        val glassStyle = remember(isDark) { GlassDefaults.style(isDark) }
        val pageBackdrop = rememberTieTieBackdrop()
        val colors = MiuixTheme.colorScheme
        val backStack = rememberNavBackStack<TieTieRoute>(TieTieRoute.Main)
        val activity = LocalContext.current as? Activity
        var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
        LaunchedEffect(state.autoUpdate) {
            if (state.autoUpdate) {
                updateInfo = UpdateChecker.check()
            }
        }
        val cornerRadius = rememberNavSystemCornerRadius()
        val navEffects = remember(colors.surface, cornerRadius) {
            NavDisplayEffects(
                enableCornerClip = true,
                cornerClipRadius = cornerRadius,
                cornerClipMode = NavCornerClipMode.Leading,
                dimAmount = 0.5f,
                backdropColor = colors.surface,
                blockInputDuringTransition = false,
            )
        }

        val menuAnchor = rememberGlassPopupAnchor()
        var showSettingsMenu by remember { mutableStateOf(false) }
        var showCustomChunkDialog by remember { mutableStateOf(false) }
        var transferMode by remember { mutableStateOf(TransferMode.NFC) }

        // 根 Scaffold 只负责承载对话框（GlassDialog 会提升到根宿主），
        // 页面内容在 layerBackdrop 内；菜单放在 layerBackdrop 之外，
        // 否则玻璃表面会采样到自身，只剩阴影。
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
        ) {
          Box(modifier = Modifier.fillMaxSize()) {
            NavDisplay(
                backStack = backStack,
                modifier = Modifier
                    .fillMaxSize()
                    .layerBackdropIfAvailable(pageBackdrop),
                onBack = {
                    if (state.audio.running) onAudioToggle()
                    if (state.imageFax.running) imageFaxActions.onToggle()
                    if (state.qr.running) qrActions.onToggle()
                    if (state.lan.running) lanActions.onToggle()
                    if (state.huawei.running) huaweiActions.onToggle()
                    if (backStack.size > 1) backStack.removeLastOrNull() else activity?.finish()
                },
                transition = NavTransitions.MiuixDefault,
                effects = navEffects,
            ) {
                entry<TieTieRoute.Main> {
                    TieTieMainScreen(
                        state = state,
                        isDark = isDark,
                        glassStyle = glassStyle,
                        pageBackdrop = pageBackdrop,
                        transferMode = transferMode,
                        onTransferModeChange = { transferMode = it },
                        onOutboxTextChange = onOutboxTextChange,
                        onModeSelected = onModeSelected,
                        onTapAction = onTapAction,
                        onPickFile = onPickFile,
                        onClearOutgoingFile = onClearOutgoingFile,
                        onRestartOutgoingFile = onRestartOutgoingFile,
                        onClearHistory = onClearHistory,
                        onOpenFile = onOpenFile,
                        onShareFile = onShareFile,
                        onCopyText = onCopyText,
                        onOpenNfcSettings = onOpenNfcSettings,
                        onShowNfcHelp = onShowNfcHelp,
                        onDismissNfcHelp = onDismissNfcHelp,
                        onAudioRoleChange = onAudioRoleChange,
                        onAudioToggle = onAudioToggle,
                        imageFaxActions = imageFaxActions,
                        qrActions = qrActions,
                        lanActions = lanActions,
                        huaweiActions = huaweiActions,
                        menuAnchor = menuAnchor,
                        onToggleSettingsMenu = { showSettingsMenu = !showSettingsMenu },
                    )
                }
                entry<TieTieRoute.About> {
                    AboutScreen(
                        isDark = isDark,
                        glassStyle = glassStyle,
                        pageBackdrop = pageBackdrop,
                        onClose = { backStack.removeLastOrNull() },
                        onOpenLicenses = { backStack.add(TieTieRoute.Licenses) },
                        onOpenLogs = { backStack.add(TieTieRoute.Logs) },
                    )
                }
                entry<TieTieRoute.Licenses> {
                    LicenseScreen(
                        isDark = isDark,
                        glassStyle = glassStyle,
                        pageBackdrop = pageBackdrop,
                        onClose = { backStack.removeLastOrNull() },
                    )
                }
                entry<TieTieRoute.Logs> {
                    LogScreen(
                        isDark = isDark,
                        glassStyle = glassStyle,
                        pageBackdrop = pageBackdrop,
                        onClose = { backStack.removeLastOrNull() },
                    )
                }
            }

            val monetSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            val chunkPresets = listOf(4, 8, 16, 32, 48, 63)
            val isPreset = state.chunkKb in chunkPresets
            GlassIconDropdownMenu(
                show = showSettingsMenu,
                onDismissRequest = { showSettingsMenu = false },
                anchor = menuAnchor,
                anchorContent = {
                    Icon(
                        imageVector = MiuixIcons.Symbol.More.toImageVector(),
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                        tint = colors.onSurface,
                    )
                },
                entries = buildList {
                    val pageItems = buildList {
                        if (transferMode == TransferMode.NFC) {
                            add(
                                DropdownItem(
                                    text = "单次传输大小",
                                    summary = "${state.chunkKb} KB / 次",
                                    children = chunkPresets.map { kb ->
                                        DropdownItem(
                                            text = "$kb KB",
                                            selected = state.chunkKb == kb,
                                            onClick = { onChunkKbChange(kb) },
                                        )
                                    } + listOf(
                                        DropdownItem(
                                            text = "自定义…",
                                            selected = !isPreset,
                                            onClick = { showCustomChunkDialog = true },
                                        ),
                                    ),
                                ),
                            )
                        }
                        if (transferMode == TransferMode.IMAGE && state.imageFax.role == ImageFaxRole.SEND) {
                            val fax = state.imageFax
                            val faxEditable = !fax.running && !fax.preparing
                            val profile = Profiles.byId(fax.profileId)
                            add(
                                DropdownItem(
                                    text = "传输档位",
                                    summary = "P${profile.id} · ${
                                        String.format(Locale.US, "%.1f kbps", profile.kbps())
                                    }",
                                    enabled = faxEditable,
                                    children = Profiles.ALL.map { p ->
                                        DropdownItem(
                                            text = "P${p.id}",
                                            summary = p.name.substringAfter(" · "),
                                            selected = fax.profileId == p.id,
                                            enabled = faxEditable,
                                            onClick = { imageFaxActions.onProfileChange(p.id) },
                                        )
                                    },
                                ),
                            )
                            add(
                                DropdownItem(
                                    text = "灰度",
                                    summary = if (fax.gray) "开 · JPEG 更小" else "关",
                                    selected = fax.gray,
                                    enabled = faxEditable,
                                    onClick = { imageFaxActions.onGrayChange(!fax.gray) },
                                ),
                            )
                            add(
                                DropdownItem(
                                    text = "最大边长",
                                    summary = "${fax.maxDim} px",
                                    enabled = faxEditable,
                                    children = listOf(800, 1024, 1280, 1600).map { dim ->
                                        DropdownItem(
                                            text = "$dim px",
                                            selected = fax.maxDim == dim,
                                            enabled = faxEditable,
                                            onClick = { imageFaxActions.onMaxDimChange(dim) },
                                        )
                                    },
                                ),
                            )
                        }
                        if (transferMode == TransferMode.QR && state.qr.role == QrRole.SEND) {
                            val qr = state.qr
                            val qrEditable = !qr.running
                            add(
                                DropdownItem(
                                    text = "每帧字节",
                                    summary = "${qr.frameBytes} B",
                                    enabled = qrEditable,
                                    children = QrSettings.FRAME_BYTES_OPTIONS.map { bytes ->
                                        DropdownItem(
                                            text = "$bytes B",
                                            selected = qr.frameBytes == bytes,
                                            enabled = qrEditable,
                                            onClick = { qrActions.onFrameBytesChange(bytes) },
                                        )
                                    },
                                ),
                            )
                            add(
                                DropdownItem(
                                    text = "帧率",
                                    summary = "${qr.fps} fps",
                                    enabled = qrEditable,
                                    children = QrSettings.FPS_OPTIONS.map { fps ->
                                        DropdownItem(
                                            text = "$fps fps",
                                            selected = qr.fps == fps,
                                            enabled = qrEditable,
                                            onClick = { qrActions.onFpsChange(fps) },
                                        )
                                    },
                                ),
                            )
                        }
                    }
                    if (pageItems.isNotEmpty()) add(DropdownEntry(items = pageItems))
                    add(
                        DropdownEntry(
                            items = listOf(
                                DropdownItem(
                                    text = "Monet 颜色",
                                    summary = if (monetSupported) "跟随系统壁纸取色" else "需要 Android 12",
                                    enabled = monetSupported,
                                    selected = monetSupported && state.monet,
                                    onClick = if (monetSupported) {
                                        { onMonetChange(!state.monet) }
                                    } else {
                                        null
                                    },
                                ),
                                DropdownItem(
                                    text = "自动检查更新",
                                    selected = state.autoUpdate,
                                    onClick = { onAutoUpdateChange(!state.autoUpdate) },
                                ),
                                DropdownItem(
                                    text = "关于",
                                    summary = "v${BuildConfig.VERSION_NAME}",
                                    onClick = {
                                        showSettingsMenu = false
                                        backStack.add(TieTieRoute.About)
                                    },
                                ),
                            ),
                        ),
                    )
                },
                backdrop = pageBackdrop,
            )

            if (showCustomChunkDialog) {
                CustomChunkDialog(
                    currentKb = state.chunkKb,
                    backdrop = pageBackdrop,
                    onDismiss = { showCustomChunkDialog = false },
                    onConfirm = { kb ->
                        showCustomChunkDialog = false
                        onChunkKbChange(kb)
                    },
                )
            }
          }
        }

        updateInfo?.let { info ->
            UpdateDialog(
                info = info,
                backdrop = pageBackdrop,
                onDismiss = { updateInfo = null },
            )
        }
    }
}

private enum class TransferMode { NFC, AUDIO, IMAGE, QR, LAN, HUAWEI }

private val NfcNavIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "Nfc",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        addPath(
            pathData = addPathNodes(
                "M20,2H4C2.9,2 2,2.9 2,4v18c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V4c0,-1.1 " +
                    "-0.9,-2 -2,-2zM20,20H4V4h16v16zM18,6h-5c-1.1,0 -2,0.9 -2,2v2.28c-0.6,0.35 " +
                    "-1,0.98 -1,1.72 0,1.1 0.9,2 2,2s2,-0.9 2,-2c0,-0.74 -0.4,-1.37 -1,-1.72V8h3v8H8V8h2V6H6v12h12V6z",
            ),
            fill = SolidColor(Color.Black),
        )
    }.build()
}

@Composable
private fun TieTieMainScreen(
    state: TieTieUiState,
    isDark: Boolean,
    glassStyle: GlassStyle,
    pageBackdrop: Backdrop?,
    transferMode: TransferMode,
    onTransferModeChange: (TransferMode) -> Unit,
    onOutboxTextChange: (String) -> Unit,
    onModeSelected: (OutboxMode) -> Unit,
    onTapAction: () -> Unit,
    onPickFile: () -> Unit,
    onClearOutgoingFile: () -> Unit,
    onRestartOutgoingFile: () -> Unit,
    onClearHistory: () -> Unit,
    onOpenFile: (HistoryEntry) -> Unit,
    onShareFile: (HistoryEntry) -> Unit,
    onCopyText: (String) -> Unit,
    onOpenNfcSettings: () -> Unit,
    onShowNfcHelp: () -> Unit,
    onDismissNfcHelp: () -> Unit,
    onAudioRoleChange: (AudioRole) -> Unit,
    onAudioToggle: () -> Unit,
    imageFaxActions: ImageFaxActions,
    qrActions: QrActions,
    lanActions: LanActions,
    huaweiActions: LanActions,
    menuAnchor: GlassPopupAnchor,
    onToggleSettingsMenu: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val contentBackdrop = rememberTieTieBackdrop()
    val scrollBehavior = MiuixScrollBehavior()
    val textListState = rememberLazyListState()
    val fileListState = rememberLazyListState()
    val audioSendListState = rememberLazyListState()
    val audioReceiveListState = rememberLazyListState()
    val imageSendListState = rememberLazyListState()
    val imageReceiveListState = rememberLazyListState()
    val qrSendListState = rememberLazyListState()
    val qrReceiveListState = rememberLazyListState()
    val lanSendListState = rememberLazyListState()
    val lanReceiveListState = rememberLazyListState()
    val huaweiSendListState = rememberLazyListState()
    val huaweiReceiveListState = rememberLazyListState()
    val nfcPagerState = rememberPagerState(
        initialPage = if (state.outboxMode == OutboxMode.FILE) 1 else 0,
        pageCount = { 2 },
    )
    val audioPagerState = rememberPagerState(
        initialPage = if (state.audio.role == AudioRole.RECEIVE) 1 else 0,
        pageCount = { 2 },
    )
    val imagePagerState = rememberPagerState(
        initialPage = if (state.imageFax.role == ImageFaxRole.RECEIVE) 1 else 0,
        pageCount = { 2 },
    )
    val qrPagerState = rememberPagerState(
        initialPage = if (state.qr.role == QrRole.RECEIVE) 1 else 0,
        pageCount = { 2 },
    )
    val lanPagerState = rememberPagerState(
        initialPage = if (state.lan.role == LanRole.RECEIVE) 1 else 0,
        pageCount = { 2 },
    )
    val huaweiPagerState = rememberPagerState(
        initialPage = if (state.huawei.role == LanRole.RECEIVE) 1 else 0,
        pageCount = { 2 },
    )
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val haptic = LocalHapticFeedback.current

    var showClearDialog by remember { mutableStateOf(false) }
    val outboxText = state.outboxText
    val outboxBytes = remember(outboxText) { Utf8.byteLength(outboxText) }
    val audio = state.audio
    val canSendAudio = when (state.outboxMode) {
        OutboxMode.TEXT -> outboxBytes > 0
        OutboxMode.FILE -> state.outgoingFile != null && !state.outgoingFile.completed
    }

    val imageFax = state.imageFax
    val qr = state.qr
    val lan = state.lan
    val huawei = state.huawei
    val canSendQr = when (state.outboxMode) {
        OutboxMode.TEXT -> outboxBytes > 0
        OutboxMode.FILE -> state.outgoingFile != null && !state.outgoingFile.completed
    }
    val canSendLan = when (state.outboxMode) {
        OutboxMode.TEXT -> outboxBytes > 0
        OutboxMode.FILE -> state.outgoingFile != null && !state.outgoingFile.completed
    }
    val canSendHuawei = when (state.outboxMode) {
        OutboxMode.TEXT -> outboxBytes > 0
        OutboxMode.FILE -> state.outgoingFile != null && !state.outgoingFile.completed
    }
    val activePager = when (transferMode) {
        TransferMode.NFC -> nfcPagerState
        TransferMode.AUDIO -> audioPagerState
        TransferMode.IMAGE -> imagePagerState
        TransferMode.QR -> qrPagerState
        TransferMode.LAN -> lanPagerState
        TransferMode.HUAWEI -> huaweiPagerState
    }
    val canScrollBackward by remember(
        transferMode,
        nfcPagerState,
        audioPagerState,
        imagePagerState,
        qrPagerState,
        lanPagerState,
        huaweiPagerState,
        textListState,
        fileListState,
        audioSendListState,
        audioReceiveListState,
        imageSendListState,
        imageReceiveListState,
        qrSendListState,
        qrReceiveListState,
        lanSendListState,
        lanReceiveListState,
        huaweiSendListState,
        huaweiReceiveListState,
        scrollBehavior,
    ) {
        derivedStateOf {
            val active = when {
                transferMode == TransferMode.NFC && nfcPagerState.currentPage == 0 -> textListState
                transferMode == TransferMode.NFC -> fileListState
                transferMode == TransferMode.AUDIO && audioPagerState.currentPage == 0 -> audioSendListState
                transferMode == TransferMode.AUDIO -> audioReceiveListState
                transferMode == TransferMode.IMAGE && imagePagerState.currentPage == 0 -> imageSendListState
                transferMode == TransferMode.IMAGE -> imageReceiveListState
                transferMode == TransferMode.QR && qrPagerState.currentPage == 0 -> qrSendListState
                transferMode == TransferMode.QR -> qrReceiveListState
                transferMode == TransferMode.LAN && lanPagerState.currentPage == 0 -> lanSendListState
                transferMode == TransferMode.LAN -> lanReceiveListState
                huaweiPagerState.currentPage == 0 -> huaweiSendListState
                else -> huaweiReceiveListState
            }
            active.canScrollBackward || scrollBehavior.state.overscrollOffset < -1f
        }
    }

    // 滑动停稳后才把当前页写回 Store，避免拖动中途频繁落盘。
    LaunchedEffect(nfcPagerState) {
        snapshotFlow { nfcPagerState.settledPage }.collect { page ->
            onModeSelected(if (page == 1) OutboxMode.FILE else OutboxMode.TEXT)
            if (page == 1) focusManager.clearFocus()
        }
    }
    LaunchedEffect(audioPagerState) {
        snapshotFlow { audioPagerState.settledPage }.collect { page ->
            val role = if (page == 1) AudioRole.RECEIVE else AudioRole.SEND
            if (role != state.audio.role) onAudioRoleChange(role)
            if (page == 1) focusManager.clearFocus()
        }
    }
    LaunchedEffect(imagePagerState) {
        snapshotFlow { imagePagerState.settledPage }.collect { page ->
            val role = if (page == 1) ImageFaxRole.RECEIVE else ImageFaxRole.SEND
            if (role != state.imageFax.role) imageFaxActions.onRoleChange(role)
            if (page == 1) focusManager.clearFocus()
        }
    }
    LaunchedEffect(qrPagerState) {
        snapshotFlow { qrPagerState.settledPage }.collect { page ->
            val role = if (page == 1) QrRole.RECEIVE else QrRole.SEND
            if (role != state.qr.role) qrActions.onRoleChange(role)
            if (page == 1) focusManager.clearFocus()
        }
    }
    LaunchedEffect(lanPagerState) {
        snapshotFlow { lanPagerState.settledPage }.collect { page ->
            val role = if (page == 1) LanRole.RECEIVE else LanRole.SEND
            if (role != state.lan.role) lanActions.onRoleChange(role)
            if (page == 1) focusManager.clearFocus()
        }
    }
    LaunchedEffect(huaweiPagerState) {
        snapshotFlow { huaweiPagerState.settledPage }.collect { page ->
            val role = if (page == 1) LanRole.RECEIVE else LanRole.SEND
            if (role != state.huawei.role) huaweiActions.onRoleChange(role)
            if (page == 1) focusManager.clearFocus()
        }
    }
    // 局域网发现与服务只在局域网页处于前台时运行，离开页面即停止。
    val lanTabActive = transferMode == TransferMode.LAN
    DisposableEffect(lanTabActive) {
        lanActions.onTabActive(lanTabActive)
        onDispose { lanActions.onTabActive(false) }
    }
    val huaweiTabActive = transferMode == TransferMode.HUAWEI
    DisposableEffect(huaweiTabActive) {
        huaweiActions.onTabActive(huaweiTabActive)
        onDispose { huaweiActions.onTabActive(false) }
    }

    // 音频 / 图片 / 二维码 / 局域网模式下按返回键先回到 NFC 模式，而不是直接退出。
    BackHandler(enabled = transferMode != TransferMode.NFC) {
        if (audio.running) onAudioToggle()
        if (imageFax.running) imageFaxActions.onToggle()
        if (qr.running) qrActions.onToggle()
        if (lan.running) lanActions.onToggle()
        if (huawei.running) huaweiActions.onToggle()
        focusManager.clearFocus()
        onTransferModeChange(TransferMode.NFC)
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            GlassTopAppBar(
                title = when (transferMode) {
                    TransferMode.NFC -> "NekoShare"
                    TransferMode.AUDIO -> "声波传输"
                    TransferMode.IMAGE -> "图片传真"
                    TransferMode.QR -> "二维码"
                    TransferMode.LAN -> "局域网"
                    TransferMode.HUAWEI -> "华为分享"
                },
                isContentScrolled = canScrollBackward,
                expandable = transferMode == TransferMode.NFC,
                progressiveBlur = true,
                backdrop = contentBackdrop,
                scrollBehavior = scrollBehavior,
                style = glassStyle,
                actions = {
                    GlassIconButton(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onToggleSettingsMenu()
                        },
                        modifier = Modifier.glassPopupAnchor(
                            anchor = menuAnchor,
                            cornerRadius = GlassTopAppBarDefaults.ButtonSize / 2,
                            floating = true,
                        ),
                    ) {
                        Icon(
                            imageVector = MiuixIcons.Symbol.More.toImageVector(),
                            contentDescription = "更多",
                            modifier = Modifier
                                .size(24.dp)
                                .glassPopupAnchorContent(menuAnchor),
                            tint = colors.onSurface,
                        )
                    }
                },
                bottomContent = {
                    val tabs = when (transferMode) {
                        TransferMode.NFC -> listOf("文字", "文件")
                        TransferMode.AUDIO, TransferMode.IMAGE, TransferMode.QR, TransferMode.LAN, TransferMode.HUAWEI -> listOf("发送", "接收")
                    }
                    val onSelectTab: (Int) -> Unit = { index ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        when (transferMode) {
                            TransferMode.NFC -> {
                                if (index == 1) focusManager.clearFocus()
                                scope.launch { nfcPagerState.animateScrollToPage(index) }
                                onModeSelected(if (index == 1) OutboxMode.FILE else OutboxMode.TEXT)
                            }

                            TransferMode.AUDIO -> if (!audio.running) {
                                if (index == 1) focusManager.clearFocus()
                                scope.launch { audioPagerState.animateScrollToPage(index) }
                                onAudioRoleChange(if (index == 1) AudioRole.RECEIVE else AudioRole.SEND)
                            }

                            TransferMode.IMAGE -> if (!imageFax.running) {
                                if (index == 1) focusManager.clearFocus()
                                scope.launch { imagePagerState.animateScrollToPage(index) }
                                imageFaxActions.onRoleChange(
                                    if (index == 1) ImageFaxRole.RECEIVE else ImageFaxRole.SEND,
                                )
                            }

                            TransferMode.QR -> if (!qr.running) {
                                if (index == 1) focusManager.clearFocus()
                                scope.launch { qrPagerState.animateScrollToPage(index) }
                                qrActions.onRoleChange(if (index == 1) QrRole.RECEIVE else QrRole.SEND)
                            }

                            TransferMode.LAN -> if (!lan.running) {
                                if (index == 1) focusManager.clearFocus()
                                scope.launch { lanPagerState.animateScrollToPage(index) }
                                lanActions.onRoleChange(if (index == 1) LanRole.RECEIVE else LanRole.SEND)
                            }

                            TransferMode.HUAWEI -> if (!huawei.running) {
                                if (index == 1) focusManager.clearFocus()
                                scope.launch { huaweiPagerState.animateScrollToPage(index) }
                                huaweiActions.onRoleChange(if (index == 1) LanRole.RECEIVE else LanRole.SEND)
                            }
                        }
                    }
                    val tabModifier = Modifier
                        .padding(horizontal = 24.dp)
                        .padding(top = 2.dp, bottom = 12.dp)
                    if (contentBackdrop != null) {
                        GlassSegmentedTabRow(
                            tabs = tabs,
                            selectedIndex = activePager.currentPage,
                            onSelect = onSelectTab,
                            backdrop = contentBackdrop,
                            style = glassStyle,
                            modifier = tabModifier,
                        )
                    } else {
                        // Android 13 以下没有玻璃材质，退回 Miuix 基础分段标签。
                        TabRow(
                            tabs = tabs,
                            selectedTabIndex = activePager.currentPage,
                            onTabSelected = onSelectTab,
                            modifier = tabModifier,
                        )
                    }
                },
            )
        },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .imePadding(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                when (transferMode) {
                    TransferMode.NFC -> TapActionBar(
                        scanning = state.scanning,
                        exchanging = state.exchanging,
                        enabled = state.hasNfc,
                        style = glassStyle,
                        backdrop = contentBackdrop,
                        onTap = onTapAction,
                    )

                    TransferMode.AUDIO -> AudioActionBar(
                        role = audio.role,
                        running = audio.running,
                        enabled = if (audio.role == AudioRole.RECEIVE) true else audio.running || canSendAudio,
                        style = glassStyle,
                        backdrop = contentBackdrop,
                        onToggle = onAudioToggle,
                    )

                    TransferMode.IMAGE -> ImageFaxActionBar(
                        role = imageFax.role,
                        running = imageFax.running,
                        enabled = imageFax.running ||
                            imageFax.role == ImageFaxRole.RECEIVE ||
                            (imageFax.imagePreviewPath != null && !imageFax.preparing),
                        style = glassStyle,
                        backdrop = contentBackdrop,
                        onToggle = imageFaxActions.onToggle,
                    )

                    TransferMode.QR -> QrActionBar(
                        role = qr.role,
                        running = qr.running,
                        enabled = qr.running || qr.role == QrRole.RECEIVE || canSendQr,
                        style = glassStyle,
                        backdrop = contentBackdrop,
                        onToggle = qrActions.onToggle,
                    )

                    TransferMode.LAN -> LanActionBar(
                        role = lan.role,
                        running = lan.running,
                        enabled = lan.running || lan.role == LanRole.RECEIVE ||
                            (canSendLan && lan.selectedId != null),
                        style = glassStyle,
                        backdrop = contentBackdrop,
                        onToggle = lanActions.onToggle,
                    )

                    TransferMode.HUAWEI -> LanActionBar(
                        role = huawei.role,
                        running = huawei.running,
                        enabled = huawei.running || huawei.role == LanRole.RECEIVE ||
                            (canSendHuawei && huawei.selectedId != null),
                        style = glassStyle,
                        backdrop = contentBackdrop,
                        onToggle = huaweiActions.onToggle,
                    )
                }
                TransferModeBar(
                    mode = transferMode,
                    backdrop = contentBackdrop,
                    style = glassStyle,
                    onSelect = { target ->
                        if (target != transferMode) {
                            if (audio.running && target != TransferMode.AUDIO) onAudioToggle()
                            if (imageFax.running && target != TransferMode.IMAGE) imageFaxActions.onToggle()
                            if (qr.running && target != TransferMode.QR) qrActions.onToggle()
                            if (lan.running && target != TransferMode.LAN) lanActions.onToggle()
                            if (huawei.running && target != TransferMode.HUAWEI) huaweiActions.onToggle()
                            focusManager.clearFocus()
                            onTransferModeChange(target)
                        }
                    },
                )
            }
        },
    ) { innerPadding ->
        ClearHistoryDialog(
            show = showClearDialog,
            backdrop = pageBackdrop,
            onDismiss = { showClearDialog = false },
            onConfirm = {
                showClearDialog = false
                onClearHistory()
            },
        )
        NfcHelpDialog(
            show = state.showNfcHelp,
            issue = state.nfcIssue,
            backdrop = pageBackdrop,
            onDismiss = onDismissNfcHelp,
            onOpenNfcSettings = {
                onDismissNfcHelp()
                onOpenNfcSettings()
            },
        )
        if (lan.pinRequired) {
            LanPinDialog(
                lan = lan,
                backdrop = pageBackdrop,
                onSubmit = lanActions.onPinSubmit,
                onDismiss = lanActions.onPinDismiss,
            )
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .layerBackdropIfAvailable(contentBackdrop),
        ) {
            TieTieBackground(isDark = isDark)
            when (transferMode) {
                TransferMode.NFC -> HorizontalPager(
                    state = nfcPagerState,
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    val mode = if (page == 1) OutboxMode.FILE else OutboxMode.TEXT
                    TiePage(
                        mode = mode,
                        state = state,
                        listState = if (page == 0) textListState else fileListState,
                        scrollBehavior = scrollBehavior,
                        innerPadding = innerPadding,
                        outboxText = outboxText,
                        outboxBytes = outboxBytes,
                        onTextChange = { raw ->
                            onOutboxTextChange(Utf8.truncate(raw, Store.MAX_TEXT_BYTES))
                        },
                        onPickFile = onPickFile,
                        onClearOutgoingFile = onClearOutgoingFile,
                        onRestartOutgoingFile = onRestartOutgoingFile,
                        onShowClearDialog = { showClearDialog = true },
                        onOpenFile = onOpenFile,
                        onShareFile = onShareFile,
                        onCopyText = onCopyText,
                        onOpenNfcSettings = onOpenNfcSettings,
                        onShowNfcHelp = onShowNfcHelp,
                    )
                }

                TransferMode.AUDIO -> HorizontalPager(
                    state = audioPagerState,
                    userScrollEnabled = !audio.running,
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    if (page == 0) {
                        AudioSendPage(
                            state = state,
                            listState = audioSendListState,
                            scrollBehavior = scrollBehavior,
                            innerPadding = innerPadding,
                            outboxBytes = outboxBytes,
                            backdrop = contentBackdrop,
                            glassStyle = glassStyle,
                            onOutboxTextChange = onOutboxTextChange,
                            onModeSelected = onModeSelected,
                            onPickFile = onPickFile,
                            onClearOutgoingFile = onClearOutgoingFile,
                            onRestartOutgoingFile = onRestartOutgoingFile,
                        )
                    } else {
                        AudioReceivePage(
                            state = state,
                            listState = audioReceiveListState,
                            scrollBehavior = scrollBehavior,
                            innerPadding = innerPadding,
                            onShowClearDialog = { showClearDialog = true },
                            onOpenFile = onOpenFile,
                            onShareFile = onShareFile,
                            onCopyText = onCopyText,
                        )
                    }
                }

                TransferMode.IMAGE -> HorizontalPager(
                    state = imagePagerState,
                    userScrollEnabled = !imageFax.running,
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    if (page == 0) {
                        ImageFaxSendPage(
                            state = state,
                            listState = imageSendListState,
                            scrollBehavior = scrollBehavior,
                            innerPadding = innerPadding,
                            actions = imageFaxActions,
                        )
                    } else {
                        ImageFaxReceivePage(
                            state = state,
                            listState = imageReceiveListState,
                            scrollBehavior = scrollBehavior,
                            innerPadding = innerPadding,
                            actions = imageFaxActions,
                        )
                    }
                }

                TransferMode.QR -> HorizontalPager(
                    state = qrPagerState,
                    userScrollEnabled = !qr.running,
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    if (page == 0) {
                        QrSendPage(
                            state = state,
                            listState = qrSendListState,
                            scrollBehavior = scrollBehavior,
                            innerPadding = innerPadding,
                            outboxBytes = outboxBytes,
                            backdrop = contentBackdrop,
                            glassStyle = glassStyle,
                            actions = qrActions,
                            onOutboxTextChange = onOutboxTextChange,
                            onModeSelected = onModeSelected,
                            onPickFile = onPickFile,
                            onClearOutgoingFile = onClearOutgoingFile,
                            onRestartOutgoingFile = onRestartOutgoingFile,
                        )
                    } else {
                        QrReceivePage(
                            state = state,
                            listState = qrReceiveListState,
                            scrollBehavior = scrollBehavior,
                            innerPadding = innerPadding,
                            actions = qrActions,
                            onShowClearDialog = { showClearDialog = true },
                            onOpenFile = onOpenFile,
                            onShareFile = onShareFile,
                            onCopyText = onCopyText,
                        )
                    }
                }

                TransferMode.LAN -> HorizontalPager(
                    state = lanPagerState,
                    userScrollEnabled = !lan.running,
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    if (page == 0) {
                        LanSendPage(
                            state = state,
                            listState = lanSendListState,
                            scrollBehavior = scrollBehavior,
                            innerPadding = innerPadding,
                            outboxBytes = outboxBytes,
                            backdrop = contentBackdrop,
                            glassStyle = glassStyle,
                            actions = lanActions,
                            onOutboxTextChange = onOutboxTextChange,
                            onModeSelected = onModeSelected,
                            onPickFile = onPickFile,
                            onClearOutgoingFile = onClearOutgoingFile,
                            onRestartOutgoingFile = onRestartOutgoingFile,
                        )
                    } else {
                        LanReceivePage(
                            state = state,
                            listState = lanReceiveListState,
                            scrollBehavior = scrollBehavior,
                            innerPadding = innerPadding,
                            onShowClearDialog = { showClearDialog = true },
                            onOpenFile = onOpenFile,
                            onShareFile = onShareFile,
                            onCopyText = onCopyText,
                        )
                    }
                }

                TransferMode.HUAWEI -> HorizontalPager(
                    state = huaweiPagerState,
                    userScrollEnabled = !huawei.running,
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    if (page == 0) {
                        LanSendPage(
                            state = state,
                            listState = huaweiSendListState,
                            scrollBehavior = scrollBehavior,
                            innerPadding = innerPadding,
                            outboxBytes = outboxBytes,
                            backdrop = contentBackdrop,
                            glassStyle = glassStyle,
                            actions = huaweiActions,
                            onOutboxTextChange = onOutboxTextChange,
                            onModeSelected = onModeSelected,
                            onPickFile = onPickFile,
                            onClearOutgoingFile = onClearOutgoingFile,
                            onRestartOutgoingFile = onRestartOutgoingFile,
                            lan = huawei,
                            cardTitle = "华为分享",
                            devicesHint = "没有发现华为设备，确认对方已打开「华为分享」的接收",
                        )
                    } else {
                        LanReceivePage(
                            state = state,
                            listState = huaweiReceiveListState,
                            scrollBehavior = scrollBehavior,
                            innerPadding = innerPadding,
                            onShowClearDialog = { showClearDialog = true },
                            onOpenFile = onOpenFile,
                            onShareFile = onShareFile,
                            onCopyText = onCopyText,
                            lan = huawei,
                            cardTitle = "华为分享",
                            localHint = "对方打开华为分享或 NekoShare 的「华为分享 · 发送」，选择这台设备即可发过来。",
                        )
                    }
                }
            }
        }
    }

    }
}

@Composable
private fun TransferModeBar(
    mode: TransferMode,
    backdrop: Backdrop?,
    style: GlassStyle,
    onSelect: (TransferMode) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val selected = when (mode) {
        TransferMode.NFC -> 0
        TransferMode.AUDIO -> 1
        TransferMode.IMAGE -> 2
        TransferMode.QR -> 3
        TransferMode.LAN -> 4
        TransferMode.HUAWEI -> 5
    }
    val onSelectIndex: (Int) -> Unit = { index ->
        val target = when (index) {
            1 -> TransferMode.AUDIO
            2 -> TransferMode.IMAGE
            3 -> TransferMode.QR
            4 -> TransferMode.LAN
            5 -> TransferMode.HUAWEI
            else -> TransferMode.NFC
        }
        if (target != mode) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onSelect(target)
        }
    }
    if (backdrop != null) {
        GlassNavigationBar(
            items = listOf(
                GlassNavigationItem(
                    icon = NfcNavIcon,
                    label = "NFC",
                    contentDescription = "NFC 传输",
                ),
                GlassNavigationItem(
                    icon = MiuixIcons.Symbol.SoundWave.toImageVector(),
                    label = "音频",
                    contentDescription = "音频传输",
                ),
                GlassNavigationItem(
                    icon = MiuixIcons.Symbol.Image.toImageVector(),
                    label = "图片",
                    contentDescription = "图片传真",
                ),
                GlassNavigationItem(
                    icon = MiuixIcons.Symbol.Scan.toImageVector(),
                    label = "二维码",
                    contentDescription = "动态二维码传输",
                ),
                GlassNavigationItem(
                    icon = MiuixIcons.Symbol.Wlan.toImageVector(),
                    label = "局域网",
                    contentDescription = "局域网传输",
                ),
                GlassNavigationItem(
                    icon = MiuixIcons.Symbol.Device.toImageVector(),
                    label = "华为",
                    contentDescription = "华为分享",
                ),
            ),
            selectedIndex = selected,
            onSelect = onSelectIndex,
            backdrop = backdrop,
            style = style,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 6.dp),
        )
    } else {
        NavigationBar(modifier = Modifier.fillMaxWidth()) {
            NavigationBarItem(
                selected = selected == 0,
                onClick = { onSelectIndex(0) },
                icon = NfcNavIcon,
                label = "NFC",
            )
            NavigationBarItem(
                selected = selected == 1,
                onClick = { onSelectIndex(1) },
                icon = MiuixIcons.Symbol.SoundWave.toImageVector(),
                label = "音频",
            )
            NavigationBarItem(
                selected = selected == 2,
                onClick = { onSelectIndex(2) },
                icon = MiuixIcons.Symbol.Image.toImageVector(),
                label = "图片",
            )
            NavigationBarItem(
                selected = selected == 3,
                onClick = { onSelectIndex(3) },
                icon = MiuixIcons.Symbol.Scan.toImageVector(),
                label = "二维码",
            )
            NavigationBarItem(
                selected = selected == 4,
                onClick = { onSelectIndex(4) },
                icon = MiuixIcons.Symbol.Wlan.toImageVector(),
                label = "局域网",
            )
            NavigationBarItem(
                selected = selected == 5,
                onClick = { onSelectIndex(5) },
                icon = MiuixIcons.Symbol.Device.toImageVector(),
                label = "华为",
            )
        }
    }
}

@Composable
private fun CustomChunkDialog(
    currentKb: Int,
    backdrop: Backdrop?,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var input by remember(currentKb) { mutableStateOf(currentKb.toString()) }
    val parsed = input.toIntOrNull()
    val valid = parsed != null && parsed in Store.MIN_CHUNK_KB..Store.MAX_CHUNK_KB
    GlassDialog(
        show = true,
        onDismissRequest = onDismiss,
        backdrop = backdrop,
        title = "自定义单次传输大小",
        summary = "范围 ${Store.MIN_CHUNK_KB}–${Store.MAX_CHUNK_KB} KB，" +
            "上限为协议单个信封 ${Protocol.MAX_PAYLOAD / 1024} KB",
        onDismissFinished = onDismiss,
    ) {
        MiuixTextField(
            value = input,
            onValueChange = { raw ->
                input = raw.filter { it.isDigit() }.take(5)
            },
            modifier = Modifier.fillMaxWidth(),
            label = "KB",
            useLabelAsPlaceholder = true,
            textStyle = MiuixTheme.textStyles.body1,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
        )
        if (parsed != null && !valid) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "范围 ${Store.MIN_CHUNK_KB}–${Store.MAX_CHUNK_KB} KB，单个信封装不下更多",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.error,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GlassDialogButton(
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            ) {
                Text(text = "取消", style = MiuixTheme.textStyles.button)
            }
            GlassDialogButton(
                onClick = { if (valid) onConfirm(parsed!!) },
                modifier = Modifier.weight(1f),
                enabled = valid,
                role = GlassDialogButtonRole.Primary,
            ) {
                Text(text = "确定", style = MiuixTheme.textStyles.button)
            }
        }
    }
}

@Composable
private fun TiePage(
    mode: OutboxMode,
    state: TieTieUiState,
    listState: LazyListState,
    scrollBehavior: ScrollBehavior,
    innerPadding: PaddingValues,
    outboxText: String,
    outboxBytes: Int,
    onTextChange: (String) -> Unit,
    onPickFile: () -> Unit,
    onClearOutgoingFile: () -> Unit,
    onRestartOutgoingFile: () -> Unit,
    onShowClearDialog: () -> Unit,
    onOpenFile: (HistoryEntry) -> Unit,
    onShareFile: (HistoryEntry) -> Unit,
    onCopyText: (String) -> Unit,
    onOpenNfcSettings: () -> Unit,
    onShowNfcHelp: () -> Unit,
) {
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .overScrollVertical()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        contentPadding = PaddingValues(
            start = 20.dp,
            end = 20.dp,
            top = innerPadding.calculateTopPadding() + 8.dp,
            bottom = innerPadding.calculateBottomPadding() + 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "status") {
            StatusCard(
                state = state,
                onOpenNfcSettings = onOpenNfcSettings,
                onShowNfcHelp = onShowNfcHelp,
            )
        }
        val incoming = state.incomingFile
        if (incoming != null && !incoming.completed) {
            item(key = "incoming") {
                IncomingFileCard(file = incoming, modifier = Modifier.animateItem())
            }
        }
        item(key = "outbox") {
            OutboxCard(
                mode = mode,
                outboxText = outboxText,
                outboxBytes = outboxBytes,
                file = state.outgoingFile,
                onTextChange = onTextChange,
                onPickFile = onPickFile,
                onClearFile = onClearOutgoingFile,
                onRestartFile = onRestartOutgoingFile,
            )
        }
        item(key = "received-header") {
            SectionHeader(
                title = "最近收到",
                action = if (state.history.isNotEmpty()) {
                    {
                        TextAction(
                            text = "清空",
                            onClick = onShowClearDialog,
                            color = MiuixTheme.colorScheme.onSurfaceSecondary,
                        )
                    }
                } else {
                    null
                },
            )
        }
        if (state.history.isEmpty()) {
            item(key = "empty") {
                EmptyHistoryCard()
            }
        } else {
            itemsIndexed(
                items = state.history,
                key = { index, entry -> "$index-${entry.time}-${entry.kind.key}" },
            ) { index, entry ->
                ReceivedCard(
                    entry = entry,
                    isLatest = index == 0,
                    onCopyText = onCopyText,
                    onOpenFile = onOpenFile,
                    onShareFile = onShareFile,
                    modifier = Modifier.animateItem(),
                )
            }
        }
        item(key = "footer") {
            FooterNote()
        }
    }
}

@Composable
private fun TieTieBackground(isDark: Boolean) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(if (isDark) Color(0xFF0D0D0F) else Color.White),
    )
}

@Composable
private fun StatusCard(
    state: TieTieUiState,
    onOpenNfcSettings: () -> Unit,
    onShowNfcHelp: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val dotColor by animateColorAsState(
        targetValue = when (state.statusTone) {
            StatusTone.ACCENT -> colors.primary
            StatusTone.DANGER -> colors.error
            StatusTone.NEUTRAL -> colors.onSurfaceSecondary
        },
        animationSpec = tween(220),
        label = "statusDot",
    )
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .background(dotColor, CircleShape),
            )
            Spacer(Modifier.width(10.dp))
            Crossfade(
                targetState = state.statusText.ifEmpty { "准备就绪" },
                modifier = Modifier.weight(1f),
                animationSpec = tween(160),
                label = "statusText",
            ) { text ->
                Text(
                    text = text,
                    style = MiuixTheme.textStyles.body1,
                    color = colors.onSurface,
                )
            }
            if (state.hasNfc && !state.nfcEnabled && !state.scanning) {
                Spacer(Modifier.width(6.dp))
                TextAction(text = "去设置", onClick = onOpenNfcSettings)
            } else if (state.nfcIssue != null && !state.scanning) {
                Spacer(Modifier.width(6.dp))
                TextAction(
                    text = "解决方法",
                    onClick = onShowNfcHelp,
                    color = colors.error,
                )
            }
        }
    }
}

@Composable
internal fun IncomingFileCard(file: IncomingFile, modifier: Modifier = Modifier) {
    val colors = MiuixTheme.colorScheme
    val fraction = if (file.totalSize > 0) {
        (file.receivedOffset.toFloat() / file.totalSize.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    GlassCard(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = MiuixIcons.Symbol.File.toImageVector(),
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = colors.primary,
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "正在接收",
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceSecondary,
                )
                Text(
                    text = file.name,
                    style = MiuixTheme.textStyles.body1,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = "${(fraction * 100).toInt()}%",
                style = MiuixTheme.textStyles.body1,
                color = colors.primary,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Spacer(Modifier.height(10.dp))
        ProgressBar(fraction = fraction)
        Spacer(Modifier.height(6.dp))
        Text(
            text = "${formatBytes(file.receivedOffset)} / ${formatBytes(file.totalSize)}",
            style = MiuixTheme.textStyles.footnote2,
            color = colors.onSurfaceSecondary,
        )
    }
}

@Suppress("DEPRECATION")
@Composable
internal fun OutboxCard(
    mode: OutboxMode,
    outboxText: String,
    outboxBytes: Int,
    file: OutgoingFile?,
    onTextChange: (String) -> Unit,
    onPickFile: () -> Unit,
    onClearFile: () -> Unit,
    onRestartFile: () -> Unit,
    editable: Boolean = true,
) {
    val colors = MiuixTheme.colorScheme
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        if (mode == OutboxMode.TEXT) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "文字",
                    style = MiuixTheme.textStyles.subtitle,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                val counterColor by animateColorAsState(
                    targetValue = if (outboxBytes >= Store.MAX_TEXT_BYTES - 512) colors.primary else colors.onSurfaceSecondary,
                    animationSpec = tween(180),
                    label = "counterColor",
                )
                Text(
                    text = "$outboxBytes / 16 KiB",
                    style = MiuixTheme.textStyles.footnote2,
                    color = counterColor,
                )
            }
            Spacer(Modifier.height(10.dp))
            MiuixTextField(
                value = outboxText,
                onValueChange = onTextChange,
                modifier = Modifier.fillMaxWidth(),
                label = "输入要发送的文字",
                useLabelAsPlaceholder = true,
                enabled = editable,
                textStyle = MiuixTheme.textStyles.body1,
                singleLine = false,
                minLines = 3,
                maxLines = 7,
            )
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = MiuixIcons.Symbol.File.toImageVector(),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = colors.primary,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "文件",
                    style = MiuixTheme.textStyles.subtitle,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (file != null) formatBytes(file.totalSize) else "不限大小",
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceSecondary,
                )
            }
            Spacer(Modifier.height(10.dp))

            if (file == null) {
                Button(
                    onClick = onPickFile,
                    enabled = editable,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = MiuixIcons.Symbol.UploadCloud.toImageVector(),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(text = "选择文件", style = MiuixTheme.textStyles.button)
                }
            } else {
                val fraction = if (file.totalSize > 0) {
                    (file.sentOffset.toFloat() / file.totalSize.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                }
                Text(
                    text = file.name,
                    style = MiuixTheme.textStyles.body1,
                    color = colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(10.dp))
                ProgressBar(fraction = fraction)
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (file.completed) {
                        "已全部发送"
                    } else {
                        "已发送 ${formatBytes(file.sentOffset)} / ${formatBytes(file.totalSize)} · ${(fraction * 100).toInt()}%"
                    },
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (file.completed) colors.primary else colors.onSurfaceSecondary,
                )
                Spacer(Modifier.height(12.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onPickFile,
                        enabled = editable,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(text = "更换文件", style = MiuixTheme.textStyles.button)
                    }
                    if (file.completed) {
                        TextButton(
                            text = "重发",
                            onClick = onRestartFile,
                            enabled = editable,
                        )
                    }
                    TextButton(
                        text = "移除",
                        onClick = onClearFile,
                        enabled = editable,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ReceivedCard(
    entry: HistoryEntry,
    isLatest: Boolean,
    onCopyText: (String) -> Unit,
    onOpenFile: (HistoryEntry) -> Unit,
    onShareFile: (HistoryEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    GlassCard(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = if (isLatest) 24.dp else 20.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = formatTime(entry.time),
                style = MiuixTheme.textStyles.footnote2,
                color = if (isLatest) colors.primary else colors.onSurfaceSecondary,
                fontWeight = if (isLatest) FontWeight.SemiBold else FontWeight.Normal,
                modifier = Modifier.weight(1f),
            )
            if (entry.kind == HistoryKind.TEXT) {
                val bytes = remember(entry.text) { Utf8.byteLength(entry.text) }
                Text(
                    text = if (bytes == 0) "空内容" else "文字 · ${formatBytes(bytes.toLong())}",
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceSecondary,
                )
                if (entry.text.isNotEmpty()) {
                    TextAction(text = "复制", onClick = { onCopyText(entry.text) })
                }
            } else {
                Text(
                    text = "文件 · ${formatBytes(entry.fileSize)}",
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceSecondary,
                )
            }
        }

        if (entry.kind == HistoryKind.TEXT) {
            if (entry.text.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                SelectionContainer {
                    Text(
                        text = entry.text,
                        style = MiuixTheme.textStyles.body1,
                        color = colors.onSurface,
                    )
                }
            }
        } else {
            val fileAvailable = remember(entry.filePath) {
                entry.filePath?.let { File(it).isFile } == true
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = MiuixIcons.Symbol.File.toImageVector(),
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                        tint = colors.onPrimaryContainer,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entry.fileName.ifEmpty { "file" },
                        style = MiuixTheme.textStyles.body1,
                        color = colors.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = if (fileAvailable) {
                            formatBytes(entry.fileSize)
                        } else {
                            "文件已不存在"
                        },
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceSecondary,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = { onOpenFile(entry) },
                    enabled = fileAvailable,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(text = "打开", style = MiuixTheme.textStyles.button)
                }
                GlassDialogButton(
                    onClick = { onShareFile(entry) },
                    enabled = fileAvailable,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(text = "分享", style = MiuixTheme.textStyles.button)
                }
            }
        }
    }
}

@Composable
internal fun EmptyHistoryCard() {
    val colors = MiuixTheme.colorScheme
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
    ) {
        Text(
            text = "还没有收到内容",
            style = MiuixTheme.textStyles.body2,
            color = colors.onSurfaceSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun FooterNote() {
    val device = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim()
    Text(
        text = "v${BuildConfig.VERSION_NAME} · $device",
        style = MiuixTheme.textStyles.footnote2,
        color = MiuixTheme.colorScheme.onSurfaceSecondary,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
    )
}

@Composable
internal fun SectionHeader(title: String, action: (@Composable () -> Unit)? = null) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MiuixTheme.textStyles.subtitle,
            color = MiuixTheme.colorScheme.onSurface,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
        )
        action?.invoke()
    }
}

@Composable
internal fun TextAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    color: Color = MiuixTheme.colorScheme.primary,
) {
    Text(
        text = text,
        color = color,
        style = MiuixTheme.textStyles.body2,
        fontWeight = FontWeight.Medium,
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

@Composable
internal fun ProgressBar(fraction: Float, modifier: Modifier = Modifier) {
    val colors = MiuixTheme.colorScheme
    val animated by animateFloatAsState(
        targetValue = fraction.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 420, easing = FastOutSlowInEasing),
        label = "progress",
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(8.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(colors.surfaceContainerHigh),
    ) {
        if (animated > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(animated)
                    .clip(RoundedCornerShape(4.dp))
                    .background(colors.primary),
            )
        }
    }
}

@Composable
private fun TapActionBar(
    scanning: Boolean,
    exchanging: Boolean,
    enabled: Boolean,
    style: GlassStyle,
    backdrop: Backdrop?,
    onTap: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val active = scanning && !exchanging
    val fabState = when {
        exchanging -> 2
        scanning -> 1
        else -> 0
    }
    val fillColor by animateColorAsState(
        targetValue = if (active) colors.surfaceContainerHigh else colors.primary,
        animationSpec = tween(200),
        label = "fabFill",
    )
    val fabAlpha by animateFloatAsState(
        targetValue = if (!enabled || exchanging) 0.55f else 1f,
        animationSpec = tween(180),
        label = "fabAlpha",
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier.size(82.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (active) {
                val transition = rememberInfiniteTransition(label = "scanPulse")
                val pulse by transition.animateFloat(
                    initialValue = 0f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(1500, easing = FastOutSlowInEasing),
                        repeatMode = RepeatMode.Restart,
                    ),
                    label = "scanPulseProgress",
                )
                Box(
                    modifier = Modifier
                        .size(82.dp)
                        .graphicsLayer {
                            val scale = 1f + pulse * 0.22f
                            scaleX = scale
                            scaleY = scale
                            alpha = (1f - pulse) * 0.38f
                        }
                        .background(colors.primary, CircleShape),
                )
            }
            GlassFloatingActionButton(
                onClick = {
                    if (!exchanging && enabled) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onTap()
                    }
                },
                modifier = Modifier.alpha(fabAlpha),
                backdrop = backdrop,
                style = style,
                size = 82.dp,
                fill = fillColor,
                content = {
                    Crossfade(
                        targetState = fabState,
                        animationSpec = tween(140),
                        label = "fabState",
                    ) { s ->
                        val contentColor = if (s == 1) colors.onSurface else colors.onPrimary
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            if (s == 1) {
                                Icon(
                                    imageVector = MiuixIcons.Symbol.Close1.toImageVector(),
                                    contentDescription = null,
                                    modifier = Modifier.size(24.dp),
                                    tint = contentColor,
                                )
                            } else {
                                Icon(
                                    painter = painterResource(R.drawable.ic_nfc),
                                    contentDescription = null,
                                    modifier = Modifier.size(24.dp),
                                    tint = contentColor,
                                )
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = when (s) {
                                    2 -> "交换中"
                                    1 -> "取消"
                                    else -> "去贴"
                                },
                                color = contentColor,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun NfcHelpDialog(
    show: Boolean,
    issue: NfcIssue?,
    backdrop: Backdrop?,
    onDismiss: () -> Unit,
    onOpenNfcSettings: () -> Unit,
) {
    if (issue == null) return
    val colors = MiuixTheme.colorScheme
    GlassDialog(
        show = show,
        onDismissRequest = onDismiss,
        backdrop = backdrop,
        title = "对方钱包抢了 NFC",
        summary = when (issue) {
            NfcIssue.PEER_WALLET_6A82 ->
                "对方的钱包或门禁卡先应答了，NekoShare 的请求没送到。"
            NfcIssue.PEER_MIFARE_NO_ISODEP ->
                "对方在用门禁卡模式应答，NekoShare 连不上。"
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "让对方手机改一下钱包：",
                style = MiuixTheme.textStyles.subtitle,
                color = colors.onSurface,
            )
            Text(
                text = "· 钱包里取消门禁卡、公交卡的默认卡\n" +
                    "· 系统 NFC 的默认钱包改成「使用 HCE 钱包」，或在「触碰付款」里切走钱包\n" +
                    "· 关掉快速分享里的「轻触分享」",
                style = MiuixTheme.textStyles.body2,
                color = colors.onSurfaceVariantSummary,
            )
            Text(
                text = "改完回来再点「去贴」。",
                style = MiuixTheme.textStyles.body2,
                color = colors.onSurfaceVariantSummary,
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GlassDialogButton(
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            ) {
                Text(text = "知道了", style = MiuixTheme.textStyles.button)
            }
            GlassDialogButton(
                onClick = onOpenNfcSettings,
                modifier = Modifier.weight(1f),
                role = GlassDialogButtonRole.Primary,
            ) {
                Text(text = "NFC 设置", style = MiuixTheme.textStyles.button)
            }
        }
    }
}

@Composable
internal fun ClearHistoryDialog(
    show: Boolean,
    backdrop: Backdrop?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    GlassDialog(
        show = show,
        onDismissRequest = onDismiss,
        backdrop = backdrop,
        title = "清空记录？",
        summary = "本机收到的文字、文件和未完成的接收进度都会被删除，无法恢复。",
    ) {
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton(
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            ) {
                Text(text = "取消", style = MiuixTheme.textStyles.button)
            }
            GlassDialogButton(
                onClick = onConfirm,
                modifier = Modifier.weight(1f),
                role = GlassDialogButtonRole.Primary,
            ) {
                Text(text = "清空", style = MiuixTheme.textStyles.button)
            }
        }
    }
}
