package io.github.youzixstar.tietie.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Short out-of-band control tones that acknowledge modem frames.
 *
 * - ACK: pure 3600 Hz tone (bin 12 of a 160-sample window)
 * - NAK: pure 2700 Hz tone (bin 9)
 *
 * Data occupies bins 4..7 (1200..2100 Hz), so the control tones never collide
 * with payload symbols while still sitting comfortably inside phone
 * speaker/microphone passbands. A receiver plays ACK only after the frame has
 * been stored; a NAK asks the sender to retransmit the same frame.
 */
object AudioControl {
    const val SAMPLE_RATE = AudioModem.SAMPLE_RATE
    const val WINDOW_SAMPLES = AudioModem.WINDOW_SAMPLES
    const val HOP_SAMPLES = AudioModem.HOP_SAMPLES
    const val DURATION_MS = 300
    const val AMPLITUDE = 0.62

    const val ACK_HZ = 3600
    const val NAK_HZ = 2700
    const val ACK_BIN = 12
    const val NAK_BIN = 9

    enum class Tone { ACK, NAK }

    /** PCM for one control tone burst. */
    fun pcm(tone: Tone): ShortArray {
        val hz = if (tone == Tone.ACK) ACK_HZ else NAK_HZ
        val samples = SAMPLE_RATE * DURATION_MS / 1000
        val out = ShortArray(samples)
        val increment = 2.0 * PI * hz / SAMPLE_RATE
        var phase = 0.0
        for (i in 0 until samples) {
            out[i] = (sin(phase) * AMPLITUDE * 32767.0).toInt().toShort()
            phase += increment
            if (phase >= 2.0 * PI) phase -= 2.0 * PI
        }
        return out
    }
}

/** Streaming detector for [AudioControl] tones. Feed PCM; returns a tone once seen. */
class AudioControlDetector {

    private val cosTable: Array<DoubleArray>
    private val sinTable: Array<DoubleArray>

    private val window = ShortArray(AudioControl.WINDOW_SAMPLES)
    private val pending = ShortArray(AudioControl.HOP_SAMPLES)
    private var pendingCount = 0
    private var samplesSeen = 0

    private var hitTone: AudioControl.Tone? = null
    private var hitCount = 0
    private var detected: AudioControl.Tone? = null

    init {
        val size = MAX_BIN - MIN_BIN + 1
        cosTable = Array(size) { index ->
            val bin = MIN_BIN + index
            DoubleArray(AudioControl.WINDOW_SAMPLES) { n ->
                cos(2.0 * PI * bin * n / AudioControl.WINDOW_SAMPLES)
            }
        }
        sinTable = Array(size) { index ->
            val bin = MIN_BIN + index
            DoubleArray(AudioControl.WINDOW_SAMPLES) { n ->
                sin(2.0 * PI * bin * n / AudioControl.WINDOW_SAMPLES)
            }
        }
    }

    fun feed(samples: ShortArray, offset: Int = 0, length: Int = samples.size): AudioControl.Tone? {
        detected?.let { return it }
        var i = offset
        val end = offset + length
        while (i < end) {
            val take = minOf(AudioControl.HOP_SAMPLES - pendingCount, end - i)
            System.arraycopy(samples, i, pending, pendingCount, take)
            pendingCount += take
            i += take
            if (pendingCount == AudioControl.HOP_SAMPLES) {
                pendingCount = 0
                val keep = AudioControl.WINDOW_SAMPLES - AudioControl.HOP_SAMPLES
                System.arraycopy(window, AudioControl.HOP_SAMPLES, window, 0, keep)
                System.arraycopy(pending, 0, window, keep, AudioControl.HOP_SAMPLES)
                samplesSeen += AudioControl.HOP_SAMPLES
                if (samplesSeen >= AudioControl.WINDOW_SAMPLES) {
                    evaluate()
                    detected?.let { return it }
                }
            }
        }
        return detected
    }

    private fun evaluate() {
        var total = 0.0
        val energies = DoubleArray(MAX_BIN - MIN_BIN + 1)
        for (index in energies.indices) {
            val cos = cosTable[index]
            val sin = sinTable[index]
            var re = 0.0
            var im = 0.0
            for (n in 0 until AudioControl.WINDOW_SAMPLES) {
                val x = window[n].toDouble()
                re += x * cos[n]
                im += x * sin[n]
            }
            val energy = re * re + im * im
            energies[index] = energy
            total += energy
        }
        val ackEnergy = energies[AudioControl.ACK_BIN - MIN_BIN]
        val nakEnergy = energies[AudioControl.NAK_BIN - MIN_BIN]
        val ackQuality = if (total > 0.0) ackEnergy / total else 0.0
        val nakQuality = if (total > 0.0) nakEnergy / total else 0.0

        val tone: AudioControl.Tone?
        val quality: Double
        val energy: Double
        when {
            ackQuality >= CONTROL_MIN_QUALITY && ackEnergy >= CONTROL_MIN_ENERGY -> {
                tone = AudioControl.Tone.ACK
                quality = ackQuality
                energy = ackEnergy
            }

            nakQuality >= CONTROL_MIN_QUALITY && nakEnergy >= CONTROL_MIN_ENERGY -> {
                tone = AudioControl.Tone.NAK
                quality = nakQuality
                energy = nakEnergy
            }

            else -> {
                tone = null
                quality = 0.0
                energy = 0.0
            }
        }
        if (tone == null || quality < CONTROL_MIN_QUALITY || energy < CONTROL_MIN_ENERGY) {
            hitTone = null
            hitCount = 0
            return
        }
        if (hitTone == tone) {
            hitCount++
        } else {
            hitTone = tone
            hitCount = 1
        }
        if (hitCount >= MIN_HITS) {
            detected = tone
        }
    }

    private companion object {
        const val MIN_BIN = 1
        const val MAX_BIN = 15 // up to 4500 Hz at 300 Hz/bin
        const val CONTROL_MIN_QUALITY = 0.55
        const val CONTROL_MIN_ENERGY = 100_000.0

        /** 12 consecutive 20-sample hops cover ~7 ms of pure tone. */
        const val MIN_HITS = 12
    }
}
