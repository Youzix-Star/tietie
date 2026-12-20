package io.github.youzixstar.tietie.ui

import android.graphics.BitmapFactory
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image as ComposeImage
import androidx.compose.foundation.background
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
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.youzixstar.tietie.ImageFaxRole
import io.github.youzixstar.tietie.ImageFaxUiState
import io.github.youzixstar.tietie.StatusTone
import io.github.youzixstar.tietie.TieTieUiState
import io.github.youzixstar.tietie.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.audiofax.core.Profiles
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.TabRow
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.glass.GlassFloatingActionButton
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Image
import top.yukonga.miuix.kmp.icon.symbol.Mic
import top.yukonga.miuix.kmp.icon.symbol.Send
import top.yukonga.miuix.kmp.material.GlassStyle
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import java.util.Locale

class ImageFaxActions(
    val onRoleChange: (ImageFaxRole) -> Unit,
    val onToggle: () -> Unit,
    val onPickImage: () -> Unit,
    val onProfileChange: (Int) -> Unit,
    val onGrayChange: (Boolean) -> Unit,
    val onMaxDimChange: (Int) -> Unit,
    val onSave: () -> Unit,
)

private val FAX_MAX_DIMS = listOf(800, 1024, 1280, 1600)

@Composable
private fun rememberPreviewBitmap(path: String?, rev: Int): ImageBitmap? {
    val bitmap by produceState<ImageBitmap?>(initialValue = null, path, rev) {
        value = if (path == null) {
            null
        } else {
            withContext(Dispatchers.IO) {
                runCatching { BitmapFactory.decodeFile(path)?.asImageBitmap() }.getOrNull()
            }
        }
    }
    return bitmap
}

@Composable
internal fun ImageFaxSendPage(
    state: TieTieUiState,
    listState: LazyListState,
    scrollBehavior: ScrollBehavior,
    innerPadding: PaddingValues,
    backdrop: Backdrop?,
    glassStyle: GlassStyle,
    actions: ImageFaxActions,
) {
    val colors = MiuixTheme.colorScheme
    val fax = state.imageFax
    val preview = rememberPreviewBitmap(fax.imagePreviewPath, fax.imagePreviewRev)
    val editable = !fax.running && !fax.preparing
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
            ImageFaxStatusCard(fax)
        }
        item(key = "image") {
            GlassCard(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 24.dp,
                insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            ) {
                Column {
                    if (preview != null) {
                        ComposeImage(
                            bitmap = preview,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(190.dp)
                                .clip(RoundedCornerShape(16.dp)),
                        )
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = fax.imageName.ifEmpty { "image" },
                                    style = MiuixTheme.textStyles.body1,
                                    color = colors.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${fax.imageWidth}×${fax.imageHeight} · ${formatBytes(fax.jpegBytes.toLong())}",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = colors.onSurfaceSecondary,
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Button(
                            onClick = actions.onPickImage,
                            enabled = editable,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(text = "更换图片", style = MiuixTheme.textStyles.button)
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(150.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(
                                    imageVector = MiuixIcons.Symbol.Image.toImageVector(),
                                    contentDescription = null,
                                    modifier = Modifier.size(30.dp),
                                    tint = colors.onSurfaceSecondary,
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = if (fax.preparing) "正在读取图片…" else "没有选择图片",
                                    style = MiuixTheme.textStyles.body2,
                                    color = colors.onSurfaceSecondary,
                                )
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Button(
                            onClick = actions.onPickImage,
                            enabled = editable,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(text = "选择图片", style = MiuixTheme.textStyles.button)
                        }
                    }
                }
            }
        }
        item(key = "settings") {
            GlassCard(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 24.dp,
                insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            ) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "传输档位",
                            style = MiuixTheme.textStyles.subtitle,
                            color = colors.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        val profile = Profiles.byId(fax.profileId)
                        Text(
                            text = "P${profile.id} · " +
                                String.format(Locale.US, "%.1f kbps", profile.kbps()),
                            style = MiuixTheme.textStyles.footnote2,
                            color = colors.onSurfaceSecondary,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    val profileTabs = Profiles.ALL.map { "P${it.id}" }
                    ImageFaxSegmented(
                        tabs = profileTabs,
                        selectedIndex = fax.profileId.coerceIn(0, profileTabs.lastIndex),
                        backdrop = backdrop,
                        glassStyle = glassStyle,
                        onSelect = { index ->
                            if (editable) actions.onProfileChange(index)
                        },
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = Profiles.byId(fax.profileId).name.substringAfter("·").trim(),
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceSecondary,
                    )
                    Spacer(Modifier.height(14.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "灰度",
                                style = MiuixTheme.textStyles.subtitle,
                                color = colors.onSurface,
                            )
                            Text(
                                text = "转灰度后 JPEG 更小",
                                style = MiuixTheme.textStyles.footnote2,
                                color = colors.onSurfaceSecondary,
                            )
                        }
                        Switch(
                            checked = fax.gray,
                            onCheckedChange = { if (editable) actions.onGrayChange(it) },
                            enabled = editable,
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = "最大边长",
                        style = MiuixTheme.textStyles.subtitle,
                        color = colors.onSurface,
                    )
                    Spacer(Modifier.height(8.dp))
                    ImageFaxSegmented(
                        tabs = FAX_MAX_DIMS.map { it.toString() },
                        selectedIndex = FAX_MAX_DIMS.indexOf(fax.maxDim).coerceAtLeast(0),
                        backdrop = backdrop,
                        glassStyle = glassStyle,
                        onSelect = { index ->
                            if (editable) actions.onMaxDimChange(FAX_MAX_DIMS[index])
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun ImageFaxReceivePage(
    state: TieTieUiState,
    listState: LazyListState,
    scrollBehavior: ScrollBehavior,
    innerPadding: PaddingValues,
    actions: ImageFaxActions,
) {
    val colors = MiuixTheme.colorScheme
    val fax = state.imageFax
    val preview = rememberPreviewBitmap(fax.receivedPreviewPath, fax.receivedPreviewRev)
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
            ImageFaxStatusCard(fax)
        }
        item(key = "received") {
            GlassCard(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 24.dp,
                insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            ) {
                Column {
                    if (preview != null) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(300.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(colors.surfaceContainerHigh),
                            contentAlignment = Alignment.Center,
                        ) {
                            ComposeImage(
                                bitmap = preview,
                                contentDescription = null,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "${fax.receivedWidth}×${fax.receivedHeight}",
                                style = MiuixTheme.textStyles.body1,
                                color = colors.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            if (fax.receivedProfile.isNotEmpty()) {
                                Text(
                                    text = fax.receivedProfile.substringBefore(" ·").trim(),
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = colors.onSurfaceSecondary,
                                )
                            }
                        }
                        if (fax.receivedInfo.isNotEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = fax.receivedInfo,
                                style = MiuixTheme.textStyles.footnote2,
                                color = colors.onSurfaceSecondary,
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Button(
                            onClick = actions.onSave,
                            enabled = fax.receivedCanSave,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(text = "保存到相册", style = MiuixTheme.textStyles.button)
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(230.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(
                                    imageVector = MiuixIcons.Symbol.Image.toImageVector(),
                                    contentDescription = null,
                                    modifier = Modifier.size(30.dp),
                                    tint = colors.onSurfaceSecondary,
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = "还没有收到图片",
                                    style = MiuixTheme.textStyles.body2,
                                    color = colors.onSurfaceSecondary,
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
private fun ImageFaxSegmented(
    tabs: List<String>,
    selectedIndex: Int,
    backdrop: Backdrop?,
    glassStyle: GlassStyle,
    onSelect: (Int) -> Unit,
) {
    val modifier = Modifier.fillMaxWidth()
    if (backdrop != null) {
        GlassSegmentedTabRow(
            tabs = tabs,
            selectedIndex = selectedIndex,
            onSelect = onSelect,
            backdrop = backdrop,
            style = glassStyle,
            modifier = modifier,
        )
    } else {
        TabRow(
            tabs = tabs,
            selectedTabIndex = selectedIndex,
            onTabSelected = onSelect,
            modifier = modifier,
        )
    }
}

@Composable
private fun ImageFaxStatusCard(fax: ImageFaxUiState) {
    val colors = MiuixTheme.colorScheme
    val dotColor by animateColorAsState(
        targetValue = when (fax.statusTone) {
            StatusTone.ACCENT -> colors.primary
            StatusTone.DANGER -> colors.error
            StatusTone.NEUTRAL -> colors.onSurfaceSecondary
        },
        animationSpec = tween(220),
        label = "imageFaxStatusDot",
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
                    text = "OFDM 图片传真",
                    style = MiuixTheme.textStyles.subtitle,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                val detail = when {
                    fax.role == ImageFaxRole.SEND && fax.durationMs > 0 -> "P${fax.profileId} · ${
                        String.format(Locale.US, "%.1f", fax.durationMs / 1000.0)
                    } 秒"
                    fax.role == ImageFaxRole.RECEIVE && fax.receivedProfile.isNotEmpty() ->
                        fax.receivedProfile.substringBefore(" ·").trim()
                    else -> ""
                }
                if (detail.isNotEmpty()) {
                    Text(
                        text = detail,
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceSecondary,
                    )
                }
            }
            if (fax.statusText.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Crossfade(
                    targetState = fax.statusText,
                    animationSpec = tween(160),
                    label = "imageFaxStatusText",
                ) { text ->
                    Text(
                        text = text,
                        style = MiuixTheme.textStyles.body2,
                        color = when (fax.statusTone) {
                            StatusTone.ACCENT -> colors.primary
                            StatusTone.DANGER -> colors.error
                            else -> colors.onSurfaceSecondary
                        },
                    )
                }
            }
            if (fax.running || fax.progress > 0f) {
                Spacer(Modifier.height(10.dp))
                ProgressBar(fraction = fax.progress)
                if (fax.progressText.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = fax.progressText,
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceSecondary,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ImageFaxActionBar(
    role: ImageFaxRole,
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
        label = "imageFaxFabFill",
    )
    val fabAlpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.55f,
        animationSpec = tween(180),
        label = "imageFaxFabAlpha",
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
                            role == ImageFaxRole.RECEIVE -> MiuixIcons.Symbol.Mic.toImageVector()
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
                            role == ImageFaxRole.RECEIVE -> "聆听"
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
