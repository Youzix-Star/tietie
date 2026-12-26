package io.github.youzixstar.tietie.ui

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import android.util.Size
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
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
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import io.github.youzixstar.tietie.HistoryEntry
import io.github.youzixstar.tietie.OutboxMode
import io.github.youzixstar.tietie.QrRole
import io.github.youzixstar.tietie.QrUiState
import io.github.youzixstar.tietie.StatusTone
import io.github.youzixstar.tietie.Store
import io.github.youzixstar.tietie.TieTieUiState
import io.github.youzixstar.tietie.Logs
import io.github.youzixstar.tietie.protocol.Utf8
import io.github.youzixstar.tietie.qrxfer.QrSendSession
import io.github.youzixstar.tietie.quietly
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.TabRow
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.glass.GlassFloatingActionButton
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Scan
import top.yukonga.miuix.kmp.icon.symbol.Send
import top.yukonga.miuix.kmp.material.GlassStyle
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import zxingcpp.BarcodeReader
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class QrActions(
    val onRoleChange: (QrRole) -> Unit,
    val onToggle: () -> Unit,
    val onFpsChange: (Int) -> Unit,
    val onFrameBytesChange: (Int) -> Unit,
    val onQrBytes: (ByteArray) -> Unit,
    val onDecoderStats: (captureFps: Int, decodeFps: Int) -> Unit,
    val onSentFrames: (frames: Int) -> Unit,
    val sendSession: () -> QrSendSession?,
)

@Composable
internal fun QrSendPage(
    state: TieTieUiState,
    listState: LazyListState,
    scrollBehavior: ScrollBehavior,
    innerPadding: PaddingValues,
    outboxBytes: Int,
    backdrop: Backdrop?,
    glassStyle: GlassStyle,
    actions: QrActions,
    onOutboxTextChange: (String) -> Unit,
    onModeSelected: (OutboxMode) -> Unit,
    onPickFile: () -> Unit,
    onClearOutgoingFile: () -> Unit,
    onRestartOutgoingFile: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val focusManager = LocalFocusManager.current
    val qr = state.qr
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
            QrStatusCard(qr)
        }
        item(key = "mode") {
            val tabs = listOf("文字", "文件")
            val selected = if (state.outboxMode == OutboxMode.FILE) 1 else 0
            val onSelect: (Int) -> Unit = { index ->
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                if (!qr.running) {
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
        item(key = "code") {
            GlassCard(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 24.dp,
                insideMargin = PaddingValues(12.dp),
            ) {
                val session = if (qr.running && qr.role == QrRole.SEND) actions.sendSession() else null
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.White),
                    contentAlignment = Alignment.Center,
                ) {
                    if (session != null) {
                        QrFrameView(
                            session = session,
                            fps = qr.fps,
                            onSentFrames = actions.onSentFrames,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(6.dp),
                        )
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                imageVector = MiuixIcons.Symbol.Scan.toImageVector(),
                                contentDescription = null,
                                modifier = Modifier.size(32.dp),
                                tint = Color(0xFF888888),
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = if (qr.running) "正在准备…" else "点击下方按钮开始发送",
                                style = MiuixTheme.textStyles.body2,
                                color = Color(0xFF777777),
                            )
                        }
                    }
                }
            }
        }
        if (qr.running && qr.qrVersion > 0) {
            item(key = "metrics") {
                QrMetricsCard(qr)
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
                editable = !qr.running,
            )
        }
    }
}

@Composable
internal fun QrReceivePage(
    state: TieTieUiState,
    listState: LazyListState,
    scrollBehavior: ScrollBehavior,
    innerPadding: PaddingValues,
    actions: QrActions,
    onShowClearDialog: () -> Unit,
    onOpenFile: (HistoryEntry) -> Unit,
    onShareFile: (HistoryEntry) -> Unit,
    onCopyText: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val qr = state.qr
    val scanning = qr.running && qr.role == QrRole.RECEIVE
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
            QrStatusCard(qr)
        }
        item(key = "camera") {
            GlassCard(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 24.dp,
                insideMargin = PaddingValues(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(310.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(colors.surfaceContainerHigh),
                    contentAlignment = Alignment.Center,
                ) {
                    if (scanning) {
                        QrCameraPreview(
                            onBytes = actions.onQrBytes,
                            onDecoderStats = actions.onDecoderStats,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                imageVector = MiuixIcons.Symbol.Scan.toImageVector(),
                                contentDescription = null,
                                modifier = Modifier.size(32.dp),
                                tint = colors.onSurfaceSecondary,
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = "点击下方按钮打开相机",
                                style = MiuixTheme.textStyles.body2,
                                color = colors.onSurfaceSecondary,
                            )
                        }
                    }
                }
            }
        }
        if (qr.elapsedMs > 0L || qr.blocksTotal > 0) {
            item(key = "metrics") {
                QrMetricsCard(qr)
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
private fun QrStatusCard(qr: QrUiState) {
    val colors = MiuixTheme.colorScheme
    val dotColor by animateColorAsState(
        targetValue = when (qr.statusTone) {
            StatusTone.ACCENT -> colors.primary
            StatusTone.DANGER -> colors.error
            StatusTone.NEUTRAL -> colors.onSurfaceSecondary
        },
        animationSpec = tween(220),
        label = "qrStatusDot",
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
                    text = "动态二维码",
                    style = MiuixTheme.textStyles.subtitle,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                val detail = when {
                    qr.role == QrRole.SEND && qr.qrVersion > 0 -> "V${qr.qrVersion} · ${qr.frameBytes} B"
                    qr.role == QrRole.SEND -> "${qr.frameBytes} B"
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
            if (qr.statusText.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Crossfade(
                    targetState = qr.statusText,
                    animationSpec = tween(160),
                    label = "qrStatusText",
                ) { text ->
                    Text(
                        text = text,
                        style = MiuixTheme.textStyles.body2,
                        color = when (qr.statusTone) {
                            StatusTone.ACCENT -> colors.primary
                            StatusTone.DANGER -> colors.error
                            else -> colors.onSurfaceSecondary
                        },
                    )
                }
            }
            if (qr.role == QrRole.RECEIVE && (qr.running || qr.progress > 0f)) {
                Spacer(Modifier.height(10.dp))
                ProgressBar(fraction = qr.progress)
                if (qr.progressText.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = qr.progressText,
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceSecondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun QrFrameView(
    session: QrSendSession,
    fps: Int,
    onSentFrames: (Int) -> Unit,
    modifier: Modifier,
) {
    val holder = remember { arrayOfNulls<ImageView>(1) }
    LaunchedEffect(session, fps) {
        var seq = 0L
        var lastReport = 0L
        val period = (1000L / fps.coerceAtLeast(1)).coerceAtLeast(16L)
        while (isActive) {
            val started = SystemClock.uptimeMillis()
            val bitmap = withContext(Dispatchers.Default) { session.renderFrame(seq) }
            seq++
            val view = holder[0]
            if (view != null) {
                view.setImageBitmap(bitmap)
                (view.drawable as? BitmapDrawable)?.isFilterBitmap = false
            }
            if (started - lastReport >= 400L) {
                lastReport = started
                onSentFrames(seq.toInt())
            }
            val elapsed = SystemClock.uptimeMillis() - started
            if (elapsed < period) delay(period - elapsed)
        }
    }
    AndroidView(
        factory = { ctx ->
            ImageView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(android.graphics.Color.WHITE)
                holder[0] = this
            }
        },
        modifier = modifier,
    )
}

@Composable
private fun QrCameraPreview(
    onBytes: (ByteArray) -> Unit,
    onDecoderStats: (captureFps: Int, decodeFps: Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    CameraQrPreview(
        onDecoded = { bytes, _, _, _ -> onBytes(bytes) },
        onStats = onDecoderStats,
        modifier = modifier,
    )
}

/** One-shot QR scanner for scanning Wi-Fi / URL payloads (e.g. hotspot join). */
@Composable
internal fun QrScannerPreview(
    onResult: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val handled = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val mainExecutor = remember(context) { ContextCompat.getMainExecutor(context) }
    CameraQrPreview(
        onDecoded = { bytes, _, _, _ ->
            if (bytes.isNotEmpty()) {
                val text = String(bytes, Charsets.UTF_8)
                if (text.isNotEmpty() && handled.compareAndSet(false, true)) {
                    mainExecutor.execute { onResult(text) }
                }
            }
        },
        onStats = null,
        modifier = modifier,
    )
}

@Composable
private fun CameraQrPreview(
    onDecoded: (bytes: ByteArray, corners: FloatArray, frameWidth: Int, frameHeight: Int) -> Unit,
    onStats: ((captureFps: Int, decodeFps: Int) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = remember(context) {
        var ctx: Context? = context
        var owner: LifecycleOwner? = null
        while (ctx != null) {
            if (ctx is LifecycleOwner) {
                owner = ctx
                break
            }
            ctx = (ctx as? ContextWrapper)?.baseContext
        }
        owner
    }
    val accent = MiuixTheme.colorScheme.primary
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    val overlayView = remember {
        QrOverlayView(context).apply { accentColor = accent.toArgb() }
    }
    SideEffect { overlayView.accentColor = accent.toArgb() }
    val container = remember {
        FrameLayout(context).apply {
            addView(
                previewView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                overlayView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
    }
    DisposableEffect(lifecycleOwner) {
        var provider: ProcessCameraProvider? = null
        var executor: ExecutorService? = null
        var bound = false
        var disposed = false
        val analyzer = QrFrameAnalyzer(
            onDecoded = { bytes, corners, frameWidth, frameHeight ->
                overlayView.post { overlayView.setLock(corners, frameWidth, frameHeight) }
                onDecoded(bytes, corners, frameWidth, frameHeight)
            },
            onStats = onStats ?: { _, _ -> },
        )
        val future = ProcessCameraProvider.getInstance(context)
        val listener = Runnable {
            if (disposed) return@Runnable
            try {
                val p = future.get()
                provider = p
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    // Rotate in CameraX's native pipeline so zxing-cpp always
                    // receives an upright Y plane with rotation 0.
                    .setOutputImageRotationEnabled(true)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(1280, 960),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                ),
                            )
                            .build(),
                    )
                    .build()
                val exec = Executors.newSingleThreadExecutor()
                executor = exec
                analysis.setAnalyzer(exec, analyzer)
                if (lifecycleOwner != null) {
                    p.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis,
                    )
                    bound = true
                }
            } catch (e: Exception) {
                Logs.w("QR", "bind camera failed: ${e.message}")
            }
        }
        future.addListener(listener, ContextCompat.getMainExecutor(context))
        onDispose {
            disposed = true
            quietly { if (bound) provider?.unbindAll() }
            overlayView.clearLock()
            executor?.shutdownNow()
        }
    }
    AndroidView(
        factory = { container },
        modifier = modifier,
    )
}

/** Corner brackets hugging the last decoded QR, fading out after a short loss. */
private class QrOverlayView(context: Context) : View(context) {
    private companion object {
        const val FADE_MS = 700L
    }

    private val density = resources.displayMetrics.density
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 8f * density
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 3f * density
    }
    private val cornerVx = FloatArray(4)
    private val cornerVy = FloatArray(4)
    private val cornerPath = Path()

    private var accent = 0xFF3D5AFE.toInt()

    var accentColor: Int
        get() = accent
        set(value) {
            if (accent != value) {
                accent = value
                invalidate()
            }
        }

    @Volatile
    private var corners: FloatArray? = null

    @Volatile
    private var frameWidth = 0

    @Volatile
    private var frameHeight = 0

    @Volatile
    private var lastSeen = 0L

    fun setLock(newCorners: FloatArray, fw: Int, fh: Int) {
        if (newCorners.size < 8) return
        corners = newCorners.copyOf()
        frameWidth = fw
        frameHeight = fh
        lastSeen = SystemClock.uptimeMillis()
        invalidate()
    }

    fun clearLock() {
        corners = null
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val pts = corners ?: return
        val fw = frameWidth
        val fh = frameHeight
        if (fw <= 0 || fh <= 0 || width <= 0 || height <= 0) return
        val age = SystemClock.uptimeMillis() - lastSeen
        if (age > FADE_MS) {
            corners = null
            return
        }
        val alpha = (1f - age.toFloat() / FADE_MS).coerceIn(0f, 1f)
        // PreviewView uses FILL_CENTER, so scale to cover and center the crop.
        val scale = maxOf(width.toFloat() / fw, height.toFloat() / fh)
        val offX = (width - fw * scale) / 2f
        val offY = (height - fh * scale) / 2f
        val vx = cornerVx
        val vy = cornerVy
        var cx = 0f
        var cy = 0f
        for (i in 0 until 4) {
            vx[i] = offX + pts[i * 2] * scale
            vy[i] = offY + pts[i * 2 + 1] * scale
            cx += vx[i]
            cy += vy[i]
        }
        cx /= 4f
        cy /= 4f
        // Sit slightly outside the code so modules stay uncovered.
        for (i in 0 until 4) {
            vx[i] = cx + (vx[i] - cx) * 1.07f
            vy[i] = cy + (vy[i] - cy) * 1.07f
        }
        val path = cornerPath.apply { rewind() }
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            val k = (i + 3) % 4
            val x = vx[i]
            val y = vy[i]
            val djx = vx[j] - x
            val djy = vy[j] - y
            val dkx = vx[k] - x
            val dky = vy[k] - y
            val lenJ = kotlin.math.hypot(djx.toDouble(), djy.toDouble()).toFloat()
            val lenK = kotlin.math.hypot(dkx.toDouble(), dky.toDouble()).toFloat()
            val len = 0.24f * minOf(lenJ, lenK)
            if (len <= 0f || lenJ <= 0f || lenK <= 0f) continue
            path.moveTo(x + djx / lenJ * len, y + djy / lenJ * len)
            path.lineTo(x, y)
            path.lineTo(x + dkx / lenK * len, y + dky / lenK * len)
        }
        glowPaint.color = accent
        glowPaint.alpha = (110f * alpha).toInt().coerceIn(0, 255)
        strokePaint.color = accent
        strokePaint.alpha = (255f * alpha).toInt().coerceIn(0, 255)
        canvas.drawPath(path, glowPaint)
        canvas.drawPath(path, strokePaint)
        postInvalidateOnAnimation()
    }
}

/**
 * Decodes every camera frame with zxing-cpp's native QR reader on the Y plane
 * directly (no copy, no Java binarizer). Once locked, only a padded crop
 * around the last symbol is scanned; full frames are kept as fallback.
 */
private class QrFrameAnalyzer(
    private val onDecoded: (bytes: ByteArray, corners: FloatArray, width: Int, height: Int) -> Unit,
    private val onStats: (captureFps: Int, decodeFps: Int) -> Unit,
) : ImageAnalysis.Analyzer {
    private companion object {
        const val TRACK_TTL_MS = 1500L
    }

    private val reader = BarcodeReader(
        BarcodeReader.Options(
            formats = setOf(BarcodeReader.Format.QR_CODE),
            tryHarder = false,
            tryRotate = false,
            tryInvert = false,
            tryDownscale = false,
            isPure = false,
            binarizer = BarcodeReader.Binarizer.LOCAL_AVERAGE,
            maxNumberOfSymbols = 1,
            textMode = BarcodeReader.TextMode.PLAIN,
        ),
    )
    private val captureCounter = AtomicInteger(0)
    private val decodeCounter = AtomicInteger(0)
    private val statsLock = Any()
    private var tracked: Rect? = null
    private var trackedAt = 0L

    @Volatile
    private var statsAt = SystemClock.elapsedRealtime()

    override fun analyze(image: ImageProxy) {
        try {
            val width = image.width
            val height = image.height
            if (width <= 0 || height <= 0) return
            captureCounter.incrementAndGet()
            publishStats()
            val now = SystemClock.elapsedRealtime()
            val recent = tracked?.takeIf {
                now - trackedAt <= TRACK_TTL_MS &&
                    it.left >= 0 && it.top >= 0 && it.right <= width && it.bottom <= height &&
                    it.width() > 0 && it.height() > 0
            }
            var offsetX = 0
            var offsetY = 0
            var found: BarcodeReader.Result? = null
            if (recent != null) {
                image.setCropRect(recent)
                offsetX = recent.left
                offsetY = recent.top
                found = firstPayload(reader.read(image))
            }
            if (found == null) {
                image.setCropRect(Rect(0, 0, width, height))
                offsetX = 0
                offsetY = 0
                found = firstPayload(reader.read(image))
            }
            val result = found
            val payload = result?.bytes
            if (result != null && payload != null && payload.isNotEmpty()) {
                decodeCounter.incrementAndGet()
                publishStats()
                val p = result.position
                val corners = floatArrayOf(
                    (p.topLeft.x + offsetX).toFloat(), (p.topLeft.y + offsetY).toFloat(),
                    (p.topRight.x + offsetX).toFloat(), (p.topRight.y + offsetY).toFloat(),
                    (p.bottomRight.x + offsetX).toFloat(), (p.bottomRight.y + offsetY).toFloat(),
                    (p.bottomLeft.x + offsetX).toFloat(), (p.bottomLeft.y + offsetY).toFloat(),
                )
                updateTracked(corners, width, height)
                trackedAt = SystemClock.elapsedRealtime()
                onDecoded(payload, corners, width, height)
            } else if (recent != null && SystemClock.elapsedRealtime() - trackedAt > TRACK_TTL_MS) {
                tracked = null
            }
        } catch (_: Exception) {
            // A failed frame is simply skipped.
        } finally {
            image.close()
        }
    }

    private fun firstPayload(results: List<BarcodeReader.Result>): BarcodeReader.Result? {
        for (r in results) {
            val b = r.bytes
            if (b != null && b.isNotEmpty()) return r
        }
        return null
    }

    private fun updateTracked(corners: FloatArray, width: Int, height: Int) {
        var minX = corners[0]
        var maxX = corners[0]
        var minY = corners[1]
        var maxY = corners[1]
        for (i in 1 until 4) {
            val x = corners[i * 2]
            val y = corners[i * 2 + 1]
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        val w = maxX - minX
        val h = maxY - minY
        if (w < 32f || h < 32f) return
        val marginX = maxOf(12f, w * 0.22f)
        val marginY = maxOf(12f, h * 0.22f)
        val left = (minX - marginX).toInt().coerceAtLeast(0)
        val top = (minY - marginY).toInt().coerceAtLeast(0)
        val right = (maxX + marginX).toInt().coerceAtMost(width)
        val bottom = (maxY + marginY).toInt().coerceAtMost(height)
        if (right - left < 64 || bottom - top < 64) return
        tracked = Rect(left, top, right, bottom)
    }

    /** Sliding ~500 ms window rates, so the UI shows live capture/decode fps. */
    private fun publishStats() {
        val now = SystemClock.elapsedRealtime()
        if (now - statsAt < 500L) return
        synchronized(statsLock) {
            val t = SystemClock.elapsedRealtime()
            val elapsed = t - statsAt
            if (elapsed < 500L) return
            val captures = captureCounter.getAndSet(0)
            val decodes = decodeCounter.getAndSet(0)
            statsAt = t
            onStats(
                Math.round(captures * 1000f / elapsed),
                Math.round(decodes * 1000f / elapsed),
            )
        }
    }
}

@Composable
private fun QrMetricsCard(qr: QrUiState) {
    val colors = MiuixTheme.colorScheme
    val cells: List<Pair<String, String>> = if (qr.role == QrRole.SEND) {
        val rate = qr.frameBytes * qr.fps / 1024f
        listOf(
            "速度" to String.format(Locale.US, "%.1f KB/s", rate),
            "已发帧" to qr.sentFrames.toString(),
            "帧率" to "${qr.fps} fps",
            "每帧" to "${qr.frameBytes} B",
            "源块数" to qr.blocksTotal.toString(),
            "分块" to "${qr.blockLen} B",
            "大小" to formatBytes(qr.payloadBytes),
            "已用时间" to formatElapsed(qr.elapsedMs),
        )
    } else {
        listOf(
            "速度" to String.format(Locale.US, "%.1f KB/s", qr.goodputKbPerSec),
            "捕获" to "${qr.captureFps} fps",
            "解码" to "${qr.decodeFps} fps",
            "已用时间" to formatElapsed(qr.elapsedMs),
            "新帧 / 重复" to "${qr.framesNew} / ${qr.framesDup}",
            "已解块" to "${qr.blocksSolved} / ${qr.blocksTotal}",
            "分块" to "${qr.blockLen} B",
            "大小" to formatBytes(qr.payloadBytes),
        )
    }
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
            SpeedCandleChart(
                candles = qr.speedCandles,
                formatSpeed = { String.format(Locale.US, "%.1f KB/s", it) },
            )
            Spacer(Modifier.height(12.dp))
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

private fun formatBytes(bytes: Int): String = when {
    bytes <= 0 -> "—"
    bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1048576f)
    bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024f)
    else -> "$bytes B"
}

private fun formatElapsed(ms: Long): String {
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
internal fun QrActionBar(
    role: QrRole,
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
        label = "qrFabFill",
    )
    val fabAlpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.55f,
        animationSpec = tween(180),
        label = "qrFabAlpha",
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
                            role == QrRole.RECEIVE -> MiuixIcons.Symbol.Scan.toImageVector()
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
                            role == QrRole.RECEIVE -> "扫描"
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
