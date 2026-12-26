package io.github.youzixstar.tietie.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import android.os.Build
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Flashlight
import top.yukonga.miuix.kmp.icon.symbol.MoreConnections
import top.yukonga.miuix.kmp.icon.symbol.Scan
import top.yukonga.miuix.kmp.icon.symbol.Share
import top.yukonga.miuix.kmp.icon.symbol.SoundWave
import top.yukonga.miuix.kmp.icon.symbol.Wlan
import top.yukonga.miuix.kmp.nav.transition.NavTransitionCorners
import top.yukonga.miuix.kmp.nav.transition.navTransitionSource
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

private val MoreCardRadius = 18.dp

/**
 * 组件展开转场在 Android 13 以下不稳定，低版本改用与「关于」页一致的普通入场动画。
 */
internal val supportsExpansionTransition: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

private data class MoreMode(
    val title: String,
    val summary: String,
    val icon: ImageVector,
    val mode: TransferMode,
)

private val moreModes = listOf(
    MoreMode("一碰搭热点", "贴一下自动连热点", MiuixIcons.Symbol.Wlan.toImageVector(), TransferMode.HOTSPOT),
    MoreMode("Wi-Fi Direct", "无需路由器 · 直连传输", MiuixIcons.Symbol.MoreConnections.toImageVector(), TransferMode.P2P),
    MoreMode("声波传输", "4-FSK 声波", MiuixIcons.Symbol.SoundWave.toImageVector(), TransferMode.AUDIO),
    MoreMode("动态二维码", "屏幕对相机", MiuixIcons.Symbol.Scan.toImageVector(), TransferMode.QR),
    MoreMode("互传联盟", "实验性 · MTA / CatShare v1", MiuixIcons.Symbol.Share.toImageVector(), TransferMode.MTA),
    MoreMode("光通信", "实验性 · 手电筒传文字", MiuixIcons.Symbol.Flashlight.toImageVector(), TransferMode.LIGHT),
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
                        iconTint = colors.onSurface,
                        modifier = if (supportsExpansionTransition) {
                            Modifier
                                .fillMaxWidth()
                                .navTransitionSource(
                                    route = TieTieRoute.Mode(item.mode.name),
                                    cornerRadius = MoreCardRadius,
                                    containerColor = colors.surfaceContainer,
                                    corners = corners,
                                    sourceKey = "more-mode-${item.mode.name}",
                                )
                        } else {
                            Modifier.fillMaxWidth()
                        },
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
    iconTint: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    BasicComponent(
        modifier = modifier,
        title = title,
        summary = summary,
        startAction = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = iconTint,
            )
        },
        onClick = onClick,
    )
}
