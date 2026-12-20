package io.github.youzixstar.tietie.audio

import android.content.Context
import android.media.AudioRecord
import android.os.SystemClock
import io.github.youzixstar.tietie.AudioRole
import io.github.youzixstar.tietie.AudioUiState
import io.github.youzixstar.tietie.Logs
import io.github.youzixstar.tietie.OutboxMode
import io.github.youzixstar.tietie.StatusTone
import io.github.youzixstar.tietie.Store
import io.github.youzixstar.tietie.protocol.FileEvent
import java.util.concurrent.Executors
import kotlin.random.Random

private class AudioLinkException(message: String) : Exception(message)

/**
 * Runs one acoustic transfer side (sender or receiver) on a worker thread and
 * publishes progress through [emit].
 *
 * The sender plays modem frames through the speaker and listens with a fresh
 * microphone capture after every frame for an ACK/NAK control tone. The
 * receiver keeps the microphone open, demodulates frames, stores every chunk
 * through [Store] (files reuse the same `FileAssembler` as NFC transfers) and
 * answers with ACK only after the chunk has been written.
 */
class AudioTransferManager(
    context: Context,
    private val store: Store,
    private val emit: (AudioUiState) -> Unit,
) {
    private companion object {
        const val TAG = "AUDIO"
        const val FRAME_DURATION_MS = 5320L
        const val LISTEN_TIMEOUT_MS = 900L
        const val ECHO_GUARD_MS = 130L
        const val ACK_SETTLE_MS = 340L
        const val RETRY_GAP_MS = 80L
    }

    private val lock = Any()
    private var state = AudioUiState()
    private var worker: Thread? = null

    @Volatile
    private var stopRequested = false

    @Volatile
    private var generation = 0

    fun currentState(): AudioUiState = synchronized(lock) { state }

    fun setRole(role: AudioRole) {
        synchronized(lock) {
            if (state.running || state.role == role) return
            state = state.copy(
                role = role,
                statusText = "",
                statusTone = StatusTone.NEUTRAL,
                frameIndex = 0,
                frameCount = 0,
                retries = 0,
            )
            emit(state)
        }
    }

    fun permissionDenied() {
        synchronized(lock) {
            if (state.running) return
            state = state.copy(
                statusText = "需要麦克风权限才能使用声波传输",
                statusTone = StatusTone.DANGER,
            )
            emit(state)
        }
    }

    fun start() {
        synchronized(lock) {
            if (state.running) return
            stopRequested = false
            val gen = ++generation
            val role = state.role
            state = state.copy(
                running = true,
                statusText = if (role == AudioRole.SEND) "准备发送…" else "打开麦克风…",
                statusTone = StatusTone.ACCENT,
                frameIndex = 0,
                frameCount = 0,
                retries = 0,
            )
            emit(state)
            worker = Thread({ runWorker(gen, role) }, "tietie-audio-${role.key}").also { it.start() }
            Logs.i(TAG, "start role=$role gen=$gen")
        }
    }

    fun stop() {
        synchronized(lock) {
            stopRequested = true
            generation++
            if (state.running) {
                Logs.i(TAG, "stop role=${state.role} frame=${state.frameIndex}/${state.frameCount}")
                state = state.copy(
                    running = false,
                    statusText = "已停止",
                    statusTone = StatusTone.NEUTRAL,
                )
                emit(state)
            }
        }
    }

    private fun cancelled(gen: Int): Boolean = stopRequested || gen != generation

    private fun update(gen: Int, transform: (AudioUiState) -> AudioUiState) {
        synchronized(lock) {
            if (gen != generation) return
            state = transform(state)
            emit(state)
        }
    }

    private fun finish(gen: Int, text: String, tone: StatusTone) {
        synchronized(lock) {
            if (gen != generation) return
            state = state.copy(running = false, statusText = text, statusTone = tone)
            emit(state)
            Logs.i(TAG, "finished role=${state.role} status=$text tone=$tone")
        }
    }

    private fun runWorker(gen: Int, role: AudioRole) {
        try {
            when (role) {
                AudioRole.SEND -> runSend(gen)
                AudioRole.RECEIVE -> runReceive(gen)
            }
        } catch (e: AudioLinkException) {
            Logs.e(TAG, "audio link unavailable: ${e.message}", e)
            finish(gen, e.message ?: "音频不可用", StatusTone.DANGER)
        } catch (e: SecurityException) {
            Logs.e(TAG, "audio permission missing", e)
            finish(gen, "需要麦克风权限才能使用声波传输", StatusTone.DANGER)
        } catch (e: Exception) {
            Logs.e(TAG, "audio worker failed", e)
            finish(gen, "音频出错：${e.javaClass.simpleName}", StatusTone.DANGER)
        }
    }

    private fun sleepCancellable(ms: Long, gen: Int): Boolean {
        val deadline = SystemClock.elapsedRealtime() + ms
        while (!cancelled(gen) && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(10)
        }
        return !cancelled(gen)
    }

    // ------------------------------------------------------------------ sender

    private fun runSend(gen: Int) {
        val sessionId = newNonZeroInt()
        var seq = 0
        when (store.getOutboxMode()) {
            OutboxMode.TEXT -> {
                val text = store.getOutbox()
                val bytes = text.toByteArray(Charsets.UTF_8)
                if (bytes.isEmpty()) {
                    finish(gen, "没有可发送的文字，回主页先输入文字", StatusTone.DANGER)
                    return
                }
                val totalFrames = (bytes.size + AudioProtocol.MAX_TEXT_CHUNK - 1) /
                    AudioProtocol.MAX_TEXT_CHUNK
                val textId = newNonZeroLong()
                update(gen) {
                    it.copy(
                        frameCount = totalFrames,
                        statusText = "共 $totalFrames 帧（${bytes.size} 字节）",
                    )
                }
                for (index in 0 until totalFrames) {
                    if (cancelled(gen)) return
                    val offset = index * AudioProtocol.MAX_TEXT_CHUNK
                    val length = minOf(AudioProtocol.MAX_TEXT_CHUNK, bytes.size - offset)
                    val body = AudioProtocol.encodeTextChunk(
                        id = textId,
                        totalBytes = bytes.size,
                        offset = offset,
                        data = bytes.copyOfRange(offset, offset + length),
                    )
                    val ok = sendFrame(gen, sessionId, seq, body, "文字 ${index + 1}/$totalFrames")
                    if (!ok) return
                    seq++
                    update(gen) { it.copy(frameIndex = index + 1) }
                }
                finish(gen, "文字发送完成", StatusTone.ACCENT)
            }

            OutboxMode.FILE -> {
                val initial = store.getOutgoingFile()
                if (initial == null) {
                    finish(gen, "没有选择文件，回主页先选择文件", StatusTone.DANGER)
                    return
                }
                if (initial.completed) {
                    finish(gen, "文件已全部发送", StatusTone.ACCENT)
                    return
                }
                var frames = 0
                while (!cancelled(gen)) {
                    val file = store.getOutgoingFile()
                    if (file == null) {
                        finish(gen, "发送的文件已被移除", StatusTone.DANGER)
                        return
                    }
                    if (file.completed) break
                    val nameBytes = file.name.toByteArray(Charsets.UTF_8).size
                    val maxData = AudioProtocol.maxFileChunk(nameBytes)
                    if (maxData <= 0) {
                        finish(gen, "文件名过长", StatusTone.DANGER)
                        return
                    }
                    val want = minOf(maxData.toLong(), file.totalSize - file.sentOffset).toInt()
                    val data = store.readOutgoingFileBytes(file.sentOffset, want)
                    if (data == null || data.size != want) {
                        finish(gen, "读取文件失败，请重新选择文件", StatusTone.DANGER)
                        return
                    }
                    val body = AudioProtocol.encodeFileChunk(
                        id = file.transferId,
                        name = file.name,
                        totalSize = file.totalSize,
                        offset = file.sentOffset,
                        data = data,
                    )
                    val ok = sendFrame(
                        gen,
                        sessionId,
                        seq,
                        body,
                        "文件 ${frames + 1}（${file.sentOffset}/${file.totalSize} 字节）",
                    )
                    if (!ok) return
                    if (!store.advanceOutgoingFileOffset(file.transferId, file.sentOffset, want)) {
                        finish(gen, "发送进度保存失败", StatusTone.DANGER)
                        return
                    }
                    seq++
                    frames++
                    update(gen) {
                        it.copy(
                            frameIndex = frames,
                            statusText = "已发送第 $frames 帧（约 ${file.totalSize} 字节的文件）",
                        )
                    }
                }
                if (!cancelled(gen)) finish(gen, "文件发送完成", StatusTone.ACCENT)
            }
        }
    }

    /** Plays one frame and retries the same sequence number until the peer ACKs it. */
    private fun sendFrame(
        gen: Int,
        sessionId: Int,
        seq: Int,
        body: ByteArray,
        label: String,
    ): Boolean {
        val linkPayload = AudioProtocol.encodeLinkFrame(sessionId, seq, body)
        val pcm = AudioModem.encodeFramePcm(linkPayload)
        while (!cancelled(gen)) {
            update(gen) { it.copy(statusText = "正在播放 $label", statusTone = StatusTone.ACCENT) }
            val played = AudioOutput.play(pcm) { cancelled(gen) }
            if (!played || cancelled(gen)) return false

            update(gen) { it.copy(statusText = "等待对方确认…") }
            val startedNs = System.nanoTime()
            val response = waitControlResponse(gen)
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000
            if (cancelled(gen)) return false
            when (response) {
                AudioControl.Tone.ACK -> {
                    Logs.i(
                        TAG,
                        "frame seq=$seq ACK (${elapsedMs}ms) duration=${pcm.size * 1000L / AudioModem.SAMPLE_RATE}ms",
                    )
                    sleepCancellable(ACK_SETTLE_MS, gen)
                    return !cancelled(gen)
                }

                AudioControl.Tone.NAK -> {
                    Logs.w(TAG, "frame seq=$seq NAK, retrying")
                    update(gen) {
                        it.copy(
                            statusText = "对方要求重发，正在重试（第 ${it.retries + 1} 次）",
                            statusTone = StatusTone.ACCENT,
                            retries = it.retries + 1,
                        )
                    }
                    sleepCancellable(RETRY_GAP_MS, gen)
                }

                null -> {
                    Logs.w(TAG, "frame seq=$seq no response after ${elapsedMs}ms, retrying")
                    update(gen) {
                        it.copy(
                            statusText = "没有收到确认，正在重试（第 ${it.retries + 1} 次）",
                            statusTone = StatusTone.ACCENT,
                            retries = it.retries + 1,
                        )
                    }
                    sleepCancellable(RETRY_GAP_MS, gen)
                }
            }
        }
        return false
    }

    /** Listens after a frame for the receiver's short ACK/NAK burst. */
    private fun waitControlResponse(gen: Int): AudioControl.Tone? {
        // Let the speaker's own tail and early reflections die down first.
        if (!sleepCancellable(ECHO_GUARD_MS, gen)) return null
        val record = AudioInput.open() ?: throw AudioLinkException("无法打开麦克风，可能被其他应用占用")
        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw AudioLinkException("麦克风无法开始录音")
            }
            val detector = AudioControlDetector()
            val buffer = ShortArray(480)
            val deadline = SystemClock.elapsedRealtime() + LISTEN_TIMEOUT_MS
            while (!cancelled(gen) && SystemClock.elapsedRealtime() < deadline) {
                val read = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (read < 0) {
                    Logs.e(TAG, "control listener read failed: $read")
                    return null
                }
                if (read > 0) {
                    val tone = detector.feed(buffer, 0, read)
                    if (tone != null) return tone
                }
            }
        } finally {
            runCatching { record.stop() }
            runCatching { record.release() }
        }
        return null
    }

    // ------------------------------------------------------------------ receiver

    private fun runReceive(gen: Int) {
        val controlExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "tietie-audio-reply").apply { isDaemon = true }
        }
        val ackPcm = AudioControl.pcm(AudioControl.Tone.ACK)
        val nakPcm = AudioControl.pcm(AudioControl.Tone.NAK)
        val linkLock = Any()

        var currentSession = 0
        var nextSeq = 0
        var textId = 0L
        var textBuffer: ByteArray? = null
        var textTotal = 0
        var textReceived = 0

        fun resetText() {
            textId = 0L
            textBuffer = null
            textTotal = 0
            textReceived = 0
        }

        fun respond(tone: AudioControl.Tone) {
            val pcm = if (tone == AudioControl.Tone.ACK) ackPcm else nakPcm
            controlExecutor.execute {
                if (!cancelled(gen)) AudioOutput.play(pcm) { cancelled(gen) }
            }
        }

        fun deliver(body: ByteArray): Boolean {
            val chunk = AudioProtocol.decodeBody(body)
            if (chunk == null) {
                Logs.w(TAG, "rx undecodable body (${body.size}B)")
                return false
            }
            return when (chunk) {
                is AudioProtocol.MessageChunk.Text -> {
                    if (textBuffer == null || textId != chunk.id) {
                        if (chunk.offset != 0) {
                            Logs.w(TAG, "rx text without start id=${chunk.id} off=${chunk.offset}")
                            return false
                        }
                        textId = chunk.id
                        textTotal = chunk.totalBytes
                        textBuffer = ByteArray(chunk.totalBytes)
                        textReceived = 0
                        Logs.i(TAG, "rx text started id=${chunk.id} total=${chunk.totalBytes}B")
                    }
                    if (chunk.offset != textReceived || chunk.offset + chunk.data.size > textTotal) {
                        Logs.w(TAG, "rx text gap/overflow off=${chunk.offset} have=$textReceived total=$textTotal")
                        return false
                    }
                    val buffer = textBuffer ?: return false
                    chunk.data.copyInto(buffer, chunk.offset)
                    textReceived += chunk.data.size
                    if (textReceived == textTotal) {
                        val text = String(buffer, Charsets.UTF_8)
                        resetText()
                        store.receiveAudioText(text)
                        update(gen) {
                            it.copy(
                                statusText = "收到文字（${text.toByteArray(Charsets.UTF_8).size} 字节）",
                                statusTone = StatusTone.ACCENT,
                            )
                        }
                        Logs.i(TAG, "rx text complete ${text.toByteArray(Charsets.UTF_8).size}B")
                    } else {
                        update(gen) {
                            it.copy(
                                statusText = "正在接收文字：$textReceived/$textTotal 字节",
                                statusTone = StatusTone.ACCENT,
                            )
                        }
                    }
                    true
                }

                is AudioProtocol.MessageChunk.File -> {
                    val summary = store.receiveAudioFileChunk(AudioProtocol.toFileChunk(chunk))
                    val ok = summary.fileEvent != FileEvent.GAP &&
                        summary.fileEvent != FileEvent.REJECTED
                    Logs.i(
                        TAG,
                        "rx file chunk id=${chunk.id} off=${chunk.offset} len=${chunk.data.size}B " +
                            "event=${summary.fileEvent} stored=${summary.fileReceived}/${summary.fileTotal} " +
                            "ok=$ok",
                    )
                    if (ok) {
                        val complete = summary.fileEvent == FileEvent.COMPLETED
                        update(gen) {
                            it.copy(
                                statusText = if (complete) {
                                    "文件接收完成：${summary.fileName}"
                                } else {
                                    "正在接收文件：${summary.fileName} " +
                                        "${summary.fileReceived}/${summary.fileTotal} 字节"
                                },
                                statusTone = StatusTone.ACCENT,
                            )
                        }
                    }
                    ok
                }
            }
        }

        val demodulator = AudioDemodulator { payload ->
            if (cancelled(gen)) return@AudioDemodulator
            val frame = AudioProtocol.decodeLinkFrame(payload)
            if (frame == null) {
                Logs.w(TAG, "rx invalid link frame (${payload.size}B)")
                return@AudioDemodulator
            }
            synchronized(linkLock) {
                if (cancelled(gen)) return@synchronized
                if (frame.sessionId != currentSession) {
                    if (frame.seq == 0) {
                        currentSession = frame.sessionId
                        nextSeq = 0
                        resetText()
                        Logs.i(TAG, "rx new session=${frame.sessionId}")
                    } else {
                        Logs.w(
                            TAG,
                            "rx ignoring session=${frame.sessionId} seq=${frame.seq} (waiting for seq=0)",
                        )
                        return@synchronized
                    }
                }
                when {
                    frame.seq < nextSeq -> {
                        Logs.d(TAG, "rx duplicate seq=${frame.seq} (next=$nextSeq), re-ACK")
                        respond(AudioControl.Tone.ACK)
                    }

                    frame.seq > nextSeq -> {
                        Logs.w(TAG, "rx out-of-order seq=${frame.seq} (next=$nextSeq), NAK")
                        respond(AudioControl.Tone.NAK)
                    }

                    else -> {
                        val ok = try {
                            deliver(frame.body)
                        } catch (e: Exception) {
                            Logs.e(TAG, "rx deliver failed", e)
                            false
                        }
                        if (ok) {
                            nextSeq = frame.seq + 1
                            respond(AudioControl.Tone.ACK)
                        } else {
                            respond(AudioControl.Tone.NAK)
                        }
                    }
                }
            }
        }

        val record = AudioInput.open()
        if (record == null) {
            controlExecutor.shutdownNow()
            throw AudioLinkException("无法打开麦克风，可能被其他应用占用")
        }
        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw AudioLinkException("麦克风无法开始录音")
            }
            update(gen) {
                it.copy(statusText = "正在聆听… 请让发送端开始播放", statusTone = StatusTone.ACCENT)
            }
            Logs.i(TAG, "receiver listening")
            val buffer = ShortArray(960)
            while (!cancelled(gen)) {
                val read = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (read < 0) {
                    Logs.e(TAG, "receiver read failed: $read")
                    break
                }
                if (read > 0) demodulator.feed(buffer, 0, read)
            }
        } finally {
            runCatching { record.stop() }
            runCatching { record.release() }
            controlExecutor.shutdownNow()
            Logs.i(TAG, "receiver stopped")
        }
    }

    private fun newNonZeroInt(): Int {
        var value = Random.nextInt()
        while (value == 0) value = Random.nextInt()
        return value
    }

    private fun newNonZeroLong(): Long {
        var value = Random.nextLong()
        while (value == 0L) value = Random.nextLong()
        return value
    }
}
