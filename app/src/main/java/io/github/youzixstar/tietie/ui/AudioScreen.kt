package io.github.youzixstar.tietie.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.youzixstar.tietie.AudioRole
import io.github.youzixstar.tietie.AudioUiState
import io.github.youzixstar.tietie.HistoryEntry
import io.github.youzixstar.tietie.OutboxMode
import io.github.youzixstar.tietie.StatusTone
import io.github.youzixstar.tietie.Store
import io.github.youzixstar.tietie.TieTieUiState
import io.github.youzixstar.tietie.protocol.Utf8
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.TabRow
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.glass.GlassFloatingActionButton
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Mic
import top.yukonga.miuix.kmp.icon.symbol.SoundWave
import top.yukonga.miuix.kmp.material.GlassStyle
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

/**
 * 声波传输页：结构与主页一致，顶部分段标签 + 横向 Pager 切换「发送 / 接收」，
 * 发送页直接复用主页的出件卡片修改文字或更换文件，底部悬浮按钮控制收发。
 */
@Composable
internal fun AudioScreen(
    state: TieTieUiState,
    isDark: Boolean,
    glassStyle: GlassStyle,
    pageBackdrop: Backdrop?,
    onOutboxTextChange: (String) -> Unit,
    onModeSelected: (OutboxMode) -> Unit,
    onPickFile: () -> Unit,
    onClearOutgoingFile: () -> Unit,
    onRestartOutgoingFile: () -> Unit,
    onClearHistory: () -> Unit,
    onOpenFile: (HistoryEntry) -> Unit,
    onShareFile: (HistoryEntry) -> Unit,
    onCopyText: (String) -> Unit,
    onRoleChange: (AudioRole) -> Unit,
    onToggle: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val contentBackdrop = rememberTieTieBackdrop()
    val scrollBehavior = MiuixScrollBehavior()
    val sendListState = rememberLazyListState()
    val receiveListState = rememberLazyListState()
    val pagerState = rememberPagerState(
        initialPage = if (state.audio.role == AudioRole.RECEIVE) 1 else 0,
        pageCount = { 2 },
    )
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val haptic = LocalHapticFeedback.current
    val audio = state.audio
    val outboxBytes = remember(state.outboxText) { Utf8.byteLength(state.outboxText) }
    var showClearDialog by remember { mutableStateOf(false) }
    val canSend = when (state.outboxMode) {
        OutboxMode.TEXT -> outboxBytes > 0
        OutboxMode.FILE -> state.outgoingFile != null && !state.outgoingFile.completed
    }

    val canScrollBackward by remember(pagerState, sendListState, receiveListState, scrollBehavior) {
        derivedStateOf {
            val active = if (pagerState.currentPage == 0) sendListState else receiveListState
            active.canScrollBackward || scrollBehavior.state.overscrollOffset < -1f
        }
    }

    // 滑动停稳后写回角色；运行中不允许切换。
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { page ->
            val role = if (page == 1) AudioRole.RECEIVE else AudioRole.SEND
            if (role != state.audio.role) onRoleChange(role)
            if (page == 1) focusManager.clearFocus()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                GlassTopAppBar(
                    title = "声波传输",
                    isContentScrolled = canScrollBackward,
                    expandable = false,
                    progressiveBlur = true,
                    backdrop = contentBackdrop,
                    scrollBehavior = scrollBehavior,
                    style = glassStyle,
                    navigationIcon = {
                        GlassIconButton(onClick = onClose) {
                            Icon(
                                imageVector = MiuixIcons.Symbol.ChevronBackward.toImageVector(),
                                contentDescription = "返回",
                                modifier = Modifier.size(24.dp),
                                tint = colors.onSurface,
                            )
                        }
                    },
                    bottomContent = {
                        val tabs = listOf("发送", "接收")
                        val onSelectTab: (Int) -> Unit = { index ->
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            if (!audio.running) {
                                if (index == 1) focusManager.clearFocus()
                                scope.launch { pagerState.animateScrollToPage(index) }
                                onRoleChange(if (index == 1) AudioRole.RECEIVE else AudioRole.SEND)
                            }
                        }
                        val tabModifier = Modifier
                            .padding(horizontal = 24.dp)
                            .padding(top = 2.dp, bottom = 12.dp)
                        if (contentBackdrop != null) {
                            GlassSegmentedTabRow(
                                tabs = tabs,
                                selectedIndex = pagerState.currentPage,
                                onSelect = onSelectTab,
                                backdrop = contentBackdrop,
                                style = glassStyle,
                                modifier = tabModifier,
                            )
                        } else {
                            TabRow(
                                tabs = tabs,
                                selectedTabIndex = pagerState.currentPage,
                                onTabSelected = onSelectTab,
                                modifier = tabModifier,
                            )
                        }
                    },
                )
            },
            bottomBar = {
                AudioActionBar(
                    role = audio.role,
                    running = audio.running,
                    enabled = if (audio.role == AudioRole.RECEIVE) true else audio.running || canSend,
                    style = glassStyle,
                    backdrop = contentBackdrop,
                    onToggle = onToggle,
                )
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .layerBackdropIfAvailable(contentBackdrop),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(if (isDark) Color(0xFF0D0D0F) else Color.White),
                )
                HorizontalPager(
                    state = pagerState,
                    userScrollEnabled = !audio.running,
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    if (page == 0) {
                        AudioSendPage(
                            state = state,
                            listState = sendListState,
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
                            listState = receiveListState,
                            scrollBehavior = scrollBehavior,
                            innerPadding = innerPadding,
                            onShowClearDialog = { showClearDialog = true },
                            onOpenFile = onOpenFile,
                            onShareFile = onShareFile,
                            onCopyText = onCopyText,
                        )
                    }
                }
                ClearHistoryDialog(
                    show = showClearDialog,
                    backdrop = pageBackdrop,
                    onDismiss = { showClearDialog = false },
                    onConfirm = {
                        showClearDialog = false
                        onClearHistory()
                    },
                )
            }
        }
    }
}

@Composable
private fun AudioSendPage(
    state: TieTieUiState,
    listState: LazyListState,
    scrollBehavior: ScrollBehavior,
    innerPadding: PaddingValues,
    outboxBytes: Int,
    backdrop: Backdrop?,
    glassStyle: GlassStyle,
    onOutboxTextChange: (String) -> Unit,
    onModeSelected: (OutboxMode) -> Unit,
    onPickFile: () -> Unit,
    onClearOutgoingFile: () -> Unit,
    onRestartOutgoingFile: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val focusManager = LocalFocusManager.current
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
            AudioStatusCard(state = state)
        }
        item(key = "mode") {
            val tabs = listOf("文字", "文件")
            val selected = if (state.outboxMode == OutboxMode.FILE) 1 else 0
            val onSelect: (Int) -> Unit = { index ->
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                if (!state.audio.running) {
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
                editable = !state.audio.running,
            )
        }
    }
}

@Composable
private fun AudioReceivePage(
    state: TieTieUiState,
    listState: LazyListState,
    scrollBehavior: ScrollBehavior,
    innerPadding: PaddingValues,
    onShowClearDialog: () -> Unit,
    onOpenFile: (HistoryEntry) -> Unit,
    onShareFile: (HistoryEntry) -> Unit,
    onCopyText: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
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
            AudioStatusCard(state = state)
        }
        val incoming = state.incomingFile
        if (incoming != null && !incoming.completed) {
            item(key = "incoming") {
                IncomingFileCard(file = incoming, modifier = Modifier.animateItem())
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
private fun AudioStatusCard(state: TieTieUiState) {
    val colors = MiuixTheme.colorScheme
    val audio = state.audio
    val dotColor by animateColorAsState(
        targetValue = when (audio.statusTone) {
            StatusTone.ACCENT -> colors.primary
            StatusTone.DANGER -> colors.error
            StatusTone.NEUTRAL -> colors.onSurfaceSecondary
        },
        animationSpec = tween(220),
        label = "audioStatusDot",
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
                    text = "4-FSK 声波",
                    style = MiuixTheme.textStyles.subtitle,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                val detail = audioDetail(audio)
                if (detail.isNotEmpty()) {
                    Text(
                        text = detail,
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceSecondary,
                    )
                }
            }
            if (audio.statusText.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Crossfade(
                    targetState = audio.statusText,
                    animationSpec = tween(160),
                    label = "audioStatusText",
                ) { text ->
                    Text(
                        text = text,
                        style = MiuixTheme.textStyles.body2,
                        color = when (audio.statusTone) {
                            StatusTone.ACCENT -> colors.primary
                            StatusTone.DANGER -> colors.error
                            else -> colors.onSurfaceSecondary
                        },
                    )
                }
            }
        }
    }
}

private fun audioDetail(audio: AudioUiState): String {
    val parts = ArrayList<String>()
    if (audio.frameCount > 0) {
        parts += "${audio.frameIndex}/${audio.frameCount} 帧"
    } else if (audio.frameIndex > 0) {
        parts += "${audio.frameIndex} 帧"
    }
    if (audio.retries > 0) parts += "重试 ${audio.retries}"
    return parts.joinToString(" · ")
}

@Composable
private fun AudioActionBar(
    role: AudioRole,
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
        label = "audioFabFill",
    )
    val fabAlpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.55f,
        animationSpec = tween(180),
        label = "audioFabAlpha",
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(top = 6.dp, bottom = 14.dp),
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
                            role == AudioRole.RECEIVE -> MiuixIcons.Symbol.Mic.toImageVector()
                            else -> MiuixIcons.Symbol.SoundWave.toImageVector()
                        },
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                        tint = contentColor,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = when {
                            running -> "停止"
                            role == AudioRole.RECEIVE -> "聆听"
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
