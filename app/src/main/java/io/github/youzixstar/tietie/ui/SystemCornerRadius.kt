package io.github.youzixstar.tietie.ui

import android.content.Context
import android.os.Build
import android.view.RoundedCorner
import android.view.View
import android.view.ViewTreeObserver
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** Miuix 跨页转场在拿不到设备圆角时使用的标准回退半径。 */
private val FallbackCornerRadius = 32.dp

/**
 * 屏幕底部圆角半径，用于 Miuix 展开/滑动转场的收尾圆角。
 *
 * 库自带的 rememberNavSystemCornerRadius() 只在首次组合时读取一次 rootWindowInsets；
 * 若那一刻窗口还没分发 insets，就会把资源回退值（很多设备为 0dp）一直缓存，
 * 导致展开动画后半段圆角一路收成直角。这里在首帧绘制前逐帧重读，
 * 仍取不到时回退到 32dp，保证圆角始终完整。
 */
@Composable
fun rememberTieTieCornerRadius(): Dp {
    val view = LocalView.current
    val context = LocalContext.current
    val density = LocalDensity.current.density
    var radiusPx by remember(view) { mutableIntStateOf(readSystemCornerRadiusPx(view, context)) }
    DisposableEffect(view, context) {
        if (radiusPx > 0) return@DisposableEffect onDispose {}
        var framesLeft = 60
        lateinit var preDraw: ViewTreeObserver.OnPreDrawListener
        preDraw = ViewTreeObserver.OnPreDrawListener {
            val measured = readSystemCornerRadiusPx(view, context)
            if (measured > 0) {
                radiusPx = measured
                view.viewTreeObserver.removeOnPreDrawListener(preDraw)
            } else if (--framesLeft <= 0) {
                view.viewTreeObserver.removeOnPreDrawListener(preDraw)
            }
            true
        }
        view.viewTreeObserver.addOnPreDrawListener(preDraw)
        onDispose { view.viewTreeObserver.removeOnPreDrawListener(preDraw) }
    }
    val px = if (radiusPx > 0) radiusPx else (FallbackCornerRadius.value * density).roundToInt()
    return (px / density).dp
}

private fun readSystemCornerRadiusPx(view: View, context: Context): Int {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val radius = view.rootWindowInsets
            ?.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)
            ?.radius
        if (radius != null && radius > 0) return radius
    }
    val id = context.resources.getIdentifier("rounded_corner_radius_bottom", "dimen", "android")
    if (id <= 0) return 0
    return runCatching { context.resources.getDimensionPixelSize(id) }.getOrDefault(0)
}
