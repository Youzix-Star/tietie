package io.github.youzixstar.tietie.ui

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import io.github.youzixstar.tietie.BuildConfig
import io.github.youzixstar.tietie.TieTieUiState
import io.github.youzixstar.tietie.qrxfer.QrSettings
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.material.GlassStyle
import top.yukonga.miuix.kmp.nav.transition.navTransitionSource
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

@Composable
internal fun MoreScreen(
    state: TieTieUiState,
    currentMode: TransferMode,
    isDark: Boolean,
    glassStyle: GlassStyle,
    pageBackdrop: Backdrop?,
    onBack: () -> Unit,
    onSelectMode: (TransferMode) -> Unit,
    onChunkKbChange: (Int) -> Unit,
    onQrFrameBytesChange: (Int) -> Unit,
    onQrFpsChange: (Int) -> Unit,
    onMonetChange: (Boolean) -> Unit,
    onAutoUpdateChange: (Boolean) -> Unit,
    onOpenAbout: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val listState = rememberLazyListState()
    val scrollBehavior = MiuixScrollBehavior()
    val moreBackdrop = rememberTieTieBackdrop()
    val monetSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val qrEditable = !state.qr.running
    var showChunkDialog by remember { mutableStateOf(false) }
    var showFrameDialog by remember { mutableStateOf(false) }
    var showFpsDialog by remember { mutableStateOf(false) }
    val scrolled by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0
        }
    }
    // 每个列表项作为 Miuix 组件展开转场的来源，绑定到对应的独立模式页。
    fun expansionSource(mode: TransferMode): Modifier = Modifier
        .fillMaxWidth()
        .navTransitionSource(
            route = TieTieRoute.Mode(mode.name),
            cornerRadius = 0.dp,
            containerColor = colors.surfaceContainer,
            sourceKey = "more-mode-${mode.name}",
        )

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                GlassTopAppBar(
                    title = "更多",
                    isContentScrolled = scrolled,
                    expandable = true,
                    progressiveBlur = true,
                    backdrop = moreBackdrop,
                    scrollBehavior = scrollBehavior,
                    style = glassStyle,
                    navigationIcon = {
                        GlassIconButton(onClick = onBack) {
                            Icon(
                                imageVector = MiuixIcons.Symbol.ChevronBackward.toImageVector(),
                                contentDescription = "返回",
                                modifier = Modifier.size(24.dp),
                                tint = colors.onSurface,
                            )
                        }
                    },
                )
            },
            bottomBar = {
                TransferModeBar(
                    mode = currentMode,
                    backdrop = moreBackdrop,
                    style = glassStyle,
                    moreSelected = true,
                    onSelect = onSelectMode,
                    onOpenMore = {},
                )
            },
            ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .layerBackdropIfAvailable(moreBackdrop),
            ) {
                TieTieBackground(isDark = isDark)
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .overScrollVertical()
                        .nestedScroll(scrollBehavior.nestedScrollConnection),
                    contentPadding = PaddingValues(
                        top = innerPadding.calculateTopPadding() + 8.dp,
                        bottom = innerPadding.calculateBottomPadding() + 24.dp,
                    ),
                ) {
                    item(key = "modes-title") {
                        SmallTitle("其他传输方式")
                    }
                    item(key = "modes") {
                        GlassCard(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 12.dp),
                            cornerRadius = 18.dp,
                        ) {
                            ModeEntry(
                                title = "声波传输",
                                summary = "4-FSK 声波",
                                current = currentMode == TransferMode.AUDIO,
                                sourceModifier = expansionSource(TransferMode.AUDIO),
                                onClick = { onSelectMode(TransferMode.AUDIO) },
                            )
                            ModeEntry(
                                title = "动态二维码",
                                summary = "屏幕对相机",
                                current = currentMode == TransferMode.QR,
                                sourceModifier = expansionSource(TransferMode.QR),
                                onClick = { onSelectMode(TransferMode.QR) },
                            )
                            ModeEntry(
                                title = "互传联盟",
                                summary = "MTA / CatShare v1",
                                current = currentMode == TransferMode.MTA,
                                sourceModifier = expansionSource(TransferMode.MTA),
                                onClick = { onSelectMode(TransferMode.MTA) },
                            )
                        }
                    }
                    item(key = "settings-title") {
                        SmallTitle("设置")
                    }
                    item(key = "settings") {
                        GlassCard(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 12.dp),
                            cornerRadius = 18.dp,
                        ) {
                            BasicComponent(
                                title = "单次传输大小",
                                summary = "${state.chunkKb} KB / 次",
                                onClick = { showChunkDialog = true },
                            )
                            BasicComponent(
                                title = "每帧字节",
                                summary = "${state.qr.frameBytes} B",
                                enabled = qrEditable,
                                onClick = { showFrameDialog = true },
                            )
                            BasicComponent(
                                title = "帧率",
                                summary = "${state.qr.fps} fps",
                                enabled = qrEditable,
                                onClick = { showFpsDialog = true },
                            )
                            BasicComponent(
                                title = "Monet 颜色",
                                summary = if (monetSupported) "跟随系统壁纸取色" else "需要 Android 12",
                                enabled = monetSupported,
                                onClick = { onMonetChange(!state.monet) },
                                endActions = {
                                    Switch(
                                        checked = monetSupported && state.monet,
                                        onCheckedChange = { onMonetChange(it) },
                                        enabled = monetSupported,
                                    )
                                },
                            )
                            BasicComponent(
                                title = "自动检查更新",
                                onClick = { onAutoUpdateChange(!state.autoUpdate) },
                                endActions = {
                                    Switch(
                                        checked = state.autoUpdate,
                                        onCheckedChange = { onAutoUpdateChange(it) },
                                    )
                                },
                            )
                            BasicComponent(
                                title = "关于",
                                summary = "v${BuildConfig.VERSION_NAME}",
                                onClick = onOpenAbout,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showChunkDialog) {
        CustomChunkDialog(
            currentKb = state.chunkKb,
            backdrop = pageBackdrop,
            onDismiss = { showChunkDialog = false },
            onConfirm = { kb ->
                showChunkDialog = false
                onChunkKbChange(kb)
            },
        )
    }
    if (showFrameDialog) {
        OptionDialog(
            title = "每帧字节",
            options = QrSettings.FRAME_BYTES_OPTIONS.map { "$it B" },
            selectedIndex = QrSettings.FRAME_BYTES_OPTIONS.indexOf(state.qr.frameBytes),
            backdrop = pageBackdrop,
            onDismiss = { showFrameDialog = false },
            onSelect = { index -> onQrFrameBytesChange(QrSettings.FRAME_BYTES_OPTIONS[index]) },
        )
    }
    if (showFpsDialog) {
        OptionDialog(
            title = "帧率",
            options = QrSettings.FPS_OPTIONS.map { "$it fps" },
            selectedIndex = QrSettings.FPS_OPTIONS.indexOf(state.qr.fps),
            backdrop = pageBackdrop,
            onDismiss = { showFpsDialog = false },
            onSelect = { index -> onQrFpsChange(QrSettings.FPS_OPTIONS[index]) },
        )
    }
}

@Composable
private fun ModeEntry(
    title: String,
    summary: String,
    current: Boolean,
    sourceModifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    BasicComponent(
        modifier = sourceModifier,
        title = title,
        summary = summary,
        onClick = onClick,
        endActions = {
            if (current) {
                Text(
                    text = "当前",
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.primary,
                )
            }
        },
    )
}

@Composable
private fun OptionDialog(
    title: String,
    options: List<String>,
    selectedIndex: Int,
    backdrop: Backdrop?,
    onDismiss: () -> Unit,
    onSelect: (Int) -> Unit,
) {
    GlassDialog(
        show = true,
        onDismissRequest = onDismiss,
        backdrop = backdrop,
        title = title,
        onDismissFinished = onDismiss,
    ) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            options.forEachIndexed { index, label ->
                BasicComponent(
                    title = label,
                    summary = if (index == selectedIndex) "当前" else null,
                    onClick = {
                        onSelect(index)
                        onDismiss()
                    },
                )
            }
        }
    }
}
