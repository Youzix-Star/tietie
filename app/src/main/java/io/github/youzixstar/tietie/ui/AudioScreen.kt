package io.github.youzixstar.tietie.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.youzixstar.tietie.AudioRole
import io.github.youzixstar.tietie.OutboxMode
import io.github.youzixstar.tietie.StatusTone
import io.github.youzixstar.tietie.TieTieUiState
import io.github.youzixstar.tietie.formatBytes
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.TabRow
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.material.GlassStyle
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

/**
 * 声波传输页：不依赖 NFC，用扬声器 ↔ 麦克风在近距离传文字或小文件。
 * 发送端播放调制语音并等待确认音，接收端持续聆听并回 ACK/NAK。
 */
@Composable
internal fun AudioScreen(
    state: TieTieUiState,
    isDark: Boolean,
    glassStyle: GlassStyle,
    pageBackdrop: Backdrop?,
    onRoleChange: (AudioRole) -> Unit,
    onToggle: () -> Unit,
    onRestartFile: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val backdrop = rememberTieTieBackdrop()
    val listState = rememberLazyListState()
    val haptic = LocalHapticFeedback.current
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val audio = state.audio
    // 管理器状态是唯一事实来源；运行中角色切换按钮不生效。
    val role = audio.role

    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .layerBackdropIfAvailable(backdrop),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(if (isDark) Color(0xFF0D0D0F) else Color.White),
            )
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = statusTop + 64.dp),
            ) {
                val tabs = listOf("发送", "接收")
                val selectedIndex = if (role == AudioRole.RECEIVE) 1 else 0
                val onSelect: (Int) -> Unit = { index ->
                    if (!audio.running) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onRoleChange(if (index == 1) AudioRole.RECEIVE else AudioRole.SEND)
                    }
                }
                val tabModifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                if (backdrop != null) {
                    GlassSegmentedTabRow(
                        tabs = tabs,
                        selectedIndex = selectedIndex,
                        onSelect = onSelect,
                        backdrop = backdrop,
                        style = glassStyle,
                        modifier = tabModifier,
                    )
                } else {
                    TabRow(
                        tabs = tabs,
                        selectedTabIndex = selectedIndex,
                        onTabSelected = onSelect,
                        modifier = tabModifier,
                    )
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .overScrollVertical(),
                    contentPadding = PaddingValues(
                        start = 12.dp,
                        end = 12.dp,
                        top = 6.dp,
                        bottom = 32.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item(key = "intro") {
                        GlassCard(
                            modifier = Modifier.fillMaxWidth(),
                            cornerRadius = 24.dp,
                            insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                        ) {
                            Column {
                                Text(
                                    text = "不用 NFC，用声音传",
                                    style = MiuixTheme.textStyles.subtitle,
                                    color = colors.onSurface,
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = "一台手机把内容编码成声音从扬声器播放，另一台用麦克风" +
                                        "听回来。两台手机靠近、扬声器对准麦克风、调大媒体音量。" +
                                        "约 35–40 字节/秒（1 KB 约 30 秒），适合文字和小文件，不联网。",
                                    style = MiuixTheme.textStyles.body2,
                                    color = colors.onSurfaceSecondary,
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = "步骤：接收端选「接收」并开始聆听 → 发送端选「发送」并开始发送。",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = colors.primary,
                                )
                            }
                        }
                    }

                    item(key = "panel") {
                        if (role == AudioRole.SEND) {
                            SendPanel(
                                state = state,
                                onToggle = onToggle,
                                onRestartFile = onRestartFile,
                            )
                        } else {
                            ReceivePanel(
                                state = state,
                                onToggle = onToggle,
                            )
                        }
                    }
                }
            }
        }

        GlassTopAppBar(
            title = "声波传输",
            isContentScrolled = listState.firstVisibleItemIndex > 0,
            expandable = false,
            progressiveBlur = true,
            backdrop = backdrop,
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
        )
    }
}

@Composable
private fun AudioStatusBlock(state: TieTieUiState) {
    val colors = MiuixTheme.colorScheme
    val audio = state.audio
    if (audio.statusText.isNotEmpty()) {
        Spacer(Modifier.height(10.dp))
        Text(
            text = audio.statusText,
            style = MiuixTheme.textStyles.body2,
            color = when (audio.statusTone) {
                StatusTone.ACCENT -> colors.primary
                StatusTone.DANGER -> colors.error
                else -> colors.onSurfaceSecondary
            },
        )
    }
    if (audio.running) {
        val detail = buildString {
            if (audio.frameCount > 0) {
                append("第 ${audio.frameIndex}/${audio.frameCount} 帧")
            } else if (audio.frameIndex > 0) {
                append("已完成 ${audio.frameIndex} 帧")
            }
            if (audio.retries > 0) {
                if (isNotEmpty()) append(" · ")
                append("重试 ${audio.retries} 次")
            }
        }
        if (detail.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = detail,
                style = MiuixTheme.textStyles.footnote2,
                color = colors.onSurfaceSecondary,
            )
        }
    }
}

@Composable
private fun SendPanel(
    state: TieTieUiState,
    onToggle: () -> Unit,
    onRestartFile: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val audio = state.audio
    val mode = state.outboxMode
    val file = state.outgoingFile
    val outboxBytes = state.outboxText.toByteArray(Charsets.UTF_8).size
    val canSend = when (mode) {
        OutboxMode.TEXT -> outboxBytes > 0
        OutboxMode.FILE -> file != null && !file.completed
    }

    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (mode == OutboxMode.TEXT) "待发送的文字" else "待发送的文件",
                    style = MiuixTheme.textStyles.subtitle,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (mode == OutboxMode.TEXT) {
                        "$outboxBytes 字节"
                    } else {
                        file?.let { formatBytes(it.totalSize) } ?: "未选择"
                    },
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceSecondary,
                )
            }
            Spacer(Modifier.height(10.dp))

            if (mode == OutboxMode.TEXT) {
                if (outboxBytes == 0) {
                    Text(
                        text = "还没有内容：先回主页在「文字」页输入要发送的文字。",
                        style = MiuixTheme.textStyles.body2,
                        color = colors.onSurfaceSecondary,
                    )
                } else {
                    Text(
                        text = state.outboxText,
                        style = MiuixTheme.textStyles.body1,
                        color = colors.onSurface,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                if (file == null) {
                    Text(
                        text = "还没有选择文件：先回主页在「文件」页选择要发送的文件。",
                        style = MiuixTheme.textStyles.body2,
                        color = colors.onSurfaceSecondary,
                    )
                } else {
                    Text(
                        text = file.name,
                        style = MiuixTheme.textStyles.body1,
                        color = colors.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(8.dp))
                    val fraction = if (file.totalSize > 0) {
                        (file.sentOffset.toFloat() / file.totalSize.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    ProgressBar(fraction = fraction)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (file.completed) {
                            "已全部发送"
                        } else {
                            "已发送 ${formatBytes(file.sentOffset)} / ${formatBytes(file.totalSize)} · " +
                                "${(fraction * 100).toInt()}%"
                        },
                        style = MiuixTheme.textStyles.footnote2,
                        color = if (file.completed) colors.primary else colors.onSurfaceSecondary,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            Button(
                onClick = onToggle,
                enabled = audio.running || canSend,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = if (audio.running) "停止发送" else "开始发送",
                    style = MiuixTheme.textStyles.button,
                )
            }
            if (mode == OutboxMode.FILE && file != null && !audio.running) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        text = "从头发送",
                        onClick = onRestartFile,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "（已发送过的部分会重发）",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceSecondary,
                    )
                }
            }
            AudioStatusBlock(state = state)
        }
    }
}

@Composable
private fun ReceivePanel(
    state: TieTieUiState,
    onToggle: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val audio = state.audio
    val incoming = state.incomingFile
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Column {
            Text(
                text = "正在聆听声波",
                style = MiuixTheme.textStyles.subtitle,
                color = colors.onSurface,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "先点「开始聆听」，等待对方发送。听到的声音是数据本身，不是故障；中途重启任一端后，发送端需停止再重新开始发送。",
                style = MiuixTheme.textStyles.body2,
                color = colors.onSurfaceSecondary,
            )
            if (incoming != null && !incoming.completed) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = incoming.name,
                    style = MiuixTheme.textStyles.body1,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(8.dp))
                val fraction = if (incoming.totalSize > 0) {
                    (incoming.receivedOffset.toFloat() / incoming.totalSize.toFloat())
                        .coerceIn(0f, 1f)
                } else {
                    0f
                }
                ProgressBar(fraction = fraction)
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "${formatBytes(incoming.receivedOffset)} / ${formatBytes(incoming.totalSize)} · " +
                        "${(fraction * 100).toInt()}%",
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceSecondary,
                )
            }
            Spacer(Modifier.height(14.dp))
            Button(
                onClick = onToggle,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = if (audio.running) "停止聆听" else "开始聆听",
                    style = MiuixTheme.textStyles.button,
                )
            }
            AudioStatusBlock(state = state)
            val latest = state.history.firstOrNull()
            if (latest != null && !audio.running && audio.statusText.isNotEmpty() &&
                latest.kind == io.github.youzixstar.tietie.HistoryKind.TEXT && latest.text.isNotEmpty()
            ) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "最近收到的文字：",
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceSecondary,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = latest.text,
                    style = MiuixTheme.textStyles.body1,
                    color = colors.onSurface,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    fontWeight = FontWeight.Normal,
                )
            }
        }
    }
}
