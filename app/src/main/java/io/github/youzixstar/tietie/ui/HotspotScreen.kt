package io.github.youzixstar.tietie.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import io.github.youzixstar.tietie.HotspotRole
import io.github.youzixstar.tietie.HotspotUiState
import io.github.youzixstar.tietie.OutboxMode
import io.github.youzixstar.tietie.StatusTone
import io.github.youzixstar.tietie.Store
import io.github.youzixstar.tietie.TieTieUiState
import io.github.youzixstar.tietie.protocol.TransferEnvelope
import io.github.youzixstar.tietie.protocol.Utf8
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.TabRow
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassFloatingActionButton
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Scan
import top.yukonga.miuix.kmp.icon.symbol.Wlan
import top.yukonga.miuix.kmp.material.GlassStyle
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

class HotspotActions(
    val onRoleChange: (HotspotRole) -> Unit,
    val onToggleHost: () -> Unit,
    val onTapJoin: () -> Unit,
    val onCancelJoin: () -> Unit,
    val onOpenJoinedUrl: () -> Unit,
    val onOpenWifiSettings: () -> Unit,
    val onScanResult: (String) -> Unit,
    val onCopy: (String) -> Unit,
    val onAcceptPendingInvite: () -> Unit,
    val onDismissPendingInvite: () -> Unit,
    val onTabActive: (Boolean) -> Unit,
)

@Composable
internal fun HotspotActionBar(
    role: HotspotRole,
    hotspot: HotspotUiState,
    scanning: Boolean,
    style: GlassStyle,
    backdrop: Backdrop?,
    onToggleHost: () -> Unit,
    onTapJoin: () -> Unit,
    onCancelJoin: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val isCancel = if (role == HotspotRole.HOST) hotspot.hostActive else (scanning || hotspot.joining)
    val fillColor by animateColorAsState(
        targetValue = if (isCancel) colors.surfaceContainerHigh else colors.primary,
        animationSpec = tween(200),
        label = "hotspotFabFill",
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        GlassFloatingActionButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                when (role) {
                    HotspotRole.HOST -> onToggleHost()
                    HotspotRole.JOIN -> if (scanning) onTapJoin() else if (hotspot.joining) onCancelJoin() else onTapJoin()
                }
            },
            backdrop = backdrop,
            style = style,
            size = 82.dp,
            fill = fillColor,
            content = {
                val contentColor = if (isCancel) colors.onSurface else colors.onPrimary
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = if (isCancel) {
                            MiuixIcons.Symbol.Close1.toImageVector()
                        } else {
                            MiuixIcons.Symbol.Wlan.toImageVector()
                        },
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                        tint = contentColor,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = when (role) {
                            HotspotRole.HOST -> if (hotspot.hostActive) "停止" else "开热点"
                            HotspotRole.JOIN -> when {
                                scanning -> "取消"
                                hotspot.joining -> "取消"
                                else -> "去贴"
                            }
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

@Composable
internal fun HotspotHostPage(
    state: TieTieUiState,
    listState: LazyListState,
    scrollBehavior: ScrollBehavior,
    innerPadding: PaddingValues,
    outboxBytes: Int,
    backdrop: Backdrop?,
    glassStyle: GlassStyle,
    hotspotActions: HotspotActions,
    onOutboxTextChange: (String) -> Unit,
    onModeSelected: (OutboxMode) -> Unit,
    onPickFile: () -> Unit,
    onClearOutgoingFile: () -> Unit,
    onRestartOutgoingFile: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val focusManager = LocalFocusManager.current
    val hotspot = state.hotspot
    val web = state.web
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
            HotspotStatusCard(
                title = "开热点",
                hotspot = hotspot,
                progress = web.progress,
                progressText = if (web.transferTotal > 0L) web.progressText else "",
                showProgress = web.running && (web.transferTotal > 0L || web.progress > 0f),
            )
        }
        if (hotspot.hostActive && hotspot.ssid.isNotEmpty()) {
            item(key = "credentials") {
                HotspotCredentialCard(
                    ssid = hotspot.ssid,
                    passphrase = hotspot.passphrase,
                    securityLabel = hotspot.securityLabel,
                    url = web.urls.firstOrNull() ?: hotspot.url,
                    peerTapped = hotspot.peerTapped,
                    onCopy = hotspotActions.onCopy,
                )
            }
        }
        item(key = "mode") {
            val tabs = listOf("文字", "文件")
            val selected = if (state.outboxMode == OutboxMode.FILE) 1 else 0
            val onSelect: (Int) -> Unit = { index ->
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                if (!hotspot.hostActive) {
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
                onTextChange = { raw -> onOutboxTextChange(Utf8.truncate(raw, Store.MAX_TEXT_BYTES)) },
                onPickFile = onPickFile,
                onClearFile = onClearOutgoingFile,
                onRestartFile = onRestartOutgoingFile,
                editable = !hotspot.hostActive,
            )
        }
        item(key = "hint") {
            HotspotHintCard(
                lines = listOf(
                    "对方可在「连热点」页点「扫一扫」扫上方「扫码连热点」二维码，自动连热点并打开网页；也可点「去贴」碰一下本机。",
                    "网页互传页可同时接收对方上传的文件；本地热点不走移动流量。",
                ),
            )
        }
    }
}

@Composable
internal fun HotspotJoinPage(
    state: TieTieUiState,
    listState: LazyListState,
    scrollBehavior: ScrollBehavior,
    innerPadding: PaddingValues,
    backdrop: Backdrop? = null,
    hotspotActions: HotspotActions,
) {
    val hotspot = state.hotspot
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var scanOpen by remember { mutableStateOf(false) }
    var scanMessage by remember { mutableStateOf<String?>(null) }
    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            scanMessage = null
            scanOpen = true
        } else {
            scanMessage = "需要相机权限才能扫码，请在系统设置中允许"
        }
    }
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
            HotspotStatusCard(
                title = "连热点",
                hotspot = hotspot,
                progress = 0f,
                progressText = "",
                showProgress = false,
            )
        }
        item(key = "scan") {
            GlassCard(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 24.dp,
                insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = MiuixIcons.Symbol.Scan.toImageVector(),
                            contentDescription = null,
                            modifier = Modifier.size(22.dp),
                            tint = MiuixTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "扫一扫",
                                style = MiuixTheme.textStyles.subtitle,
                                color = MiuixTheme.colorScheme.onSurface,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "扫描对方「扫码连热点」二维码，自动连上 Wi-Fi 并打开网页",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceSecondary,
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(MiuixTheme.colorScheme.primary)
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                val granted = ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.CAMERA,
                                ) == PackageManager.PERMISSION_GRANTED
                                if (granted) {
                                    scanMessage = null
                                    scanOpen = true
                                } else {
                                    cameraPermission.launch(Manifest.permission.CAMERA)
                                }
                            }
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "扫一扫",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onPrimary,
                        )
                    }
                    scanMessage?.let { message ->
                        Text(
                            text = message,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
        if (hotspot.connected && hotspot.url.isEmpty()) {
            item(key = "probe-retry") {
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    cornerRadius = 24.dp,
                    insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(text = "已连上热点", style = MiuixTheme.textStyles.subtitle)
                        Text(
                            text = "还没找到对方网页服务，可能对方网页刚启动，稍等片刻或点下方重试。",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceSecondary,
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(MiuixTheme.colorScheme.primary)
                                .clickable { hotspotActions.onOpenJoinedUrl() }
                                .padding(vertical = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "重新查找网页",
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onPrimary,
                            )
                        }
                    }
                }
            }
        }
        if (hotspot.url.isNotEmpty()) {
            item(key = "open-url") {
                HotspotOpenUrlCard(
                    url = hotspot.url,
                    onOpen = hotspotActions.onOpenJoinedUrl,
                    onCopy = hotspotActions.onCopy,
                )
            }
        }
        if (hotspot.manualOnly && hotspot.ssid.isNotEmpty()) {
            item(key = "manual") {
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    cornerRadius = 24.dp,
                    insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(text = "手动连接信息", style = MiuixTheme.textStyles.subtitle)
                        Text(text = "名称：${hotspot.ssid}", style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceSecondary)
                        if (hotspot.passphrase.isNotEmpty()) {
                            Text(
                                text = "密码：${hotspot.passphrase}（点按复制）",
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.primary,
                                modifier = Modifier.clickable { hotspotActions.onCopy(hotspot.passphrase) },
                            )
                        }
                        Text(
                            text = "去 Wi-Fi 设置连接",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.primary,
                            modifier = Modifier.clickable { hotspotActions.onOpenWifiSettings() },
                        )
                    }
                }
            }
        }
        item(key = "hint") {
            HotspotHintCard(
                lines = if (hotspot.url.isNotEmpty()) {
                    listOf(
                        "网页若未自动打开或提示无网络，请确认浏览器允许通过此 WLAN 访问，或点上方按钮重开。",
                        "也可以在浏览器网页里把文件传给对方。",
                    )
                } else {
                    listOf(
                        "1. 对方在「开热点」页点「开热点」。",
                        "2. 点上方「扫一扫」扫对方的「扫码连热点」二维码，或点下方「去贴」碰一下对方手机，即可自动连入并打开网页。",
                    )
                },
            )
        }
    }

    if (scanOpen) {
        GlassDialog(
            show = true,
            onDismissRequest = { scanOpen = false },
            backdrop = backdrop,
            title = "扫一扫",
            summary = "对准对方「扫码连热点」二维码，自动连上 Wi-Fi 并打开网页",
        ) {
            Spacer(Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(260.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.Black),
            ) {
                QrScannerPreview(
                    onResult = { text ->
                        scanOpen = false
                        hotspotActions.onScanResult(text)
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Spacer(Modifier.height(10.dp))
            GlassDialogButton(
                onClick = { scanOpen = false },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = "取消", style = MiuixTheme.textStyles.button)
            }
        }
    }
}

@Composable
private fun HotspotStatusCard(
    title: String,
    hotspot: HotspotUiState,
    progress: Float,
    progressText: String,
    showProgress: Boolean,
) {
    val colors = MiuixTheme.colorScheme
    val dotColor by animateColorAsState(
        targetValue = when (hotspot.statusTone) {
            StatusTone.ACCENT -> colors.primary
            StatusTone.DANGER -> colors.error
            StatusTone.NEUTRAL -> colors.onSurfaceSecondary
        },
        animationSpec = tween(220),
        label = "hotspotStatusDot",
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
                if (hotspot.securityLabel.isNotEmpty()) {
                    Text(
                        text = hotspot.securityLabel,
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceSecondary,
                    )
                }
            }
            if (hotspot.statusText.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Crossfade(
                    targetState = hotspot.statusText,
                    animationSpec = tween(160),
                    label = "hotspotStatusText",
                ) { text ->
                    Text(
                        text = text,
                        style = MiuixTheme.textStyles.body2,
                        color = when (hotspot.statusTone) {
                            StatusTone.ACCENT -> colors.primary
                            StatusTone.DANGER -> colors.error
                            else -> colors.onSurfaceSecondary
                        },
                    )
                }
            }
            if (showProgress) {
                Spacer(Modifier.height(10.dp))
                ProgressBar(fraction = progress)
                if (progressText.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = progressText,
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceSecondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun HotspotCredentialCard(
    ssid: String,
    passphrase: String,
    securityLabel: String,
    url: String,
    peerTapped: Boolean,
    onCopy: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(text = "热点信息（点按复制）", style = MiuixTheme.textStyles.subtitle, color = colors.onSurface)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                QrTile(
                    label = "扫码连热点",
                    content = wifiQrContent(ssid, passphrase, securityLabel),
                    modifier = Modifier.weight(1f),
                )
                if (url.isNotEmpty()) {
                    QrTile(
                        label = "扫码开网页",
                        content = url,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            CredentialRow(label = "Wi-Fi 名称", value = ssid, onClick = { onCopy(ssid) })
            if (passphrase.isNotEmpty()) {
                CredentialRow(label = "Wi-Fi 密码", value = passphrase, onClick = { onCopy(passphrase) })
            }
            if (url.isNotEmpty()) {
                CredentialRow(label = "网页地址", value = url, onClick = { onCopy(url) })
            }
            Text(
                text = if (peerTapped) "对方已取走配置，正在等待网页访问。" else "装了 NekoShare 可在「连热点」页点「扫一扫」；没装 App 的设备可扫码连热点后打开网页地址。",
                style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceSecondary,
            )
        }
    }
}

@Composable
private fun QrTile(label: String, content: String, modifier: Modifier = Modifier) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ShareQr(content = content, qrSize = 116.dp)
        Spacer(Modifier.height(6.dp))
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            color = colors.onSurfaceSecondary,
        )
    }
}

@Composable
private fun CredentialRow(label: String, value: String, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfaceContainerHigh.copy(alpha = 0.6f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(text = label, style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceSecondary)
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            style = MiuixTheme.textStyles.body1,
            color = colors.primary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun HotspotOpenUrlCard(url: String, onOpen: () -> Unit, onCopy: (String) -> Unit) {
    val colors = MiuixTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(text = "网页互传已就绪", style = MiuixTheme.textStyles.subtitle, color = colors.onSurface)
            ShareQr(
                content = url,
                modifier = Modifier.align(Alignment.CenterHorizontally),
                qrSize = 148.dp,
            )
            Text(text = url, style = MiuixTheme.textStyles.body2, color = colors.primary)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(colors.primary)
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onOpen()
                        }
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = "打开网页互传", style = MiuixTheme.textStyles.body2, color = colors.onPrimary)
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(colors.surfaceContainerHigh)
                        .clickable { onCopy(url) }
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = "复制链接", style = MiuixTheme.textStyles.body2, color = colors.onSurface)
                }
            }
        }
    }
}

@Composable
private fun HotspotHintCard(lines: List<String>) {
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            lines.forEach { line ->
                Text(
                    text = line,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceSecondary,
                )
            }
        }
    }
}

@Composable
internal fun HotspotInviteDialog(
    invite: TransferEnvelope.Payload.HotspotInvite?,
    backdrop: Backdrop?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    if (invite == null) return
    GlassDialog(
        show = true,
        onDismissRequest = onDismiss,
        backdrop = backdrop,
        title = "收到热点邀请",
        summary = "连接「${invite.ssid}」并打开网页互传？",
    ) {
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton(
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            ) {
                Text(text = "忽略", style = MiuixTheme.textStyles.button)
            }
            GlassDialogButton(
                onClick = onConfirm,
                modifier = Modifier.weight(1f),
                role = GlassDialogButtonRole.Primary,
            ) {
                Text(text = "连接", style = MiuixTheme.textStyles.button)
            }
        }
    }
}
