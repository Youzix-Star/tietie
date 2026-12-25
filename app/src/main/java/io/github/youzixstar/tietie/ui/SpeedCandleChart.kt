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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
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
 * Transfer-speed preview drawn as a candlestick (K-line) chart: each candle is
 * one second of KB/s (open / high / low / close). Up seconds are red and down
 * seconds green, following the domestic market convention. Tap or drag across
 * the chart to inspect a candle; release/tap elsewhere to keep browsing.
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
    val upColor = if (dark) Color(0xFFFF6B6E) else Color(0xFFE5484D)
    val downColor = if (dark) Color(0xFF3DD68C) else Color(0xFF1F9D63)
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
            .clip(RoundedCornerShape(16.dp))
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
                .height(64.dp)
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
                    val wickW = 1.5.dp.toPx()
                    val bodyW = (slotW * 0.56f).coerceIn(2.dp.toPx(), 9.dp.toPx())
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

                    val gridColor = colors.onSurface.copy(alpha = 0.08f)
                    val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
                    for (line in 0..2) {
                        val y = padY + drawableH * line / 2f
                        drawLine(
                            color = gridColor,
                            start = Offset(0f, y),
                            end = Offset(w, y),
                            strokeWidth = 1.dp.toPx(),
                            pathEffect = dash,
                        )
                    }

                    val last = visible.last()
                    val lastCloseY = yFor(last.close)
                    val lastTone = candleTone(last, upColor, downColor, flatColor)
                    drawLine(
                        color = lastTone.copy(alpha = 0.32f),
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
                        if (inspecting && i == selected) {
                            drawLine(
                                color = colors.onSurface.copy(alpha = 0.22f),
                                start = Offset(x, 0f),
                                end = Offset(x, h),
                                strokeWidth = 1.dp.toPx(),
                            )
                        }
                        drawLine(
                            color = tone,
                            start = Offset(x, yHigh),
                            end = Offset(x, yLow),
                            strokeWidth = wickW,
                            cap = StrokeCap.Round,
                        )
                        if (candle.isUp || candle.isDown) {
                            val rawTop = minOf(yOpen, yClose)
                            val rawBottom = maxOf(yOpen, yClose)
                            val bodyH = (rawBottom - rawTop).coerceAtLeast(minBodyH)
                            val bodyTop = if (rawBottom - rawTop < minBodyH) {
                                (rawTop + rawBottom - bodyH) / 2f
                            } else {
                                rawTop
                            }
                            drawRoundRect(
                                color = tone,
                                topLeft = Offset(x - bodyW / 2f, bodyTop),
                                size = Size(bodyW, bodyH),
                                cornerRadius = CornerRadius(minOf(1.5.dp.toPx(), bodyW / 3f)),
                            )
                        } else {
                            // Flat second (open == close): draw a doji bar.
                            val barW = (bodyW * 0.8f).coerceAtLeast(3.dp.toPx())
                            drawLine(
                                color = tone,
                                start = Offset(x - barW / 2f, yClose),
                                end = Offset(x + barW / 2f, yClose),
                                strokeWidth = wickW,
                                cap = StrokeCap.Round,
                            )
                        }
                        if (i == visible.lastIndex) {
                            drawCircle(color = tone, radius = 2.5.dp.toPx(), center = Offset(x, yClose))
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
