package io.github.youzixstar.tietie.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Scan
import top.yukonga.miuix.kmp.icon.symbol.Share
import top.yukonga.miuix.kmp.icon.symbol.SoundWave
import top.yukonga.miuix.kmp.nav.transition.NavTransitionCorners
import top.yukonga.miuix.kmp.nav.transition.navTransitionSource
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

private val MoreCardRadius = 18.dp

private data class MoreMode(
    val title: String,
    val summary: String,
    val icon: ImageVector,
    val mode: TransferMode,
)

private val moreModes = listOf(
    MoreMode("声波传输", "4-FSK 声波", MiuixIcons.Symbol.SoundWave.toImageVector(), TransferMode.AUDIO),
    MoreMode("动态二维码", "屏幕对相机", MiuixIcons.Symbol.Scan.toImageVector(), TransferMode.QR),
    MoreMode("互传联盟", "MTA / CatShare v1", MiuixIcons.Symbol.Share.toImageVector(), TransferMode.MTA),
)

/**
 * 主界面内嵌的「更多」页：只列出其余传输方式，点击后由 Miuix 组件展开转场
 * 从所点的列表项放大到对应的独立模式页。
 */
@Composable
internal fun MorePage(
    listState: LazyListState,
    scrollBehavior: ScrollBehavior,
    innerPadding: PaddingValues,
    onSelectMode: (TransferMode) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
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
                cornerRadius = MoreCardRadius,
            ) {
                moreModes.forEachIndexed { index, item ->
                    val isFirst = index == 0
                    val isLast = index == moreModes.lastIndex
                    val corners = NavTransitionCorners(
                        topLeft = if (isFirst) MoreCardRadius else 0.dp,
                        topRight = if (isFirst) MoreCardRadius else 0.dp,
                        bottomRight = if (isLast) MoreCardRadius else 0.dp,
                        bottomLeft = if (isLast) MoreCardRadius else 0.dp,
                    )
                    ModeEntry(
                        title = item.title,
                        summary = item.summary,
                        icon = item.icon,
                        sourceModifier = Modifier
                            .fillMaxWidth()
                            .navTransitionSource(
                                route = TieTieRoute.Mode(item.mode.name),
                                cornerRadius = MoreCardRadius,
                                containerColor = colors.surfaceContainer,
                                corners = corners,
                                sourceKey = "more-mode-${item.mode.name}",
                            ),
                        onClick = { onSelectMode(item.mode) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ModeEntry(
    title: String,
    summary: String,
    icon: ImageVector,
    sourceModifier: Modifier,
    onClick: () -> Unit,
) {
    BasicComponent(
        modifier = sourceModifier,
        title = title,
        summary = summary,
        startAction = { MiuixIconBadge(icon = icon) },
        onClick = onClick,
    )
}

/**
 * Miuix 风格图标徽章：用主题浅色圆形底托住 Miuix 图标，供更多页与关于页列表使用。
 */
@Composable
internal fun MiuixIconBadge(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    size: Dp = 38.dp,
    containerColor: Color = MiuixTheme.colorScheme.primaryContainer,
    contentColor: Color = MiuixTheme.colorScheme.onPrimaryContainer,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(containerColor),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(size * 0.55f),
            tint = contentColor,
        )
    }
}
