package io.github.youzixstar.tietie.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.youzixstar.tietie.SpeedCandle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Transfer-speed preview drawn in the style of a domestic stock app (同花顺):
 * each candle is one second of KB/s (open / high / low / close). Up seconds are
 * hollow red bars with a red border, down seconds solid green bars, flat
 * seconds a grey cross. Bodies are crisp rectangles, wicks are thin butt-capped
 * lines. Tap or drag across the chart to inspect a candle with a dashed
 * crosshair.
 */
@Composable
internal fun SpeedCandleChart(
    candles: List<SpeedCandle>,
    formatSpeed: (Float) -> String,
    modifier: Modifier = Modifier,
    maxCandles: Int = 24,
) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.5f
    val upColor = if (dark) Color(0xFFFF5A52) else Color(0xFFE53935)
    val downColor = if (dark) Color(0xFF2ECC71) else Color(0xFF0E9F5C)
    val flatColor = colors.onSurfaceSecondary

    val visible = remember(candles) {
        if (candles.size > maxCandles) candles.takeLast(maxCandles) else candles
    }
    val count = visible.size
    var selected by remember { mutableIntStateOf(-1) }
    LaunchedEffect(count == 0) {
        if (count == 0) selected = -1
    }
    val inspecting = selected in 0 until count
    val shown = visible.getOrNull(if (inspecting) selected else count - 1)
    val countState by rememberUpdatedState(count)
    var chartWidth by remember { mutableIntStateOf(0) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surfaceContainerHigh.copy(alpha = 0.55f))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (inspecting) "速度 K 线 · 1s · 选中" else "速度 K 线 · 1s",
                style = MiuixTheme.textStyles.footnote2,
                color = colors.onSurfaceSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (shown != null) {
                Text(
                    text = formatSpeed(shown.close),
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.SemiBold,
                    color = candleTone(shown, upColor, downColor, flatColor),
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(72.dp)
                .onSizeChanged { chartWidth = it.width },
        ) {
            if (visible.isEmpty()) {
                Text(
                    text = "等待速度采样…",
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceSecondary,
                    modifier = Modifier.align(Alignment.Center),
                )
            } else {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(chartWidth) {
                            detectTapGestures { offset ->
                                if (chartWidth > 0) {
                                    selected = candleIndexAt(offset.x, chartWidth, countState)
                                }
                            }
                        }
                        .pointerInput(chartWidth) {
                            detectDragGestures(
                                onDragStart = { offset ->
                                    if (chartWidth > 0) {
                                        selected = candleIndexAt(offset.x, chartWidth, countState)
                                    }
                                },
                                onDrag = { change, _ ->
                                    change.consume()
                                    if (chartWidth > 0) {
                                        selected = candleIndexAt(change.position.x, chartWidth, countState)
                                    }
                                },
                            )
                        },
                ) {
                    val w = size.width
                    val h = size.height
                    val slots = maxOf(count, 6)
                    val slotW = w / slots
                    val wickW = 1.dp.toPx()
                    val borderW = 1.dp.toPx()
                    val bodyW = (slotW * 0.58f).coerceIn(2.dp.toPx(), 8.dp.toPx())
                    val padY = 3.dp.toPx()
                    val drawableH = (h - padY * 2f).coerceAtLeast(1f)

                    var minLow = Float.MAX_VALUE
                    var maxHigh = Float.MIN_VALUE
                    visible.forEach { candle ->
                        if (candle.low < minLow) minLow = candle.low
                        if (candle.high > maxHigh) maxHigh = candle.high
                    }
                    val rawRange = maxHigh - minLow
                    val pad = if (rawRange < 0.001f) maxOf(maxHigh, 1f) * 0.2f else rawRange * 0.12f
                    val top = maxHigh + pad
                    val bottom = (minLow - pad).coerceAtLeast(0f)
                    val span = (top - bottom).coerceAtLeast(0.001f)
                    fun yFor(v: Float): Float = padY + drawableH * (top - v) / span

                    val gridColor = colors.onSurface.copy(alpha = 0.07f)
                    val dash = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))
                    for (line in 0..3) {
                        val y = padY + drawableH * line / 3f
                        drawLine(
                            color = gridColor,
                            start = Offset(0f, y),
                            end = Offset(w, y),
                            strokeWidth = 1.dp.toPx(),
                            pathEffect = if (line == 0 || line == 3) null else dash,
                        )
                    }
                    // Session-like vertical grid every 6 candles.
                    val columnStep = slotW * 6f
                    var columnX = w - columnStep
                    while (columnX > 1f) {
                        drawLine(
                            color = gridColor,
                            start = Offset(columnX, padY),
                            end = Offset(columnX, padY + drawableH),
                            strokeWidth = 1.dp.toPx(),
                            pathEffect = dash,
                        )
                        columnX -= columnStep
                    }

                    val last = visible.last()
                    val lastCloseY = yFor(last.close)
                    val lastTone = candleTone(last, upColor, downColor, flatColor)
                    drawLine(
                        color = lastTone.copy(alpha = 0.38f),
                        start = Offset(0f, lastCloseY),
                        end = Offset(w, lastCloseY),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = dash,
                    )

                    val minBodyH = 1.5.dp.toPx()
                    visible.forEachIndexed { i, candle ->
                        val x = w - (count - i - 0.5f) * slotW
                        val tone = candleTone(candle, upColor, downColor, flatColor)
                        val yHigh = yFor(candle.high)
                        val yLow = yFor(candle.low)
                        val yOpen = yFor(candle.open)
                        val yClose = yFor(candle.close)
                        val rawTop = minOf(yOpen, yClose)
                        val rawBottom = maxOf(yOpen, yClose)
                        val rawHeight = rawBottom - rawTop
                        val bodyHeight = rawHeight.coerceAtLeast(minBodyH)
                        val bodyTop = if (rawHeight < minBodyH) {
                            (rawTop + rawBottom - bodyHeight) / 2f
                        } else {
                            rawTop
                        }
                        val bodyBottom = bodyTop + bodyHeight
                        val left = x - bodyW / 2f
                        val right = x + bodyW / 2f

                        if (inspecting && i == selected) {
                            drawLine(
                                color = colors.onSurface.copy(alpha = 0.30f),
                                start = Offset(x, 0f),
                                end = Offset(x, h),
                                strokeWidth = 1.dp.toPx(),
                                pathEffect = dash,
                            )
                            drawLine(
                                color = colors.onSurface.copy(alpha = 0.22f),
                                start = Offset(0f, yClose),
                                end = Offset(w, yClose),
                                strokeWidth = 1.dp.toPx(),
                                pathEffect = dash,
                            )
                        }

                        when {
                            candle.isUp -> {
                                // Hollow red candle with a red border, the stock-app default for up bars.
                                if (yHigh < bodyTop) {
                                    drawLine(tone, Offset(x, yHigh), Offset(x, bodyTop), wickW, cap = StrokeCap.Butt)
                                }
                                if (bodyBottom < yLow) {
                                    drawLine(tone, Offset(x, bodyBottom), Offset(x, yLow), wickW, cap = StrokeCap.Butt)
                                }
                                drawRect(
                                    color = tone,
                                    topLeft = Offset(left + borderW / 2f, bodyTop + borderW / 2f),
                                    size = Size(
                                        (bodyW - borderW).coerceAtLeast(0.5f),
                                        (bodyHeight - borderW).coerceAtLeast(0.5f),
                                    ),
                                    style = Stroke(width = borderW),
                                )
                            }
                            candle.isDown -> {
                                // Solid green candle.
                                if (yHigh < yLow) {
                                    drawLine(tone, Offset(x, yHigh), Offset(x, yLow), wickW, cap = StrokeCap.Butt)
                                }
                                drawRect(
                                    color = tone,
                                    topLeft = Offset(left, bodyTop),
                                    size = Size(bodyW, bodyHeight),
                                )
                            }
                            else -> {
                                // Flat second: grey doji line across the body width.
                                if (yHigh < yLow) {
                                    drawLine(tone, Offset(x, yHigh), Offset(x, yLow), wickW, cap = StrokeCap.Butt)
                                }
                                drawLine(
                                    color = tone,
                                    start = Offset(left, yClose),
                                    end = Offset(right, yClose),
                                    strokeWidth = borderW,
                                    cap = StrokeCap.Butt,
                                )
                            }
                        }
                    }
                }
            }
        }
        if (shown != null) {
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val tone = candleTone(shown, upColor, downColor, flatColor)
                OhlcCell("开", formatSpeed(shown.open), tone, Modifier.weight(1f))
                OhlcCell("高", formatSpeed(shown.high), tone, Modifier.weight(1f))
                OhlcCell("低", formatSpeed(shown.low), tone, Modifier.weight(1f))
                OhlcCell("收", formatSpeed(shown.close), tone, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun OhlcCell(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    val colors = MiuixTheme.colorScheme
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote2,
            color = colors.onSurfaceSecondary,
            maxLines = 1,
        )
        Spacer(Modifier.width(3.dp))
        Text(
            text = value,
            style = MiuixTheme.textStyles.footnote2,
            fontWeight = FontWeight.Medium,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Clip,
            softWrap = false,
        )
    }
}

private fun candleTone(candle: SpeedCandle, up: Color, down: Color, flat: Color): Color = when {
    candle.isUp -> up
    candle.isDown -> down
    else -> flat
}

private fun candleIndexAt(x: Float, width: Int, count: Int): Int {
    if (count <= 0 || width <= 0) return -1
    val slotW = width.toFloat() / maxOf(count, 6)
    val fromRight = ((width - x) / slotW).toInt()
    return (count - 1 - fromRight).coerceIn(0, count - 1)
}
