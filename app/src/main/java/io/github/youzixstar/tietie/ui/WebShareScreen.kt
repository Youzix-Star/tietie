package io.github.youzixstar.tietie.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.youzixstar.tietie.HistoryEntry
import io.github.youzixstar.tietie.LanRole
import io.github.youzixstar.tietie.OutboxMode
import io.github.youzixstar.tietie.StatusTone
import io.github.youzixstar.tietie.Store
import io.github.youzixstar.tietie.TieTieUiState
import io.github.youzixstar.tietie.WebUiState
import io.github.youzixstar.tietie.formatBytes
import io.github.youzixstar.tietie.lansend.formatLanSpeed
import io.github.youzixstar.tietie.protocol.Utf8
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.TabRow
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Computer
import top.yukonga.miuix.kmp.icon.symbol.UploadCloud
import top.yukonga.miuix.kmp.material.GlassStyle
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import java.util.Locale

class WebActions(
    val onRoleChange: (LanRole) -> Unit,
    val onToggle: () -> Unit,
    val onTabActive: (Boolean) -> Unit,
)

@Composable
internal fun WebSendPage(
    state: TieTieUiState,
    listState: LazyListState,
    scrollBehavior: ScrollBehavior,
    innerPadding: PaddingValues,
    outboxBytes: Int,
    backdrop: Backdrop?,
    glassStyle: GlassStyle,
    actions: WebActions,
    webState: WebUiState,
    onOutboxTextChange: (String) -> Unit,
    onModeSelected: (OutboxMode) -> Unit,
    onPickFile: () -> Unit,
    onClearOutgoingFile: () -> Unit,
    onRestartOutgoingFile: () -> Unit,
    onCopyUrl: (String) -> Unit,
    onOpenReceive: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val focusManager = LocalFocusManager.current
    val web = webState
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
            WebStatusCard(web)
        }
        item(key = "address") {
            WebAddressCard(web, onCopyUrl)
        }
        if (web.running || web.transferTotal > 0L) {
            item(key = "metrics") {
                WebMetricsCard(web)
            }
        }
        item(key = "mode") {
            val tabs = listOf("文字", "文件")
            val selected = if (state.outboxMode == OutboxMode.FILE) 1 else 0
            val onSelect: (Int) -> Unit = { index ->
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                if (!web.running) {
                    if (index == 1) focusManager.clearFocus()
                    onModeSelected(if (index == 1) OutboxMode.FILE else OutboxMode.TEXT)
                }
            }
            if (backdrop != null) {
                GlassSegmentedTabRow(
                    tabs = tabs,
                    selectedIndex = selected,
                    onSelect = onSelect,
                    backdrop = backdrop,
                    style = glassStyle,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                TabRow(
                    tabs = tabs,
                    selectedTabIndex = selected,
                    onTabSelected = onSelect,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        item(key = "outbox") {
            OutboxCard(
                mode = state.outboxMode,
                outboxText = state.outboxText,
                outboxBytes = outboxBytes,
                file = state.outgoingFile,
                onTextChange = { raw ->
                    onOutboxTextChange(Utf8.truncate(raw, Store.MAX_TEXT_BYTES))
                },
                onPickFile = onPickFile,
                onClearFile = onClearOutgoingFile,
                onRestartFile = onRestartOutgoingFile,
                editable = !web.running,
            )
        }
        if (state.history.isNotEmpty()) {
            item(key = "recent") {
                WebRecentCard(
                    count = state.history.size,
                    latest = state.history.first().let { entry ->
                        when (entry.kind.key) {
                            "text" -> "文字"
                            else -> entry.fileName.ifEmpty { entry.kind.key }
                        }
                    },
                    onClick = onOpenReceive,
                )
            }
        }
        item(key = "hint") {
            WebHintCard(
                title = "浏览器接收",
                text = "同一 Wi-Fi 打开上方地址，无需安装 App。",
            )
        }
    }
}

@Composable
internal fun WebReceivePage(
    state: TieTieUiState,
    listState: LazyListState,
    scrollBehavior: ScrollBehavior,
    innerPadding: PaddingValues,
    webState: WebUiState,
    onShowClearDialog: () -> Unit,
    onOpenFile: (HistoryEntry) -> Unit,
    onShareFile: (HistoryEntry) -> Unit,
    onCopyText: (String) -> Unit,
    onCopyUrl: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val web = webState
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
            WebStatusCard(web)
        }
        item(key = "address") {
            WebAddressCard(web, onCopyUrl)
        }
        if (web.elapsedMs > 0L || web.transferTotal > 0L) {
            item(key = "metrics") {
                WebMetricsCard(web)
            }
        }
        item(key = "hint") {
            WebHintCard(
                title = "浏览器发送",
                text = "同一 Wi-Fi 打开上方地址，上传文件或文字。",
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
                            color = colors.onSurfaceSecondary,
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
    }
}

@Composable
private fun WebStatusCard(web: WebUiState) {
    val colors = MiuixTheme.colorScheme
    val dotColor by animateColorAsState(
        targetValue = when (web.statusTone) {
            StatusTone.ACCENT -> colors.primary
            StatusTone.DANGER -> colors.error
            StatusTone.NEUTRAL -> colors.onSurfaceSecondary
        },
        animationSpec = tween(220),
        label = "webStatusDot",
    )
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .background(dotColor, CircleShape),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "网页互传",
                    style = MiuixTheme.textStyles.subtitle,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                if (web.localAlias.isNotEmpty()) {
                    Text(
                        text = web.localAlias,
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.width(140.dp),
                    )
                }
            }
            if (web.statusText.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Crossfade(
                    targetState = web.statusText,
                    animationSpec = tween(160),
                    label = "webStatusText",
                ) { text ->
                    Text(
                        text = text,
                        style = MiuixTheme.textStyles.body2,
                        color = when (web.statusTone) {
                            StatusTone.ACCENT -> colors.primary
                            StatusTone.DANGER -> colors.error
                            else -> colors.onSurfaceSecondary
                        },
                    )
                }
            }
            if (web.running && (web.transferTotal > 0L || web.progress > 0f)) {
                Spacer(Modifier.height(10.dp))
                ProgressBar(fraction = web.progress)
                if (web.progressText.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = web.progressText,
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceSecondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun WebAddressCard(web: WebUiState, onCopyUrl: (String) -> Unit) {
    val colors = MiuixTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = MiuixIcons.Symbol.Computer.toImageVector(),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = colors.primary,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "浏览器访问地址",
                    style = MiuixTheme.textStyles.subtitle,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                if (web.running && web.urls.isNotEmpty()) {
                    Text(
                        text = "端口 ${web.port}",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceSecondary,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            if (web.running && web.urls.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    web.urls.forEach { url ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(colors.surfaceContainerHigh.copy(alpha = 0.6f))
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onCopyUrl(url)
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = url,
                                style = MiuixTheme.textStyles.body1,
                                color = colors.primary,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "复制",
                                style = MiuixTheme.textStyles.footnote1,
                                color = colors.onSurfaceSecondary,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            } else if (web.running) {
                Text(
                    text = "正在获取地址…",
                    style = MiuixTheme.textStyles.body2,
                    color = colors.onSurfaceSecondary,
                )
            } else {
                Text(
                    text = "开启后显示访问地址。",
                    style = MiuixTheme.textStyles.body2,
                    color = colors.onSurfaceSecondary,
                )
            }
        }
    }
}

@Composable
private fun WebMetricsCard(web: WebUiState) {
    val colors = MiuixTheme.colorScheme
    val cells: List<Pair<String, String>> = listOf(
        "对端" to web.peerName.ifEmpty { "浏览器" },
        "大小" to formatBytes(web.transferTotal),
        "已传输" to formatBytes(web.transferBytes),
        "速度" to formatLanSpeed(web.speedKbPerSec),
        "已用时间" to webFormatElapsed(web.elapsedMs),
        "文件" to if (web.filesTotal > 1) "${web.filesDone} / ${web.filesTotal}" else web.transferName.ifEmpty { "—" },
    )
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Column {
            Text(
                text = "传输信息",
                style = MiuixTheme.textStyles.subtitle,
                color = colors.onSurface,
            )
            Spacer(Modifier.height(10.dp))
            if (web.running || web.speedCandles.isNotEmpty()) {
                SpeedCandleChart(
                    candles = web.speedCandles,
                    formatSpeed = { formatLanSpeed(it) },
                )
                Spacer(Modifier.height(12.dp))
            }
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                cells.chunked(2).forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        row.forEach { (label, value) ->
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = label,
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = colors.onSurfaceSecondary,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = value,
                                    style = MiuixTheme.textStyles.body2,
                                    color = colors.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun WebHintCard(title: String, text: String) {
    val colors = MiuixTheme.colorScheme
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = MiuixIcons.Symbol.UploadCloud.toImageVector(),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = colors.primary,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = title,
                    style = MiuixTheme.textStyles.subtitle,
                    color = colors.onSurface,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = text,
                style = MiuixTheme.textStyles.body2,
                color = colors.onSurfaceSecondary,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "仅在可信 Wi-Fi 下开启。",
                style = MiuixTheme.textStyles.footnote2,
                color = colors.onSurfaceSecondary,
            )
        }
    }
}

@Composable
private fun WebRecentCard(count: Int, latest: String, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .clickable {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "最近收到 $count 项",
                style = MiuixTheme.textStyles.subtitle,
                color = colors.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "查看",
                style = MiuixTheme.textStyles.footnote1,
                color = colors.primary,
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = latest,
            style = MiuixTheme.textStyles.footnote2,
            color = colors.onSurfaceSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun webFormatElapsed(ms: Long): String {
    if (ms <= 0L) return "0.0 s"
    val seconds = ms / 1000.0
    return if (seconds < 60.0) {
        String.format(Locale.US, "%.1f s", seconds)
    } else {
        val total = ms / 1000
        String.format(Locale.US, "%d:%02d", total / 60, total % 60)
    }
}
