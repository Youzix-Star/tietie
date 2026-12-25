package io.github.youzixstar.tietie.imagefax

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.media.AudioRecord
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import io.github.youzixstar.tietie.ImageFaxRole
import io.github.youzixstar.tietie.ImageFaxUiState
import io.github.youzixstar.tietie.Logs
import io.github.youzixstar.tietie.StatusTone
import io.github.youzixstar.tietie.audio.AudioInput
import io.github.youzixstar.tietie.audio.AudioOutput
import org.audiofax.core.FaxEncoder
import org.audiofax.core.FrameHeader
import org.audiofax.core.LiveDecoder
import org.audiofax.core.Profiles
import org.audiofax.core.RxDemod
import java.io.File
import java.util.Locale

/**
 * OFDM acoustic image fax (AudioFax core): encodes the picked image into JPEG,
 * sends it as PCM through the speaker, or listens with the microphone and
 * paints received JPEG prefixes progressively.
 */
class ImageFaxManager(
    private val context: Context,
    private val emit: (ImageFaxUiState) -> Unit,
) {
    private companion object {
        const val TAG = "IMAGEFAX"
        const val JPEG_QUALITY = 70
        const val MAX_SOURCE_SIDE = 2400
    }

    private data class Prepared(val jpeg: ByteArray, val width: Int, val height: Int)

    private val lock = Any()
    private var state = ImageFaxUiState()
    private var worker: Thread? = null
    private var msgId = 0
    private var previewRev = 0

    @Volatile
    private var stopRequested = false

    @Volatile
    private var generation = 0

    @Volatile
    private var prepareGeneration = 0

    private var sourceBitmap: Bitmap? = null
    private var preparedJpeg: ByteArray? = null
    private var preparedWidth = 0
    private var preparedHeight = 0
    private var lastReceivedJpeg: ByteArray? = null

    private val workDir: File
        get() = File(context.cacheDir, "imagefax").apply { mkdirs() }

    fun currentState(): ImageFaxUiState = synchronized(lock) { state }

    fun setRole(role: ImageFaxRole) {
        synchronized(lock) {
            if (state.running || state.role == role) return
            state = state.copy(
                role = role,
                statusText = "",
                statusTone = StatusTone.NEUTRAL,
                progress = 0f,
                progressText = "",
            )
            emit(state)
        }
    }

    fun permissionDenied() {
        synchronized(lock) {
            if (state.running) return
            state = state.copy(statusText = "需要麦克风权限", statusTone = StatusTone.DANGER)
            emit(state)
        }
    }

    // ------------------------------------------------------------------ image preparation

    fun loadImage(uri: Uri) {
        val prepGen = synchronized(lock) {
            prepareGeneration++
            state = state.copy(preparing = true, statusText = "正在读取图片…", statusTone = StatusTone.NEUTRAL)
            emit(state)
            prepareGeneration
        }
        Thread {
            try {
                val bitmap = decodeSource(uri)
                if (bitmap == null) {
                    failPrepare(prepGen, "无法读取图片")
                    return@Thread
                }
                val name = displayName(uri)
                val gray: Boolean
                val maxDim: Int
                synchronized(lock) {
                    if (prepGen != prepareGeneration) return@Thread
                    sourceBitmap = bitmap
                    gray = state.gray
                    maxDim = state.maxDim
                }
                val prepared = prepareBytes(bitmap, gray, maxDim)
                if (prepared == null) {
                    failPrepare(prepGen, "图片编码失败")
                    return@Thread
                }
                applyPrepared(prepGen, name, prepared)
            } catch (e: Exception) {
                Logs.e(TAG, "loadImage failed", e)
                failPrepare(prepGen, "无法读取图片")
            }
        }.apply { isDaemon = true }.start()
    }

    fun setProfile(profileId: Int) {
        if (profileId !in Profiles.ALL.indices) return
        synchronized(lock) {
            if (state.running || state.profileId == profileId) return
            val bytes = preparedJpeg?.size ?: state.jpegBytes
            val duration = if (bytes > 0) {
                FaxEncoder.estimateMillis(bytes, Profiles.byId(profileId)).toInt()
            } else {
                state.durationMs
            }
            state = state.copy(profileId = profileId, durationMs = duration)
            emit(state)
        }
    }

    fun setGray(gray: Boolean) {
        val prepGen: Int
        synchronized(lock) {
            if (state.running || state.gray == gray) return
            state = state.copy(gray = gray)
            preparedJpeg = null
            if (sourceBitmap == null) {
                emit(state)
                return
            }
            state = state.copy(preparing = true)
            emit(state)
            prepGen = ++prepareGeneration
        }
        reencode(prepGen, gray, null)
    }

    fun setMaxDim(maxDim: Int) {
        val prepGen: Int
        synchronized(lock) {
            if (state.running || state.maxDim == maxDim) return
            state = state.copy(maxDim = maxDim)
            preparedJpeg = null
            if (sourceBitmap == null) {
                emit(state)
                return
            }
            state = state.copy(preparing = true)
            emit(state)
            prepGen = ++prepareGeneration
        }
        reencode(prepGen, null, maxDim)
    }

    private fun reencode(prepGen: Int, gray: Boolean?, maxDim: Int?) {
        Thread {
            try {
                val src: Bitmap
                val useGray: Boolean
                val useDim: Int
                synchronized(lock) {
                    if (prepGen != prepareGeneration) return@Thread
                    src = sourceBitmap ?: run {
                        state = state.copy(preparing = false)
                        emit(state)
                        return@Thread
                    }
                    useGray = gray ?: state.gray
                    useDim = maxDim ?: state.maxDim
                }
                val prepared = prepareBytes(src, useGray, useDim)
                if (prepared == null) {
                    failPrepare(prepGen, "图片编码失败")
                    return@Thread
                }
                applyPrepared(prepGen, null, prepared)
            } catch (e: Exception) {
                Logs.e(TAG, "reencode failed", e)
                failPrepare(prepGen, "图片编码失败")
            }
        }.apply { isDaemon = true }.start()
    }

    private fun prepareBytes(src: Bitmap, gray: Boolean, maxDim: Int): Prepared? {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return null
        val scale = minOf(1.0, maxDim.toDouble() / maxOf(w, h))
        val tw = maxOf(1, Math.round(w * scale).toInt())
        val th = maxOf(1, Math.round(h * scale).toInt())
        val scaled = if (tw == w && th == h) src else Bitmap.createScaledBitmap(src, tw, th, true)
        val out = if (gray) {
            val b = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(b)
            val paint = Paint()
            val cm = ColorMatrix().apply { setSaturation(0f) }
            paint.colorFilter = ColorMatrixColorFilter(cm)
            canvas.drawBitmap(scaled, 0f, 0f, paint)
            b
        } else {
            scaled
        }
        val bos = java.io.ByteArrayOutputStream()
        val ok = out.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, bos)
        if (!ok) return null
        return Prepared(bos.toByteArray(), tw, th)
    }

    private fun applyPrepared(prepGen: Int, name: String?, prepared: Prepared) {
        val dir = workDir
        val preview = File(dir, "send_preview.jpg")
        val rev: Int
        synchronized(lock) {
            if (prepGen != prepareGeneration) return
            try {
                preview.writeBytes(prepared.jpeg)
            } catch (e: Exception) {
                Logs.w(TAG, "write send preview failed", e)
            }
            preparedJpeg = prepared.jpeg
            preparedWidth = prepared.width
            preparedHeight = prepared.height
            previewRev++
            rev = previewRev
            val duration = FaxEncoder.estimateMillis(prepared.jpeg.size, Profiles.byId(state.profileId)).toInt()
            state = state.copy(
                preparing = false,
                statusText = "",
                statusTone = StatusTone.NEUTRAL,
                imageName = name ?: state.imageName,
                imagePreviewPath = preview.absolutePath,
                imagePreviewRev = rev,
                imageWidth = prepared.width,
                imageHeight = prepared.height,
                jpegBytes = prepared.jpeg.size,
                durationMs = duration,
            )
            emit(state)
        }
    }

    private fun failPrepare(prepGen: Int, message: String) {
        synchronized(lock) {
            if (prepGen != prepareGeneration) return
            state = state.copy(preparing = false, statusText = message, statusTone = StatusTone.DANGER)
            emit(state)
        }
    }

    private fun decodeSource(uri: Uri): Bitmap? {
        val cr = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val longSide = maxOf(bounds.outWidth, bounds.outHeight)
        while (longSide / sample > MAX_SOURCE_SIDE) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private fun displayName(uri: Uri): String {
        val queried = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        return queried ?: uri.lastPathSegment ?: "image"
    }

    // ------------------------------------------------------------------ transfer

    fun start() {
        val gen: Int
        val role: ImageFaxRole
        synchronized(lock) {
            if (state.running) return
            role = state.role
            if (role == ImageFaxRole.SEND) {
                if (state.preparing) {
                    state = state.copy(statusText = "图片处理中", statusTone = StatusTone.ACCENT)
                    emit(state)
                    return
                }
                val jpeg = preparedJpeg
                if (jpeg == null) {
                    state = state.copy(statusText = "先选择图片", statusTone = StatusTone.DANGER)
                    emit(state)
                    return
                }
                stopRequested = false
                gen = ++generation
                val profileId = state.profileId
                val gray = state.gray
                val w = preparedWidth
                val h = preparedHeight
                state = state.copy(
                    running = true,
                    statusText = "正在编码…",
                    statusTone = StatusTone.ACCENT,
                    progress = 0f,
                    progressText = "",
                )
                emit(state)
                worker = Thread(
                    { runSend(gen, jpeg, w, h, profileId, gray) },
                    "tietie-imagefax-send",
                ).also { it.start() }
            } else {
                stopRequested = false
                gen = ++generation
                state = state.copy(
                    running = true,
                    statusText = "打开麦克风…",
                    statusTone = StatusTone.ACCENT,
                    progress = 0f,
                    progressText = "",
                )
                emit(state)
                worker = Thread({ runReceive(gen) }, "tietie-imagefax-recv").also { it.start() }
            }
            Logs.i(TAG, "start role=$role gen=$gen")
        }
    }

    fun stop() {
        synchronized(lock) {
            stopRequested = true
            generation++
            if (!state.running) return
            Logs.i(TAG, "stop role=${state.role}")
            state = state.copy(
                running = false,
                statusText = "已停止",
                statusTone = StatusTone.NEUTRAL,
                progress = 0f,
                progressText = "",
            )
            emit(state)
        }
    }

    private fun cancelled(gen: Int): Boolean = stopRequested || gen != generation

    private fun update(gen: Int, transform: (ImageFaxUiState) -> ImageFaxUiState) {
        synchronized(lock) {
            if (gen != generation) return
            state = transform(state)
            emit(state)
        }
    }

    private fun finish(gen: Int, text: String, tone: StatusTone) {
        synchronized(lock) {
            if (gen != generation) return
            state = state.copy(
                running = false,
                statusText = text,
                statusTone = tone,
                progress = if (tone == StatusTone.ACCENT) 1f else 0f,
                progressText = if (tone == StatusTone.ACCENT) "100%" else "",
            )
            emit(state)
            Logs.i(TAG, "finished role=${state.role} status=$text")
        }
    }

    private fun nextMsgId(): Int = synchronized(lock) {
        msgId = (msgId % 32767) + 1
        msgId
    }

    private fun runSend(
        gen: Int,
        jpeg: ByteArray,
        width: Int,
        height: Int,
        profileId: Int,
        gray: Boolean,
    ) {
        try {
            val profile = Profiles.byId(profileId)
            val frame = FaxEncoder.encode(
                jpeg,
                width,
                height,
                !gray,
                gray,
                profile,
                nextMsgId(),
                0,
                1,
            )
            if (cancelled(gen)) return
            val seconds = String.format(Locale.US, "%.1f", frame.durationMs() / 1000.0)
            update(gen) {
                it.copy(
                    statusText = "正在发送…",
                    statusTone = StatusTone.ACCENT,
                    progressText = "$seconds 秒",
                    durationMs = frame.durationMs(),
                )
            }
            val ok = AudioOutput.playNormalized(frame.samples, { cancelled(gen) }) { p ->
                update(gen) {
                    it.copy(
                        progress = p,
                        progressText = "${(p * 100).toInt()}%",
                    )
                }
            }
            if (cancelled(gen)) return
            if (ok) {
                finish(gen, "发送完成", StatusTone.ACCENT)
            } else {
                finish(gen, "播放失败", StatusTone.DANGER)
            }
        } catch (e: Exception) {
            Logs.e(TAG, "send failed", e)
            finish(gen, "发送出错：${e.javaClass.simpleName}", StatusTone.DANGER)
        }
    }

    private fun runReceive(gen: Int) {
        val record: AudioRecord = AudioInput.open() ?: run {
            finish(gen, "无法打开麦克风，可能被占用", StatusTone.DANGER)
            return
        }
        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                finish(gen, "无法开始录音", StatusTone.DANGER)
                return
            }
            update(gen) { it.copy(statusText = "正在聆听…", statusTone = StatusTone.ACCENT) }
            val live = LiveDecoder()
            live.setForcedProfile(null)
            live.setPartialListener { header, prefix, total, progress ->
                if (!cancelled(gen)) onPartial(gen, header, prefix, total, progress)
            }
            val buffer = ShortArray(960)
            var lastProgressAt = 0L
            while (!cancelled(gen)) {
                val read = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (read < 0) {
                    Logs.e(TAG, "receiver read failed: $read")
                    break
                }
                if (read > 0) {
                    val pcm = DoubleArray(read) { buffer[it] / 32768.0 }
                    val results = live.feed(pcm, 0, read)
                    for (r in results) {
                        if (!cancelled(gen)) onResult(gen, r)
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastProgressAt > 400 && live.isReceiving()) {
                        lastProgressAt = now
                        val p = live.pendingProgress().toFloat().coerceIn(0f, 1f)
                        update(gen) {
                            it.copy(
                                progress = p,
                                progressText = "${(p * 100).toInt()}%",
                            )
                        }
                    }
                }
            }
        } catch (e: SecurityException) {
            Logs.e(TAG, "receive permission missing", e)
            finish(gen, "需要麦克风权限", StatusTone.DANGER)
        } catch (e: Exception) {
            Logs.e(TAG, "receive failed", e)
            finish(gen, "接收出错：${e.javaClass.simpleName}", StatusTone.DANGER)
        } finally {
            runCatching { record.stop() }
            runCatching { record.release() }
            Logs.i(TAG, "receiver stopped")
        }
    }

    private fun onPartial(
        gen: Int,
        header: FrameHeader,
        prefix: ByteArray,
        total: Int,
        progress: Double,
    ) {
        if (cancelled(gen)) return
        val bmp = runCatching { BitmapFactory.decodeByteArray(prefix, 0, prefix.size) }.getOrNull()
        var path: String? = null
        var rev = 0
        if (bmp != null) {
            val file = File(workDir, "recv_preview.jpg")
            if (runCatching { file.writeBytes(prefix) }.isSuccess) {
                path = file.absolutePath
                rev = synchronized(lock) { ++previewRev }
            }
        }
        val profileName = Profiles.byId(header.profileId).name
        val shortName = profileName.substringBefore(" ·").trim()
        update(gen) {
            it.copy(
                progress = progress.toFloat().coerceIn(0f, 1f),
                progressText = "${(progress * 100).toInt()}% · ${prefix.size}/$total B",
                statusText = "正在接收 $shortName",
                statusTone = StatusTone.ACCENT,
                receivedPreviewPath = path ?: it.receivedPreviewPath,
                receivedPreviewRev = if (path != null) rev else it.receivedPreviewRev,
                receivedWidth = header.width,
                receivedHeight = header.height,
                receivedProfile = profileName,
                receivedInfo = "${header.width}×${header.height}",
                receivedCanSave = false,
                receivedCrcOk = false,
            )
        }
    }

    private fun onResult(gen: Int, r: RxDemod.Result) {
        val payload = r.payload
        if (payload == null || payload.isEmpty()) {
            update(gen) {
                it.copy(statusText = "收到信号但图片数据为空", statusTone = StatusTone.DANGER)
            }
            return
        }
        val file = File(workDir, "received.jpg")
        val written = runCatching { file.writeBytes(payload) }.isSuccess
        synchronized(lock) { lastReceivedJpeg = payload }
        val bmp = runCatching { BitmapFactory.decodeByteArray(payload, 0, payload.size) }.getOrNull()
        val rev = synchronized(lock) { ++previewRev }
        val profileName = r.profile?.name ?: ""
        val info = buildString {
            append("${r.snrDb.toInt()} dB")
            append(" · 纠错 ${r.corrected} 字节")
            if (!r.crcOk) append(" · CRC 失败")
        }
        update(gen) { s ->
            s.copy(
                progress = 1f,
                progressText = "100%",
                statusText = if (r.crcOk) "收到图片" else "收到图片（CRC 失败）",
                statusTone = if (r.crcOk) StatusTone.ACCENT else StatusTone.DANGER,
                receivedPreviewPath = if (written) file.absolutePath else s.receivedPreviewPath,
                receivedPreviewRev = if (written) rev else s.receivedPreviewRev,
                receivedWidth = bmp?.width ?: r.header?.width ?: s.receivedWidth,
                receivedHeight = bmp?.height ?: r.header?.height ?: s.receivedHeight,
                receivedProfile = profileName.ifEmpty { s.receivedProfile },
                receivedInfo = info,
                receivedCrcOk = r.crcOk,
                receivedCanSave = bmp != null || s.receivedCanSave,
            )
        }
        Logs.i(
            TAG,
            "rx image bytes=${payload.size} crc=${r.crcOk} profile=${r.profile?.id} " +
                "snr=${String.format(Locale.US, "%.1f", r.snrDb)} corrected=${r.corrected}",
        )
    }

    // ------------------------------------------------------------------ save

    fun saveReceivedToGallery(): String? {
        val bytes = synchronized(lock) { lastReceivedJpeg } ?: return null
        val name = "neko-" + System.currentTimeMillis() + ".jpg"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/NekoShare",
                    )
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    values,
                ) ?: return null
                val written = context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                    true
                } ?: false
                if (!written) return null
                "相册/Pictures/NekoShare/$name"
            } else {
                @Suppress("DEPRECATION")
                val base = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)
                val dir = File(base, "NekoShare").apply { mkdirs() }
                val file = File(dir, name)
                file.writeBytes(bytes)
                file.absolutePath
            }
        } catch (e: Exception) {
            Logs.e(TAG, "save received image failed", e)
            null
        }
    }
}
