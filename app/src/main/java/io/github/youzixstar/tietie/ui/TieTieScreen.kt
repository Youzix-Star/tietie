package io.github.youzixstar.tietie.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.Text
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
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.File
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.UploadCloud
import top.yukonga.miuix.kmp.material.GlassDefaults
import top.yukonga.miuix.kmp.material.GlassStyle
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import java.io.File
import io.github.youzixstar.tietie.BuildConfig
import io.github.youzixstar.tietie.HistoryEntry
import io.github.youzixstar.tietie.HistoryKind
import io.github.youzixstar.tietie.OutboxMode
import io.github.youzixstar.tietie.OutgoingFile
import io.github.youzixstar.tietie.R
import io.github.youzixstar.tietie.StatusTone
import io.github.youzixstar.tietie.Store
import io.github.youzixstar.tietie.TieTieUiState
import io.github.youzixstar.tietie.formatBytes
import io.github.youzixstar.tietie.formatTime
import io.github.youzixstar.tietie.protocol.IncomingFile
import io.github.youzixstar.tietie.protocol.Utf8
import kotlinx.coroutines.launch

@Composable
fun TieTieApp(
    state: TieTieUiState,
    initialOutboxText: String,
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
) {
    TieTieTheme {
        val colors = MiuixTheme.colorScheme
        val isDark = isSystemInDarkTheme()
        val glassStyle = remember(isDark) { GlassDefaults.style(isDark) }
        val contentBackdrop = rememberLayerBackdrop()
        val pageBackdrop = rememberLayerBackdrop()
        val scrollBehavior = MiuixScrollBehavior()
        val textListState = rememberLazyListState()
        val fileListState = rememberLazyListState()
        val pagerState = rememberPagerState(
            initialPage = if (state.outboxMode == OutboxMode.FILE) 1 else 0,
            pageCount = { 2 },
        )
        val scope = rememberCoroutineScope()
        val focusManager = LocalFocusManager.current
        val haptic = LocalHapticFeedback.current

        var showClearDialog by remember { mutableStateOf(false) }
        var showAboutDialog by remember { mutableStateOf(false) }
        var outboxText by rememberSaveable { mutableStateOf(initialOutboxText) }
        val outboxBytes = remember(outboxText) { Utf8.byteLength(outboxText) }

        val canScrollBackward by remember(pagerState, textListState, fileListState, scrollBehavior) {
            derivedStateOf {
                val active = if (pagerState.currentPage == 0) textListState else fileListState
                active.canScrollBackward || scrollBehavior.state.overscrollOffset < -1f
            }
        }

        // 滑动停稳后才把当前页写回 Store，避免拖动中途频繁落盘。
        LaunchedEffect(pagerState) {
            snapshotFlow { pagerState.settledPage }.collect { page ->
                onModeSelected(if (page == 1) OutboxMode.FILE else OutboxMode.TEXT)
                if (page == 1) focusManager.clearFocus()
            }
        }

        // 外层 Scaffold 只作为根宿主承载对话框，保证对话框绘制在页面的
        // layerBackdrop 之外；否则玻璃底板会采样到自己所在的录制层而失效。
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
        ) {
            Scaffold(
                modifier = Modifier
                    .fillMaxSize()
                    .layerBackdrop(pageBackdrop),
                containerColor = Color.Transparent,
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                topBar = {
                    GlassTopAppBar(
                        title = "贴贴",
                        isContentScrolled = canScrollBackward,
                        expandable = true,
                        progressiveBlur = true,
                        backdrop = contentBackdrop,
                        scrollBehavior = scrollBehavior,
                        style = glassStyle,
                        actions = {
                            GlassIconButton(onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                showAboutDialog = true
                            }) {
                                Icon(
                                    imageVector = MiuixIcons.Symbol.Info.toImageVector(),
                                    contentDescription = "关于贴贴",
                                    modifier = Modifier.size(24.dp),
                                    tint = colors.onSurface,
                                )
                            }
                        },
                        bottomContent = {
                            GlassSegmentedTabRow(
                                tabs = listOf("文字", "文件"),
                                selectedIndex = pagerState.currentPage,
                                onSelect = { index ->
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    if (index == 1) focusManager.clearFocus()
                                    scope.launch { pagerState.animateScrollToPage(index) }
                                    onModeSelected(if (index == 1) OutboxMode.FILE else OutboxMode.TEXT)
                                },
                                backdrop = contentBackdrop,
                                style = glassStyle,
                                modifier = Modifier
                                    .padding(horizontal = 24.dp)
                                    .padding(top = 2.dp, bottom = 12.dp),
                            )
                        },
                    )
                },
                bottomBar = {
                    TapActionBar(
                        scanning = state.scanning,
                        exchanging = state.exchanging,
                        enabled = state.hasNfc,
                        style = glassStyle,
                        backdrop = contentBackdrop,
                        onTap = onTapAction,
                    )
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
                AboutDialog(
                    show = showAboutDialog,
                    backdrop = pageBackdrop,
                    onDismiss = { showAboutDialog = false },
                )

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .layerBackdrop(contentBackdrop),
                ) {
                    TieTieBackground(isDark = isDark)
                    HorizontalPager(
                        state = pagerState,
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
                                val limited = Utf8.truncate(raw, Store.MAX_TEXT_BYTES)
                                outboxText = limited
                                onOutboxTextChange(limited)
                            },
                            onPickFile = onPickFile,
                            onClearOutgoingFile = onClearOutgoingFile,
                            onRestartOutgoingFile = onRestartOutgoingFile,
                            onShowClearDialog = { showClearDialog = true },
                            onOpenFile = onOpenFile,
                            onShareFile = onShareFile,
                            onCopyText = onCopyText,
                            onOpenNfcSettings = onOpenNfcSettings,
                        )
                    }
                }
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
            StatusCard(state = state, onOpenNfcSettings = onOpenNfcSettings)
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
    val top = if (isDark) Color(0xFF090B10) else Color(0xFFF4F6EE)
    val middle = if (isDark) Color(0xFF10161B) else Color(0xFFEDF2F8)
    val bottom = if (isDark) Color(0xFF0A0E0C) else Color(0xFFF8F3EA)

    Canvas(modifier = Modifier.fillMaxSize()) {
        drawRect(
            brush = Brush.linearGradient(
                colors = listOf(top, middle, bottom),
                start = Offset.Zero,
                end = Offset(size.width, size.height),
            ),
        )

        val radius1 = size.width * 0.9f
        val center1 = Offset(size.width * 0.08f, size.height * 0.14f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    if (isDark) Color(0x66B8F000) else Color(0x77CDEB6B),
                    Color.Transparent,
                ),
                center = center1,
                radius = radius1,
            ),
            radius = radius1,
            center = center1,
        )

        val radius2 = size.width * 0.8f
        val center2 = Offset(size.width * 0.96f, size.height * 0.46f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    if (isDark) Color(0x5532C7B4) else Color(0x66A7D7E8),
                    Color.Transparent,
                ),
                center = center2,
                radius = radius2,
            ),
            radius = radius2,
            center = center2,
        )

        val radius3 = size.width * 0.95f
        val center3 = Offset(size.width * 0.18f, size.height * 0.92f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    if (isDark) Color(0x407A5CFF) else Color(0x55F0B6CC),
                    Color.Transparent,
                ),
                center = center3,
                radius = radius3,
            ),
            radius = radius3,
            center = center3,
        )
    }
}

@Composable
private fun StatusCard(state: TieTieUiState, onOpenNfcSettings: () -> Unit) {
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
            }
        }
    }
}

@Composable
private fun IncomingFileCard(file: IncomingFile, modifier: Modifier = Modifier) {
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
private fun OutboxCard(
    mode: OutboxMode,
    outboxText: String,
    outboxBytes: Int,
    file: OutgoingFile?,
    onTextChange: (String) -> Unit,
    onPickFile: () -> Unit,
    onClearFile: () -> Unit,
    onRestartFile: () -> Unit,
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
                    text = if (file != null) formatBytes(file.totalSize) else "最大 512 MiB",
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceSecondary,
                )
            }
            Spacer(Modifier.height(10.dp))

            if (file == null) {
                Button(
                    onClick = onPickFile,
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
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(
                        onClick = onPickFile,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(text = "更换文件", style = MiuixTheme.textStyles.button)
                    }
                    if (file.completed) {
                        TextAction(
                            text = "重发",
                            onClick = onRestartFile,
                            color = colors.onSurfaceSecondary,
                        )
                    }
                    TextAction(
                        text = "移除",
                        onClick = onClearFile,
                        color = colors.onSurfaceSecondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun ReceivedCard(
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
private fun EmptyHistoryCard() {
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
    Text(
        text = "v${BuildConfig.VERSION_NAME} · 明文传输，勿发密码或密钥",
        style = MiuixTheme.textStyles.footnote2,
        color = MiuixTheme.colorScheme.onSurfaceSecondary,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
    )
}

@Composable
private fun SectionHeader(title: String, action: (@Composable () -> Unit)? = null) {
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
private fun TextAction(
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
private fun ProgressBar(fraction: Float, modifier: Modifier = Modifier) {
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
    backdrop: Backdrop,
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
            .navigationBarsPadding()
            .imePadding()
            .padding(top = 6.dp, bottom = 14.dp),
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
private fun ClearHistoryDialog(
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

@Composable
private fun AboutDialog(
    show: Boolean,
    backdrop: Backdrop?,
    onDismiss: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    GlassDialog(
        show = show,
        onDismissRequest = onDismiss,
        backdrop = backdrop,
        title = "关于贴贴",
        summary = "v${BuildConfig.VERSION_NAME}",
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "两台 Android 手机贴在一起，就能交换文字或文件。只使用 NFC，不需要网络和蓝牙。",
                style = MiuixTheme.textStyles.body2,
                color = colors.onSurface,
            )
            Text(
                text = "大文件每贴一次续传 32 KiB；收到的文件保存在应用私有目录，可在记录里打开或分享。",
                style = MiuixTheme.textStyles.body2,
                color = colors.onSurface,
            )
            Text(
                text = "明文传输，勿发送密码、验证码或密钥。iPhone 不支持。",
                style = MiuixTheme.textStyles.body2,
                color = colors.onSurfaceSecondary,
            )
        }
        Spacer(Modifier.height(14.dp))
        GlassDialogButton(
            onClick = onDismiss,
            modifier = Modifier.fillMaxWidth(),
            role = GlassDialogButtonRole.Primary,
        ) {
            Text(text = "知道了", style = MiuixTheme.textStyles.button)
        }
    }
}
