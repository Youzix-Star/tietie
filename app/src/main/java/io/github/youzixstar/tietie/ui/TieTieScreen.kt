package io.github.youzixstar.tietie.ui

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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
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
        val listState = rememberLazyListState()
        var showClearDialog by remember { mutableStateOf(false) }
        var showAboutDialog by remember { mutableStateOf(false) }
        var outboxText by rememberSaveable { mutableStateOf(initialOutboxText) }
        val outboxBytes = remember(outboxText) { Utf8.byteLength(outboxText) }
        val canScrollBackward = remember(listState, scrollBehavior) {
            derivedStateOf { listState.canScrollBackward || scrollBehavior.state.overscrollOffset < -1f }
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
                        isContentScrolled = canScrollBackward.value,
                        expandable = true,
                        progressiveBlur = true,
                        backdrop = contentBackdrop,
                        scrollBehavior = scrollBehavior,
                        style = glassStyle,
                        actions = {
                            GlassIconButton(onClick = { showAboutDialog = true }) {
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
                                selectedIndex = if (state.outboxMode == OutboxMode.FILE) 1 else 0,
                                onSelect = { index ->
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
                                IncomingFileCard(incoming)
                            }
                        }
                        item(key = "outbox-header") {
                            SectionHeader(title = "我要传出的内容")
                        }
                        item(key = "outbox") {
                            OutboxCard(
                                mode = state.outboxMode,
                                outboxText = outboxText,
                                outboxBytes = outboxBytes,
                                file = state.outgoingFile,
                                onTextChange = { raw ->
                                    val limited = Utf8.truncate(raw, Store.MAX_TEXT_BYTES)
                                    outboxText = limited
                                    onOutboxTextChange(limited)
                                },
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
                                            onClick = { showClearDialog = true },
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
                                )
                            }
                        }
                        item(key = "footer") {
                            FooterNote()
                        }
                    }
                }
            }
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
    val dotColor = when (state.statusTone) {
        StatusTone.ACCENT -> colors.primary
        StatusTone.DANGER -> colors.error
        StatusTone.NEUTRAL -> colors.onSurfaceSecondary
    }
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Box(
                modifier = Modifier
                    .padding(top = 6.dp)
                    .size(10.dp)
                    .background(dotColor, CircleShape),
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = state.statusText.ifEmpty { "准备就绪" },
                    style = MiuixTheme.textStyles.body1,
                    color = colors.onSurface,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "两台都打开贴贴，一台点「去贴」\n然后背靠背贴紧",
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceSecondary,
                )
                if (state.hasNfc && !state.nfcEnabled && !state.scanning) {
                    Spacer(Modifier.height(4.dp))
                    TextAction(text = "打开系统 NFC 设置", onClick = onOpenNfcSettings)
                }
                if (!state.hasNfc) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "没有 NFC 硬件时无法使用贴贴。",
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun IncomingFileCard(file: IncomingFile) {
    val colors = MiuixTheme.colorScheme
    val fraction = if (file.totalSize > 0) {
        (file.receivedOffset.toFloat() / file.totalSize.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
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
                    text = "正在接收文件",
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
            text = "${formatBytes(file.receivedOffset)} / ${formatBytes(file.totalSize)} · 再贴一次继续",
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
                Text(
                    text = "$outboxBytes / 16 KiB",
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (outboxBytes >= Store.MAX_TEXT_BYTES - 512) colors.primary else colors.onSurfaceSecondary,
                )
            }
            Spacer(Modifier.height(10.dp))
            MiuixTextField(
                value = outboxText,
                onValueChange = onTextChange,
                modifier = Modifier.fillMaxWidth(),
                label = "写点什么，贴一下传过去…",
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
                if (file != null) {
                    Text(
                        text = formatBytes(file.totalSize),
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceSecondary,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))

            if (file == null) {
                Text(
                    text = "选择任意文件（最大 512 MiB）。每贴一次传 32 KiB，大文件会自动续传，多贴几次即可。",
                    style = MiuixTheme.textStyles.body2,
                    color = colors.onSurfaceSecondary,
                )
                Spacer(Modifier.height(12.dp))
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
                        "已全部发出 · ${formatBytes(file.totalSize)}"
                    } else {
                        "已发出 ${formatBytes(file.sentOffset)} / ${formatBytes(file.totalSize)} · ${(fraction * 100).toInt()}%"
                    },
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (file.completed) colors.primary else colors.onSurfaceSecondary,
                )
                Spacer(Modifier.height(12.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = if (file.completed) onRestartFile else onPickFile,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = if (file.completed) "重新发送" else "更换文件",
                            style = MiuixTheme.textStyles.button,
                        )
                    }
                    if (!file.completed) {
                        TextAction(
                            text = "移除",
                            onClick = onClearFile,
                            color = colors.onSurfaceSecondary,
                            modifier = Modifier.padding(horizontal = 8.dp),
                        )
                    }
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
) {
    val colors = MiuixTheme.colorScheme
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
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
                    Spacer(Modifier.width(6.dp))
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
        Spacer(Modifier.height(8.dp))

        if (entry.kind == HistoryKind.TEXT) {
            if (entry.text.isEmpty()) {
                Text(
                    text = "（对方没有写内容，只完成了一次贴贴）",
                    style = MiuixTheme.textStyles.body2,
                    color = colors.onSurfaceSecondary,
                )
            } else {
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
                            "${formatBytes(entry.fileSize)} · 文件已不在本机"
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
            text = "还没有收到内容。\n两台手机都打开贴贴，一台点「去贴」，贴一下试试。",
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
        text = "v${BuildConfig.VERSION_NAME} · 明文传输，请勿发送密码或密钥\n收到的文件仅保存在本机应用私有目录",
        style = MiuixTheme.textStyles.footnote2,
        color = MiuixTheme.colorScheme.onSurfaceSecondary,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 10.dp),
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
    val safeFraction = fraction.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(8.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(colors.surfaceContainerHigh),
    ) {
        if (safeFraction > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(safeFraction)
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
    val label = when {
        exchanging -> "交换中"
        scanning -> "取消"
        else -> "去贴"
    }
    val contentColor = if (scanning && !exchanging) colors.onSurface else colors.onPrimary
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .padding(top = 6.dp, bottom = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        GlassFloatingActionButton(
            onClick = { if (!exchanging && enabled) onTap() },
            modifier = Modifier.alpha(if (!enabled || exchanging) 0.55f else 1f),
            backdrop = backdrop,
            style = style,
            size = 82.dp,
            fill = if (scanning) colors.surfaceContainerHigh else colors.primary,
            content = {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    if (scanning && !exchanging) {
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
                        text = label,
                        color = contentColor,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            },
        )
    }
}

@Composable
private fun ClearHistoryDialog(
    show: Boolean,
    backdrop: Backdrop?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    GlassDialog(
        show = show,
        onDismissRequest = onDismiss,
        backdrop = backdrop,
        title = "清空记录？",
        summary = "会删除本机收到的全部文字、文件和未完成的接收进度，不影响对方手机。",
    ) {
        Text(
            text = "已保存在本机应用私有目录里的收到文件也会一并删除，删除后无法恢复。",
            style = MiuixTheme.textStyles.body2,
            color = colors.onSurfaceSecondary,
        )
        Spacer(Modifier.height(14.dp))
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
        summary = "v${BuildConfig.VERSION_NAME} · NFC 双向交换 · 无网络 · 无蓝牙",
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "碰一下，两台 Android 手机就能交换各自的一段文字或一个文件。整条链路只靠 NFC HCE + 读卡模式，不需要网络、蓝牙或服务器。",
                style = MiuixTheme.textStyles.body2,
                color = colors.onSurface,
            )
            Text(
                text = "文件按每次 32 KiB 分片，一次贴贴双向各传一片；双方自动确认进度，大文件多贴几次即可传完。收到的文件保存在本机应用私有目录，可在记录里打开或分享。",
                style = MiuixTheme.textStyles.body2,
                color = colors.onSurface,
            )
            Text(
                text = "明文传输，没有加密与身份认证；不要用它传密码、验证码或密钥。iPhone 目前不能使用。",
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
