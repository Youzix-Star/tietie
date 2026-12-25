package io.github.youzixstar.tietie.qrxfer

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.core.net.toUri
import io.github.youzixstar.tietie.Logs
import io.github.youzixstar.tietie.OutboxMode
import io.github.youzixstar.tietie.QrRole
import io.github.youzixstar.tietie.QrUiState
import io.github.youzixstar.tietie.SpeedCandleRecorder
import io.github.youzixstar.tietie.StatusTone
import io.github.youzixstar.tietie.Store
import java.io.ByteArrayOutputStream
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.util.Locale

/** One prepared sending session: encodes the fountain stream into QR images. */
class QrSendSession internal constructor(
    container: ByteArray,
    val sessionId: Int,
    val frameBytes: Int,
) {
    val blockLen: Int = frameBytes - OpticalProtocol.HEADER_LEN
    val k: Int = maxOf(1, (container.size + blockLen - 1) / blockLen)
    val totalLen: Int = container.size
    private val encoder = LTEncoder(container, blockLen, sessionId)
    private val payloadFnv = OpticalProtocol.fnv1a(container)
    private val lock = Any()

    @Volatile
    var version: Int = 0
        private set

    fun lockVersion(): Int = synchronized(lock) {
        if (version == 0) version = QrCodec.encode(packedFrame(0L), null).version
        version
    }

    fun renderFrame(seq: Long): Bitmap = synchronized(lock) {
        val encoded = QrCodec.encode(packedFrame(seq), version.takeIf { it > 0 })
        if (version == 0) version = encoded.version
        QrCodec.renderBitmap(encoded.matrix)
    }

    private fun packedFrame(seq: Long): ByteArray {
        val header = FrameHeader(
            sessionId = sessionId,
            seq = seq,
            k = k,
            blockLen = blockLen,
            totalLen = totalLen.toLong(),
            payloadFnv = payloadFnv,
            flags = 0,
        )
        return OpticalProtocol.packFrame(header, encoder.encode(seq))
    }
}

private class QrPrepareException(message: String) : Exception(message)

/**
 * Runs one dynamic-QR transfer: the sender packs the shared outbox into a
 * fountain stream and exposes a [QrSendSession] for the UI to animate; the
 * receiver consumes decoded QR bytes from the camera analyzer, peels the
 * fountain blocks and stores the recovered file/text through [Store].
 */
class QrTransferManager(
    private val context: Context,
    private val store: Store,
    private val emit: (QrUiState) -> Unit,
) {
    private companion object {
        const val TAG = "QRXFER"

        /** Minimum gap between two instantaneous-speed observations fed to the candle recorder. */
        const val RATE_SAMPLE_MS = 200L
    }

    private val lock = Any()
    private val random = SecureRandom()
    private var state = QrUiState()
    private var worker: Thread? = null
    private var sendSession: QrSendSession? = null
    private var receiveIdentity: StreamIdentity? = null
    private var receiveDecoder: LTDecoder? = null
    private var finalizing = false
    private var lastProgressAt = 0L
    private var receiveStartedAt = 0L
    private var sendStartedAt = 0L
    private var ticker: Thread? = null
    private val speedRecorder = SpeedCandleRecorder()
    private var rateSampleAt = 0L
    private var rateSampleEffective = 0
    private var sentRateAt = 0L
    private var sentRateFrames = 0

    private fun resetSpeedLocked() {
        speedRecorder.reset()
        rateSampleAt = 0L
        rateSampleEffective = 0
        sentRateAt = 0L
        sentRateFrames = 0
    }

    @Volatile
    private var stopRequested = false

    @Volatile
    private var generation = 0

    fun currentState(): QrUiState = synchronized(lock) { state }

    fun currentSendSession(): QrSendSession? = synchronized(lock) {
        if (state.running && state.role == QrRole.SEND) sendSession else null
    }

    fun setRole(role: QrRole) {
        synchronized(lock) {
            if (state.running || state.role == role) return
            resetSpeedLocked()
            state = state.copy(
                role = role,
                statusText = "",
                statusTone = StatusTone.NEUTRAL,
                progress = 0f,
                progressText = "",
                payloadName = "",
                payloadBytes = 0,
                frameCount = 0,
                qrVersion = 0,
                elapsedMs = 0L,
                captureFps = 0,
                decodeFps = 0,
                goodputKbPerSec = 0f,
                framesNew = 0,
                framesDup = 0,
                blocksSolved = 0,
                blocksTotal = 0,
                blockLen = 0,
                sentFrames = 0,
                speedCandles = emptyList(),
            )
            emit(state)
        }
    }

    fun setFps(fps: Int) {
        if (fps !in QrSettings.FPS_OPTIONS) return
        synchronized(lock) {
            if (state.running || state.fps == fps) return
            state = state.copy(fps = fps)
            emit(state)
        }
    }

    fun setFrameBytes(bytes: Int) {
        if (bytes !in QrSettings.FRAME_BYTES_OPTIONS) return
        synchronized(lock) {
            if (state.running || state.frameBytes == bytes) return
            state = state.copy(frameBytes = bytes)
            emit(state)
        }
    }

    fun permissionDenied() {
        synchronized(lock) {
            if (state.running) return
            state = state.copy(statusText = "需要相机权限", statusTone = StatusTone.DANGER)
            emit(state)
        }
    }

    fun start() {
        val gen: Int
        val role: QrRole
        val fps: Int
        val frameBytes: Int
        synchronized(lock) {
            if (state.running) return
            stopRequested = false
            gen = ++generation
            role = state.role
            fps = state.fps
            frameBytes = state.frameBytes
            sendSession = null
            receiveIdentity = null
            receiveDecoder = null
            finalizing = false
            lastProgressAt = 0L
            receiveStartedAt = 0L
            sendStartedAt = 0L
            resetSpeedLocked()
            state = state.copy(
                running = true,
                statusText = if (role == QrRole.SEND) "正在打包…" else "打开相机…",
                statusTone = StatusTone.ACCENT,
                progress = 0f,
                progressText = "",
                payloadName = "",
                payloadBytes = 0,
                frameCount = 0,
                qrVersion = 0,
                elapsedMs = 0L,
                captureFps = 0,
                decodeFps = 0,
                goodputKbPerSec = 0f,
                framesNew = 0,
                framesDup = 0,
                blocksSolved = 0,
                blocksTotal = 0,
                blockLen = 0,
                sentFrames = 0,
                speedCandles = emptyList(),
            )
            emit(state)
        }
        startTicker(gen)
        Logs.i(TAG, "start role=$role gen=$gen fps=$fps frameBytes=$frameBytes")
        if (role == QrRole.SEND) {
            worker = Thread({ runSendPrepare(gen, fps, frameBytes) }, "tietie-qr-send").also {
                it.isDaemon = true
                it.start()
            }
        }
    }

    fun stop() {
        val wasRunning: Boolean
        synchronized(lock) {
            stopRequested = true
            generation++
            sendSession = null
            receiveDecoder = null
            receiveIdentity = null
            finalizing = false
            receiveStartedAt = 0L
            sendStartedAt = 0L
            resetSpeedLocked()
            wasRunning = state.running
            if (wasRunning) {
                state = state.copy(
                    running = false,
                    statusText = "已停止",
                    statusTone = StatusTone.NEUTRAL,
                    progress = 0f,
                    progressText = "",
                    elapsedMs = 0L,
                    captureFps = 0,
                    decodeFps = 0,
                    goodputKbPerSec = 0f,
                    framesNew = 0,
                    framesDup = 0,
                    blocksSolved = 0,
                    blocksTotal = 0,
                    blockLen = 0,
                    sentFrames = 0,
                    speedCandles = emptyList(),
                )
                emit(state)
            }
        }
        Logs.i(TAG, "stop running=$wasRunning")
    }

    private fun cancelled(gen: Int): Boolean = stopRequested || gen != generation

    private fun update(gen: Int, transform: (QrUiState) -> QrUiState) {
        synchronized(lock) {
            if (gen != generation) return
            state = transform(state)
            emit(state)
        }
    }

    private fun finish(gen: Int, text: String, tone: StatusTone, success: Boolean) {
        synchronized(lock) {
            if (gen != generation) return
            val stats = state.withReceiverStats(receiveDecoder, SystemClock.elapsedRealtime())
            state = stats.copy(
                running = false,
                statusText = text,
                statusTone = tone,
                progress = if (success) 1f else 0f,
                progressText = if (success) {
                    String.format(
                        Locale.US,
                        "%.1f s · %.1f KB/s",
                        stats.elapsedMs / 1000.0,
                        stats.goodputKbPerSec,
                    )
                } else {
                    ""
                },
            )
            finalizing = false
            receiveDecoder = null
            receiveIdentity = null
            emit(state)
            Logs.i(TAG, "finished role=${state.role} status=$text success=$success")
        }
    }

    // ------------------------------------------------------------------ sender

    private fun runSendPrepare(gen: Int, fps: Int, frameBytes: Int) {
        try {
            val (name, container) = prepareContainer()
            if (cancelled(gen)) return
            val session = QrSendSession(
                container = container,
                sessionId = random.nextInt(0x10000),
                frameBytes = frameBytes,
            )
            val version = session.lockVersion()
            if (cancelled(gen)) return
            synchronized(lock) {
                if (gen != generation) return
                sendSession = session
                sendStartedAt = SystemClock.elapsedRealtime()
                state = state.copy(
                    statusText = if (name.isNotEmpty()) "正在发送 $name" else "正在发送",
                    statusTone = StatusTone.ACCENT,
                    payloadName = name,
                    payloadBytes = container.size,
                    frameCount = session.k,
                    qrVersion = version,
                    fps = fps,
                    frameBytes = frameBytes,
                    blockLen = session.blockLen,
                    blocksTotal = session.k,
                    sentFrames = 0,
                    elapsedMs = 0L,
                )
                emit(state)
            }
            Logs.i(
                TAG,
                "send ready name='$name' container=${container.size}B k=${session.k} " +
                    "blockLen=${session.blockLen} version=$version",
            )
        } catch (e: Exception) {
            if (cancelled(gen)) return
            val message = if (e is QrPrepareException) e.message ?: "准备失败" else "准备失败"
            if (e !is QrPrepareException) Logs.e(TAG, "send prepare failed", e)
            synchronized(lock) {
                if (gen != generation) return
                sendSession = null
                state = state.copy(
                    running = false,
                    statusText = message,
                    statusTone = StatusTone.DANGER,
                    progress = 0f,
                    progressText = "",
                )
                emit(state)
            }
        }
    }

    private fun prepareContainer(): Pair<String, ByteArray> {
        if (store.getOutboxMode() == OutboxMode.FILE) {
            val file = store.getOutgoingFile() ?: throw QrPrepareException("先选择文件")
            if (file.totalSize <= 0L) throw QrPrepareException("文件为空")
            if (file.totalSize > QrSettings.MAX_FILE_BYTES) {
                throw QrPrepareException("文件超过 ${QrSettings.MAX_FILE_BYTES / 1024 / 1024} MB")
            }
            val bytes = readUriBytes(file.uri, file.totalSize.toInt())
                ?: throw QrPrepareException("无法读取文件")
            val type = runCatching { context.contentResolver.getType(file.uri.toUri()) }.getOrNull()
                ?: "application/octet-stream"
            val packed = try {
                OpticalProtocol.packFile(file.name, type, bytes)
            } catch (e: OpticalException) {
                throw QrPrepareException(e.message ?: "打包失败")
            }
            return file.name to packed.container
        }
        val text = store.getOutbox()
        if (text.isBlank()) throw QrPrepareException("先输入文字")
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > QrSettings.MAX_FILE_BYTES) throw QrPrepareException("文字过长")
        val packed = try {
            OpticalProtocol.packFile(
                OpticalProtocol.SNIPPET_FILE_NAME,
                OpticalProtocol.SNIPPET_MEDIA_TYPE,
                bytes,
            )
        } catch (e: OpticalException) {
            throw QrPrepareException(e.message ?: "打包失败")
        }
        return "文字" to packed.container
    }

    private fun readUriBytes(uriString: String, expected: Int): ByteArray? {
        return try {
            val input = context.contentResolver.openInputStream(uriString.toUri()) ?: return null
            input.use { stream ->
                val out = ByteArrayOutputStream(minOf(expected, 256 * 1024))
                val buf = ByteArray(64 * 1024)
                var total = 0
                while (true) {
                    val read = stream.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > QrSettings.MAX_FILE_BYTES) return null
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            }
        } catch (e: Exception) {
            Logs.e(TAG, "read file failed", e)
            null
        }
    }

    // ------------------------------------------------------------------ receiver

    /** Feed one decoded QR payload from the camera analyzer. */
    fun onFrameBytes(bytes: ByteArray) {
        val verdict = OpticalProtocol.classifyFrame(bytes)
        if (verdict != FrameVerdict.Ok) {
            val message = OpticalProtocol.verdictMessage(verdict)
            if (message != null) {
                synchronized(lock) {
                    if (!state.running || state.role != QrRole.RECEIVE) return
                    if (state.statusText != message || state.statusTone != StatusTone.DANGER) {
                        state = state.copy(statusText = message, statusTone = StatusTone.DANGER)
                        emit(state)
                    }
                }
            }
            return
        }
        val parsed = OpticalProtocol.parseFrame(bytes) ?: return
        val (header, block) = parsed
        val identity = OpticalProtocol.streamIdentity(header)
        val gen: Int
        var complete = false
        var decoder: LTDecoder
        synchronized(lock) {
            if (!state.running || state.role != QrRole.RECEIVE || finalizing) return
            gen = generation
            if (identity != receiveIdentity) {
                receiveIdentity = identity
                decoder = LTDecoder(
                    k = header.k,
                    blockLen = header.blockLen,
                    sessionId = header.sessionId,
                    totalLen = header.totalLen.toInt(),
                )
                receiveDecoder = decoder
                lastProgressAt = 0L
                receiveStartedAt = SystemClock.elapsedRealtime()
                resetSpeedLocked()
                state = state.copy(
                    statusText = "正在接收",
                    statusTone = StatusTone.ACCENT,
                    progress = 0f,
                    progressText = "",
                    payloadBytes = header.totalLen.toInt(),
                    blockLen = header.blockLen,
                    blocksTotal = header.k,
                    blocksSolved = 0,
                    framesNew = 0,
                    framesDup = 0,
                    elapsedMs = 0L,
                    goodputKbPerSec = 0f,
                    decodeFps = 0,
                    speedCandles = emptyList(),
                )
                emit(state)
            } else {
                decoder = receiveDecoder ?: return
                if (state.statusTone == StatusTone.DANGER) {
                    state = state.copy(statusText = "正在接收", statusTone = StatusTone.ACCENT)
                    emit(state)
                }
            }
            decoder.addFrame(header.seq, block)
            val now = SystemClock.elapsedRealtime()
            if (decoder.isComplete) {
                finalizing = true
                complete = true
                state = state.withReceiverStats(decoder, now).copy(
                    statusText = "正在还原…",
                    progress = 0.99f,
                    progressText = "100%",
                )
                emit(state)
            } else {
                if (now - lastProgressAt >= 100L) {
                    lastProgressAt = now
                    val fraction = progressFraction(decoder)
                    val percent = (fraction * 100).toInt()
                    val stats = state.withReceiverStats(decoder, now)
                    val rate = String.format(Locale.US, "%.1f KB/s", stats.goodputKbPerSec)
                    state = stats.copy(
                        progress = fraction,
                        progressText = "$percent% · ${decoder.solvedCount}/${decoder.k} 块 · $rate",
                    )
                    emit(state)
                }
            }
        }
        if (complete) {
            val finalDecoder = receiveDecoder ?: return
            finalizing = true
            worker = Thread({ finalize(gen, finalDecoder, header.payloadFnv) }, "tietie-qr-finalize").also {
                it.isDaemon = true
                it.start()
            }
        }
    }

    private fun progressFraction(decoder: LTDecoder): Float {
        val k = maxOf(1, decoder.k)
        val uniqueFrames = maxOf(0, decoder.framesNew - decoder.framesRedundant)
        val solved = decoder.solvedCount
        val expectedFrames = maxOf(k + 1, kotlin.math.ceil(k * 1.02).toInt())
        val redundancy = (expectedFrames - k).coerceAtLeast(1)
        var frameFraction: Double = when {
            uniqueFrames < k -> 0.86 * (uniqueFrames.toDouble() / k)
            uniqueFrames <= expectedFrames ->
                0.86 + 0.10 * ((uniqueFrames - k).toDouble() / redundancy)
            else -> 0.96 + 0.03 * (1 - kotlin.math.exp(-(uniqueFrames - expectedFrames).toDouble() / redundancy))
        }
        if (solved > 0) {
            val lead = 0.12 * k
            frameFraction = minOf(frameFraction, 0.86 * minOf(1.0, (solved + lead) / k))
        }
        val decodedFraction = 0.99 * minOf(1.0, solved.toDouble() / k)
        return minOf(0.99, maxOf(frameFraction, decodedFraction)).toFloat()
    }

    private fun finalize(gen: Int, decoder: LTDecoder, payloadFnv: Int) {
        try {
            val container = decoder.assemble() ?: throw OpticalException("数据不完整")
            if (OpticalProtocol.fnv1a(container) != payloadFnv) throw OpticalException("校验失败")
            val file = OpticalProtocol.unpackFile(container)
            if (!OpticalProtocol.verifyFile(file)) throw OpticalException("SHA-256 校验失败")
            if (cancelled(gen)) return
            if (OpticalProtocol.isSnippet(file)) {
                val text = decodeUtf8Strict(file.bytes) ?: throw OpticalException("文字编码无效")
                store.receiveOpticalText(text)
                finish(gen, "已收到文字", StatusTone.ACCENT, success = true)
            } else {
                val entry = store.receiveOpticalFile(file.name, file.bytes)
                    ?: throw OpticalException("保存失败")
                finish(gen, "已收到 ${entry.fileName}", StatusTone.ACCENT, success = true)
            }
        } catch (e: Exception) {
            if (cancelled(gen)) return
            Logs.w(TAG, "finalize failed: ${e.message}")
            finish(gen, e.message ?: "还原失败", StatusTone.DANGER, success = false)
        }
    }

    /** Camera analyzer reports its sliding-window capture/decode rates. */
    fun onDecoderStats(captureFps: Int, decodeFps: Int) {
        synchronized(lock) {
            if (!state.running || state.role != QrRole.RECEIVE) return
            if (state.captureFps == captureFps && state.decodeFps == decodeFps) return
            state = state.copy(captureFps = captureFps, decodeFps = decodeFps)
            emit(state)
        }
    }

    /** Sender UI reports how many frames it has displayed so far. */
    fun onSentFrames(frames: Int) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (!state.running || state.role != QrRole.SEND || sendSession == null) return
            if (state.sentFrames == frames) return
            var candles = speedRecorder.snapshot()
            if (sentRateAt == 0L) {
                sentRateAt = now
                sentRateFrames = frames
            } else {
                val dt = now - sentRateAt
                if (dt >= RATE_SAMPLE_MS) {
                    val delta = (frames - sentRateFrames).coerceAtLeast(0)
                    val rate = delta * state.frameBytes / 1024f / (dt / 1000f)
                    sentRateAt = now
                    sentRateFrames = frames
                    candles = speedRecorder.sample(now, rate)
                }
            }
            state = state.copy(sentFrames = frames, speedCandles = candles)
            emit(state)
        }
    }

    private fun QrUiState.withReceiverStats(decoder: LTDecoder?, now: Long): QrUiState {
        val elapsed = if (receiveStartedAt > 0L) (now - receiveStartedAt).coerceAtLeast(0L) else 0L
        val d = decoder
        val effective = if (d != null) (d.framesNew - d.framesRedundant).coerceAtLeast(0) else 0
        val overhead = if (d != null && d.k <= 1) 1.0 else 1.02
        val goodput = if (d != null && elapsed > 0L) {
            (effective.toDouble() * d.blockLen / overhead / 1024.0 / maxOf(0.1, elapsed / 1000.0))
                .toFloat()
        } else {
            0f
        }
        var candles = speedRecorder.snapshot()
        if (d != null && elapsed > 0L) {
            val dt = now - rateSampleAt
            when {
                rateSampleAt == 0L -> {
                    rateSampleAt = now
                    rateSampleEffective = effective
                }
                dt >= RATE_SAMPLE_MS -> {
                    val delta = (effective - rateSampleEffective).coerceAtLeast(0)
                    val instant = if (dt > 0L) {
                        (delta.toDouble() * d.blockLen / overhead / 1024.0 / (dt / 1000.0)).toFloat()
                    } else {
                        0f
                    }
                    rateSampleAt = now
                    rateSampleEffective = effective
                    candles = speedRecorder.sample(now, instant)
                }
            }
        }
        return copy(
            elapsedMs = elapsed,
            goodputKbPerSec = goodput,
            framesNew = d?.framesNew ?: framesNew,
            framesDup = d?.framesDup ?: framesDup,
            blocksSolved = d?.solvedCount ?: blocksSolved,
            blocksTotal = d?.k ?: blocksTotal,
            blockLen = d?.blockLen ?: blockLen,
            speedCandles = candles,
        )
    }

    private fun startTicker(gen: Int) {
        ticker?.interrupt()
        ticker = Thread({
            while (!cancelled(gen)) {
                try {
                    Thread.sleep(500L)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (cancelled(gen)) return@Thread
                synchronized(lock) {
                    if (gen != generation || !state.running) return@Thread
                    val now = SystemClock.elapsedRealtime()
                    val updated = if (state.role == QrRole.RECEIVE) {
                        if (receiveStartedAt > 0L) state.withReceiverStats(receiveDecoder, now) else null
                    } else {
                        if (sendStartedAt > 0L) {
                            state.copy(elapsedMs = (now - sendStartedAt).coerceAtLeast(0L))
                        } else {
                            null
                        }
                    }
                    if (updated != null && updated != state) {
                        state = updated
                        emit(state)
                    }
                }
            }
        }, "tietie-qr-stats").also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String? = try {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    } catch (_: Exception) {
        null
    }
}
