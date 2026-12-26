package io.github.youzixstar.tietie.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.youzixstar.tietie.HistoryEntry
import io.github.youzixstar.tietie.LanRole
import io.github.youzixstar.tietie.LanUiState
import io.github.youzixstar.tietie.OutboxMode
import io.github.youzixstar.tietie.StatusTone
import io.github.youzixstar.tietie.Store
import io.github.youzixstar.tietie.TieTieUiState
import io.github.youzixstar.tietie.formatBytes
import io.github.youzixstar.tietie.lansend.formatLanSpeed
import io.github.youzixstar.tietie.protocol.Utf8
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.TabRow
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField as MiuixTextField
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassFloatingActionButton
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Device
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.icon.symbol.Send
import top.yukonga.miuix.kmp.material.GlassStyle
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import java.util.Locale

class LanActions(
    val onRoleChange: (LanRole) -> Unit,
    val onToggle: () -> Unit,
    val onSelectDevice: (String) -> Unit,
    val onRefresh: () -> Unit,
    val onTabActive: (Boolean) -> Unit,
    val onPinSubmit: (String) -> Unit,
    val onPinDismiss: () -> Unit,
    val onHttpsChange: (Boolean) -> Unit = {},
    val onChecksumChange: (Boolean) -> Unit = {},
    val onToggleLinkShare: () -> Unit = {},
    val onDownloadSelected: () -> Unit = {},
    val onManualConnect: (String) -> Unit = {},
)

/** Text overrides so the Mutual Transfer Alliance tab can reuse the LAN pages. */
internal data class LanPageLabels(
    val statusTitle: String = "LocalSend",
    val emptySearching: String = "正在搜索附近设备…",
    val emptyHint: String = "未发现设备，请确认对方已开启局域网传输",
    val localTitle: String = "本机设备名",
    val localHint: String = "对方在「局域网 · 发送」中选择本机即可发送",
)

internal val MtaPageLabels = LanPageLabels(
    statusTitle = "互传联盟（实验性）",
    emptySearching = "正在搜索附近设备…",
    emptyHint = "未发现设备，请确认对方已开启系统「互传」",
    localTitle = "本机设备名",
    localHint = "对方在系统「互传」中选择本机即可发送；首次连接可能需确认热点",
)

internal val P2pPageLabels = LanPageLabels(
    statusTitle = "Wi-Fi Direct",
    emptySearching = "正在搜索附近设备…（请让对方停留在「接收」页）",
    emptyHint = "未发现设备：请让对方切到「接收」并点底部「接收」，本机保持在此页等待 10 秒左右",
    localTitle = "本机设备名",
    localHint = "点底部「接收」建立直连热点并保持在本页，对方在「发送」页选择本机即可；双方不要同时点「接收」。",
)

@Composable
internal fun LanSendPage(
    state: TieTieUiState,
    listState: LazyListState,
    scrollBehavior: ScrollBehavior,
    innerPadding: PaddingValues,
    outboxBytes: Int,
    backdrop: Backdrop?,
    glassStyle: GlassStyle,
    actions: LanActions,
    onOutboxTextChange: (String) -> Unit,
    onModeSelected: (OutboxMode) -> Unit,
    onPickFile: () -> Unit,
    onClearOutgoingFile: () -> Unit,
    onRestartOutgoingFile: () -> Unit,
    lanState: LanUiState = state.lan,
    labels: LanPageLabels = LanPageLabels(),
    showLocalSendExtras: Boolean = true,
) {
    val haptic = LocalHapticFeedback.current
    val focusManager = LocalFocusManager.current
    val lan = lanState
    var showManualDialog by remember { mutableStateOf(false) }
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
            LanStatusCard(lan, labels.statusTitle)
        }
        item(key = "devices") {
            LanDevicesCard(
                lan = lan,
                labels = labels,
                onSelect = actions.onSelectDevice,
                onRefresh = actions.onRefresh,
                onManual = if (showLocalSendExtras) {
                    { showManualDialog = true }
                } else {
                    null
                },
            )
        }
        if (showLocalSendExtras) {
            val selected = lan.devices.firstOrNull { it.id == lan.selectedId }
            if (selected != null && selected.download && !lan.running) {
                item(key = "download-share") {
                    LanDownloadCard(
                        deviceName = selected.alias.ifEmpty { selected.ip },
                        onDownload = actions.onDownloadSelected,
                    )
                }
            }
        }
        if (lan.running || lan.transferTotal > 0L) {
            item(key = "metrics") {
                LanMetricsCard(lan)
            }
        }
        item(key = "mode") {
            val tabs = listOf("文字", "文件")
            val selected = if (state.outboxMode == OutboxMode.FILE) 1 else 0
            val onSelect: (Int) -> Unit = { index ->
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                if (!lan.running) {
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
                editable = !lan.running,
            )
        }
    }
    if (showManualDialog) {
        LanManualConnectDialog(
            backdrop = backdrop,
            onDismiss = { showManualDialog = false },
            onConfirm = { raw ->
                showManualDialog = false
                actions.onManualConnect(raw)
            },
        )
    }
}

@Composable
internal fun LanReceivePage(
    state: TieTieUiState,
    listState: LazyListState,
    scrollBehavior: ScrollBehavior,
    innerPadding: PaddingValues,
    onShowClearDialog: () -> Unit,
    onOpenFile: (HistoryEntry) -> Unit,
    onShareFile: (HistoryEntry) -> Unit,
    onCopyText: (String) -> Unit,
    lanState: LanUiState = state.lan,
    labels: LanPageLabels = LanPageLabels(),
    showLocalSendExtras: Boolean = true,
    actions: LanActions? = null,
) {
    val colors = MiuixTheme.colorScheme
    val lan = lanState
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
            LanStatusCard(lan, labels.statusTitle)
        }
        item(key = "local") {
            LanLocalCard(lan, labels)
        }
        if (showLocalSendExtras && actions != null) {
            item(key = "link-share") {
                LanLinkShareCard(
                    lan = lan,
                    onToggle = actions.onToggleLinkShare,
                    onCopy = onCopyText,
                )
            }
        }
        if (lan.elapsedMs > 0L || lan.transferTotal > 0L) {
            item(key = "metrics") {
                LanMetricsCard(lan)
            }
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
private fun LanStatusCard(lan: LanUiState, title: String = "局域网") {
    val colors = MiuixTheme.colorScheme
    val dotColor by animateColorAsState(
        targetValue = when (lan.statusTone) {
            StatusTone.ACCENT -> colors.primary
            StatusTone.DANGER -> colors.error
            StatusTone.NEUTRAL -> colors.onSurfaceSecondary
        },
        animationSpec = tween(220),
        label = "lanStatusDot",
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
                    text = title,
                    style = MiuixTheme.textStyles.subtitle,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                if (lan.localAlias.isNotEmpty()) {
                    Text(
                        text = lan.localAlias,
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.width(140.dp),
                        textAlign = TextAlign.End,
                    )
                }
            }
            if (lan.statusText.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Crossfade(
                    targetState = lan.statusText,
                    animationSpec = tween(160),
                    label = "lanStatusText",
                ) { text ->
                    Text(
                        text = text,
                        style = MiuixTheme.textStyles.body2,
                        color = when (lan.statusTone) {
                            StatusTone.ACCENT -> colors.primary
                            StatusTone.DANGER -> colors.error
                            else -> colors.onSurfaceSecondary
                        },
                    )
                }
            }
            if (lan.running && (lan.transferTotal > 0L || lan.progress > 0f)) {
                Spacer(Modifier.height(10.dp))
                ProgressBar(fraction = lan.progress)
                if (lan.progressText.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = lan.progressText,
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceSecondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun LanDevicesCard(
    lan: LanUiState,
    labels: LanPageLabels = LanPageLabels(),
    onSelect: (String) -> Unit,
    onRefresh: () -> Unit,
    onManual: (() -> Unit)? = null,
) {
    val colors = MiuixTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "附近的设备",
                    style = MiuixTheme.textStyles.subtitle,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                if (onManual != null) {
                    TextAction(
                        text = "手动连接",
                        onClick = onManual,
                        color = colors.onSurfaceSecondary,
                    )
                    Spacer(Modifier.width(14.dp))
                }
                TextAction(
                    text = "刷新",
                    onClick = onRefresh,
                    color = colors.onSurfaceSecondary,
                )
            }
            Spacer(Modifier.height(8.dp))
            if (lan.devices.isEmpty()) {
                Text(
                    text = if (lan.discovering || lan.statusText == "正在搜索附近设备…") {
                        labels.emptySearching
                    } else {
                        labels.emptyHint
                    },
                    style = MiuixTheme.textStyles.body2,
                    color = colors.onSurfaceSecondary,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    lan.devices.forEach { device ->
                        val selected = device.id == lan.selectedId
                        val rowColor by animateColorAsState(
                            targetValue = if (selected) colors.primaryContainer else colors.surfaceContainerHigh.copy(alpha = 0.55f),
                            animationSpec = tween(180),
                            label = "lanDeviceRow",
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(rowColor)
                                .clickable(enabled = !lan.running) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSelect(device.id)
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = MiuixIcons.Symbol.Device.toImageVector(),
                                contentDescription = null,
                                modifier = Modifier.size(22.dp),
                                tint = if (selected) colors.onPrimaryContainer else colors.onSurfaceSecondary,
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = device.alias.ifEmpty { "未命名设备" },
                                    style = MiuixTheme.textStyles.body1,
                                    color = colors.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val detail = listOf(
                                    device.model,
                                    if (device.ip.isNotBlank() && device.port > 0) "${device.ip}:${device.port}" else "",
                                    if (device.download) "可下载" else "",
                                )
                                    .filter { it.isNotBlank() }
                                    .joinToString(" · ")
                                if (detail.isNotEmpty()) {
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = detail,
                                        style = MiuixTheme.textStyles.footnote2,
                                        color = colors.onSurfaceSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (selected) {
                                Spacer(Modifier.width(8.dp))
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .background(colors.primary, CircleShape),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LanDownloadCard(deviceName: String, onDownload: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "对方已开启链接分享",
                    style = MiuixTheme.textStyles.body1,
                    color = colors.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = deviceName,
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextAction(
                text = "拉取文件",
                onClick = onDownload,
                color = colors.primary,
            )
        }
    }
}

@Composable
private fun LanLinkShareCard(
    lan: LanUiState,
    onToggle: () -> Unit,
    onCopy: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val active = lan.linkShareUrl.isNotEmpty()
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "链接分享",
                    style = MiuixTheme.textStyles.subtitle,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                TextAction(
                    text = if (active) "停止" else "开启",
                    onClick = onToggle,
                    color = if (active) colors.error else colors.primary,
                )
            }
            Spacer(Modifier.height(6.dp))
            if (active) {
                Text(
                    text = lan.linkShareUrl,
                    style = MiuixTheme.textStyles.body2,
                    color = colors.primary,
                )
                if (lan.linkShareName.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = lan.linkShareName,
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(8.dp))
                TextAction(
                    text = "复制链接",
                    onClick = { onCopy(lan.linkShareUrl) },
                    color = colors.onSurfaceSecondary,
                )
            } else {
                Text(
                    text = "用浏览器或 LocalSend 拉取当前文字 / 文件",
                    style = MiuixTheme.textStyles.body2,
                    color = colors.onSurfaceSecondary,
                )
            }
        }
    }
}

@Composable
@Suppress("DEPRECATION") // TODO: Miuix 后续迁移 TextFieldState 重载
private fun LanManualConnectDialog(
    backdrop: Backdrop?,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var input by remember { mutableStateOf("") }
    val trimmed = input.trim()
    val valid = trimmed.isNotEmpty()
    GlassDialog(
        show = true,
        onDismissRequest = onDismiss,
        backdrop = backdrop,
        title = "手动连接",
        summary = "输入 IP、IP:端口 或 #编号（如 #23）",
        onDismissFinished = onDismiss,
    ) {
        MiuixTextField(
            value = input,
            onValueChange = { input = it.take(64) },
            modifier = Modifier.fillMaxWidth(),
            label = "地址",
            useLabelAsPlaceholder = true,
            textStyle = MiuixTheme.textStyles.body1,
            singleLine = true,
        )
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
                onClick = { if (valid) onConfirm(trimmed) },
                modifier = Modifier.weight(1f),
                enabled = valid,
                role = GlassDialogButtonRole.Primary,
            ) {
                Text(text = "连接", style = MiuixTheme.textStyles.button)
            }
        }
    }
}

@Composable
private fun LanLocalCard(lan: LanUiState, labels: LanPageLabels = LanPageLabels()) {
    val colors = MiuixTheme.colorScheme
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = MiuixIcons.Symbol.Device.toImageVector(),
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = colors.primary,
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = labels.localTitle,
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceSecondary,
                )
                Text(
                    text = lan.localAlias.ifEmpty { "正在准备…" },
                    style = MiuixTheme.textStyles.body1,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = labels.localHint,
            style = MiuixTheme.textStyles.body2,
            color = colors.onSurfaceSecondary,
        )
    }
}

@Composable
private fun LanMetricsCard(lan: LanUiState) {
    val colors = MiuixTheme.colorScheme
    val cells: List<Pair<String, String>> = listOf(
        "对端" to lan.peerName.ifEmpty { "—" },
        "大小" to formatBytes(lan.transferTotal),
        "已传输" to formatBytes(lan.transferBytes),
        "速度" to formatLanSpeed(lan.speedKbPerSec),
        "已用时间" to lanFormatElapsed(lan.elapsedMs),
        "文件" to if (lan.filesTotal > 1) "${lan.filesDone} / ${lan.filesTotal}" else lan.transferName.ifEmpty { "—" },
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
            if (lan.running || lan.speedCandles.isNotEmpty()) {
                SpeedCandleChart(
                    candles = lan.speedCandles,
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

private fun lanFormatElapsed(ms: Long): String {
    if (ms <= 0L) return "0.0 s"
    val seconds = ms / 1000.0
    return if (seconds < 60.0) {
        String.format(Locale.US, "%.1f s", seconds)
    } else {
        val total = ms / 1000
        String.format(Locale.US, "%d:%02d", total / 60, total % 60)
    }
}

@Composable
@Suppress("DEPRECATION") // TODO: Miuix 后续迁移 TextFieldState 重载
internal fun LanPinDialog(
    lan: LanUiState,
    backdrop: Backdrop?,
    onSubmit: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var input by remember { mutableStateOf("") }
    val valid = input.length in 4..8
    GlassDialog(
        show = true,
        onDismissRequest = onDismiss,
        backdrop = backdrop,
        title = if (lan.pinError) "PIN 码错误" else "输入 PIN 码",
        summary = "对方设备要求输入 PIN 码",
        onDismissFinished = onDismiss,
    ) {
        MiuixTextField(
            value = input,
            onValueChange = { raw -> input = raw.filter { it.isDigit() }.take(8) },
            modifier = Modifier.fillMaxWidth(),
            label = "PIN",
            useLabelAsPlaceholder = true,
            textStyle = MiuixTheme.textStyles.body1,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
        )
        if (input.isNotEmpty() && !valid) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "请输入 4–8 位数字",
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
                onClick = { if (valid) onSubmit(input) },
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
internal fun LanActionBar(
    role: LanRole,
    running: Boolean,
    enabled: Boolean,
    style: GlassStyle,
    backdrop: Backdrop?,
    onToggle: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val fillColor by animateColorAsState(
        targetValue = if (running) colors.surfaceContainerHigh else colors.primary,
        animationSpec = tween(200),
        label = "lanFabFill",
    )
    val fabAlpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.55f,
        animationSpec = tween(180),
        label = "lanFabAlpha",
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        GlassFloatingActionButton(
            onClick = {
                if (enabled) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onToggle()
                }
            },
            modifier = Modifier.alpha(fabAlpha),
            backdrop = backdrop,
            style = style,
            size = 82.dp,
            fill = fillColor,
            content = {
                val contentColor = if (running) colors.onSurface else colors.onPrimary
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = when {
                            running -> MiuixIcons.Symbol.Close1.toImageVector()
                            role == LanRole.RECEIVE -> MiuixIcons.Symbol.Download.toImageVector()
                            else -> MiuixIcons.Symbol.Send.toImageVector()
                        },
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                        tint = contentColor,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = when {
                            running -> "停止"
                            role == LanRole.RECEIVE -> "接收"
                            else -> "发送"
                        },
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
