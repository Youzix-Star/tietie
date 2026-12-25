package io.github.youzixstar.tietie.light

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import io.github.youzixstar.tietie.LightRole
import io.github.youzixstar.tietie.LightUiState
import io.github.youzixstar.tietie.Logs
import io.github.youzixstar.tietie.StatusTone
import io.github.youzixstar.tietie.Store
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

private class LightLinkException(message: String) : Exception(message)

/**
 * Runs one flashlight / light-sensor transfer side on a worker thread and
 * publishes progress through [emit].
 *
 * Sender: turns the rear torch on/off according to Manchester half-bits and
 * cycles every frame of the short text until stopped (one-way link, no ACK).
 * Receiver: samples TYPE_LIGHT at the fastest rate, demodulates frames and
 * stores complete text messages through [Store].
 */
class LightTransferManager(
    private val context: Context,
    private val store: Store,
    private val emit: (LightUiState) -> Unit,
) {
    private companion object {
        const val TAG = "LIGHT"
    }

    private val lock = Any()
    private var state = LightUiState()
    private var worker: Thread? = null

    @Volatile
    private var stopRequested = false

    @Volatile
    private var generation = 0

    fun currentState(): LightUiState = synchronized(lock) { state }

    fun setRole(role: LightRole) {
        synchronized(lock) {
            if (state.running || state.role == role) return
            state = state.copy(
                role = role,
                statusText = "",
                statusTone = StatusTone.NEUTRAL,
                frameIndex = 0,
                frameCount = 0,
                lux = 0f,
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
                statusText = if (role == LightRole.SEND) "准备点亮闪光灯…" else "打开光敏传感器…",
                statusTone = StatusTone.ACCENT,
                frameIndex = 0,
                frameCount = 0,
            )
            emit(state)
            worker = Thread({ runWorker(gen, role) }, "tietie-light-${role.key}").also { it.start() }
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


    private fun update(gen: Int, transform: (LightUiState) -> LightUiState) {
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
            Logs.i(TAG, "finished role=" + state.role + " status=" + text + " tone=" + tone)
        }
    }

    private fun runWorker(gen: Int, role: LightRole) {
        try {
            when (role) {
                LightRole.SEND -> runSend(gen)
                LightRole.RECEIVE -> runReceive(gen)
            }
        } catch (e: LightLinkException) {
            Logs.e(TAG, "light link unavailable: " + e.message, e)
            finish(gen, e.message ?: "光通信不可用", StatusTone.DANGER)
        } catch (e: SecurityException) {
            Logs.e(TAG, "light worker permission missing", e)
            finish(gen, "需要相机权限", StatusTone.DANGER)
        } catch (e: Exception) {
            Logs.e(TAG, "light worker failed", e)
            finish(gen, "光通信出错：" + e.javaClass.simpleName, StatusTone.DANGER)
        }
    }

    private fun sleepCancellable(ms: Long, gen: Int): Boolean {
        val deadline = SystemClock.elapsedRealtime() + ms
        while (!cancelled(gen) && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(4)
        }
        return !cancelled(gen)
    }

    private fun findTorchCamera(manager: CameraManager): String? {
        var fallback: String? = null
        for (id in manager.cameraIdList) {
            val chars = manager.getCameraCharacteristics(id)
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            if (!hasFlash) continue
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK) return id
            if (fallback == null) fallback = id
        }
        return fallback
    }

    private fun setTorchSafe(manager: CameraManager, cameraId: String, on: Boolean) {
        try {
            manager.setTorchMode(cameraId, on)
        } catch (e: Exception) {
            Logs.w(TAG, "setTorchMode(" + on + ") failed", e)
        }
    }

    private fun runSend(gen: Int) {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: throw LightLinkException("无法访问相机服务")
        val cameraId = findTorchCamera(manager) ?: throw LightLinkException("这台手机没有闪光灯")
        val bytes = store.getOutbox().toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty()) {
            finish(gen, "没有可发送的文字", StatusTone.DANGER)
            return
        }
        if (bytes.size > LightProtocol.MAX_TEXT_BYTES) {
            finish(gen, "光通信仅支持 " + LightProtocol.MAX_TEXT_BYTES + " 字节以内的文字", StatusTone.DANGER)
            return
        }
        val chunk = LightProtocol.MAX_TEXT_CHUNK
        val totalFrames = (bytes.size + chunk - 1) / chunk
        val sessionId = Random.nextInt(1, 0x10000)
        val textId = Random.nextInt().let { if (it == 0) 1 else it }
        val frames = ArrayList<BooleanArray>(totalFrames)
        for (index in 0 until totalFrames) {
            val offset = index * chunk
            val length = minOf(chunk, bytes.size - offset)
            val body = LightProtocol.encodeTextChunk(
                id = textId,
                totalBytes = bytes.size,
                offset = offset,
                data = bytes.copyOfRange(offset, offset + length),
            )
            val link = LightProtocol.encodeLinkFrame(sessionId, index, body)
            frames += LightModem.encodeLevels(LightModem.encodeAirFrame(link))
        }
        update(gen) {
            it.copy(frameCount = totalFrames, statusText = "共 $totalFrames 帧（${bytes.size} 字节）")
        }
        try {
            while (!cancelled(gen)) {
                for (index in frames.indices) {
                    if (cancelled(gen)) return
                    update(gen) {
                        it.copy(
                            frameIndex = index,
                            statusText = "循环发送 第 ${index + 1}/$totalFrames 帧",
                            statusTone = StatusTone.ACCENT,
                        )
                    }
                    playLevels(gen, manager, cameraId, frames[index])
                    if (cancelled(gen)) return
                    setTorchSafe(manager, cameraId, false)
                    if (!sleepCancellable(LightModem.FRAME_GAP_MS, gen)) return
                }
            }
        } finally {
            setTorchSafe(manager, cameraId, false)
        }
    }

    private fun playLevels(gen: Int, manager: CameraManager, cameraId: String, levels: BooleanArray) {
        val half = LightModem.HALF_BIT_MS
        val start = SystemClock.elapsedRealtime()
        var current = false
        for (index in levels.indices) {
            if (cancelled(gen)) return
            val target = start + index * half
            while (true) {
                val now = SystemClock.elapsedRealtime()
                if (now >= target) break
                Thread.sleep(minOf(target - now, 2L))
            }
            val level = levels[index]
            if (level != current) {
                setTorchSafe(manager, cameraId, level)
                current = level
            }
        }
    }

    private fun runReceive(gen: Int) {
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            ?: throw LightLinkException("无法访问传感器服务")
        val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT)
            ?: throw LightLinkException("这台手机没有光敏传感器")
        val latest = AtomicReference(Float.NaN)
        val sensorThread = HandlerThread("tietie-light-sensor").apply { start() }
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.values.isNotEmpty()) latest.set(event.values[0])
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        sensorManager.registerListener(
            listener,
            sensor,
            SensorManager.SENSOR_DELAY_FASTEST,
            Handler(sensorThread.looper),
        )
        val demod = LightDemodulator()
        var currentSession = 0
        var nextSeq = 0
        var textId = 0
        var textBuffer: ByteArray? = null
        var textTotal = 0
        var textReceived = 0
        var lastLuxEmit = 0L
        var lastLuxShown = -1

        fun resetText() {
            textId = 0
            textBuffer = null
            textTotal = 0
            textReceived = 0
        }

        update(gen) { it.copy(statusText = "正在监听光线…", statusTone = StatusTone.ACCENT) }
        Logs.i(TAG, "receiver listening")
        try {
            while (!cancelled(gen)) {
                Thread.sleep(12)
                val lux = latest.get()
                if (lux.isNaN()) continue
                val now = SystemClock.elapsedRealtime()
                val shown = lux.toInt()
                if (now - lastLuxEmit >= 250L && shown != lastLuxShown) {
                    lastLuxEmit = now
                    lastLuxShown = shown
                    update(gen) { it.copy(lux = lux) }
                }
                val payload = demod.feed(now, lux) ?: continue
                val frame = LightProtocol.decodeLinkFrame(payload)
                if (frame == null) {
                    Logs.w(TAG, "rx invalid link frame (" + payload.size + "B)")
                    continue
                }
                if (frame.sessionId != currentSession) {
                    if (frame.seq != 0) continue
                    currentSession = frame.sessionId
                    nextSeq = 0
                    resetText()
                    Logs.i(TAG, "rx new session=" + frame.sessionId)
                }
                if (frame.seq < nextSeq) continue
                if (frame.seq > nextSeq) {
                    Logs.w(TAG, "rx gap seq=" + frame.seq + " next=" + nextSeq)
                    continue
                }
                val chunk = LightProtocol.decodeBody(frame.body) ?: continue
                var ok = false
                val buffer = textBuffer
                if (buffer == null || textId != chunk.id) {
                    if (chunk.offset == 0) {
                        textId = chunk.id
                        textTotal = chunk.totalBytes
                        val created = ByteArray(chunk.totalBytes)
                        chunk.data.copyInto(created, 0)
                        textBuffer = created
                        textReceived = chunk.data.size
                        ok = true
                    }
                } else if (chunk.offset == textReceived && chunk.offset + chunk.data.size <= textTotal) {
                    chunk.data.copyInto(buffer, chunk.offset)
                    textReceived += chunk.data.size
                    ok = true
                }
                if (!ok) continue
                nextSeq = frame.seq + 1
                val done = textReceived >= textTotal
                if (done) {
                    val text = String(textBuffer ?: ByteArray(0), Charsets.UTF_8)
                    resetText()
                    store.receiveLightText(text)
                    update(gen) {
                        it.copy(
                            statusText = "收到文字（" + text.toByteArray(Charsets.UTF_8).size + " 字节）",
                            statusTone = StatusTone.ACCENT,
                        )
                    }
                    Logs.i(TAG, "rx text complete " + text.toByteArray(Charsets.UTF_8).size + "B")
                } else {
                    update(gen) {
                        it.copy(
                            statusText = "正在接收文字 $textReceived/$textTotal 字节",
                            statusTone = StatusTone.ACCENT,
                        )
                    }
                }
            }
        } finally {
            sensorManager.unregisterListener(listener)
            sensorThread.quitSafely()
            Logs.i(TAG, "receiver stopped")
        }
    }
}
