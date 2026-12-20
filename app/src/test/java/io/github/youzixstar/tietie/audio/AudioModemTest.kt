package io.github.youzixstar.tietie.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.pow
import kotlin.math.sqrt

class AudioModemTest {

    private fun samplePayload(size: Int = 200): ByteArray =
        ByteArray(size) { ((it * 37 + 11) % 256).toByte() }

    private fun decode(pcm: ShortArray): List<ByteArray> {
        val frames = ArrayList<ByteArray>()
        val demodulator = AudioDemodulator { frames.add(it) }
        var offset = 0
        while (offset < pcm.size) {
            val count = minOf(960, pcm.size - offset)
            demodulator.feed(pcm, offset, count)
            offset += count
        }
        return frames
    }

    private fun resample(samples: ShortArray, factor: Double): ShortArray {
        val outSize = (samples.size / factor).toInt()
        val out = ShortArray(outSize)
        for (i in 0 until outSize) {
            val position = i * factor
            val index = position.toInt()
            val fraction = position - index
            val a = samples[index].toDouble()
            val b = if (index + 1 < samples.size) samples[index + 1].toDouble() else 0.0
            out[i] = (a * (1.0 - fraction) + b * fraction).toInt().toShort()
        }
        return out
    }

    @Test
    fun roundTripsCleanFrameWithOffset() {
        val payload = samplePayload()
        val pcm = AudioModem.encodeFramePcm(payload)
        val padded = ShortArray(37) + pcm + ShortArray(3000)
        val frames = decode(padded)
        assertEquals(1, frames.size)
        assertArrayEquals(payload, frames[0])
    }

    @Test
    fun roundTripsWithGainNoiseAndClockDrift() {
        val payload = samplePayload()
        val base = AudioModem.encodeFramePcm(payload)
        // 60 ppm relative clock drift, quiet recording level and 10 dB SNR.
        val drifted = resample(base, 1.0 + 60e-6)
        val random = Random(42)
        val gain = 0.1
        var power = 0.0
        for (sample in drifted) {
            val value = sample * gain
            power += value * value
        }
        power /= drifted.size
        val noiseSd = sqrt(power / 10.0.pow(10.0 / 10.0))
        val start = 140
        val received = ShortArray(start + drifted.size + 3000)
        for (i in drifted.indices) {
            val noisy = drifted[i] * gain + random.nextGaussian() * noiseSd
            received[start + i] = noisy.toInt().coerceIn(-32768, 32767).toShort()
        }
        val frames = decode(received)
        assertEquals(1, frames.size)
        assertArrayEquals(payload, frames[0])
    }

    private fun renderSymbols(symbols: IntArray): ShortArray {
        val out = ShortArray(symbols.size * AudioModem.SYMBOL_SAMPLES)
        var index = 0
        for (symbol in symbols) {
            val increment = 2.0 * Math.PI * AudioModem.TONES[symbol] / AudioModem.SAMPLE_RATE
            for (i in 0 until AudioModem.SYMBOL_SAMPLES) {
                var phase = increment * i
                while (phase >= 2.0 * Math.PI) phase -= 2.0 * Math.PI
                out[index++] = (kotlin.math.sin(phase) * AudioModem.AMPLITUDE * 32767.0).toInt().toShort()
            }
        }
        return out
    }

    @Test
    fun ignoresCorruptedFrame() {
        val payload = samplePayload()
        val pcm = AudioModem.encodeFramePcm(payload)
        // Rewrite the 16-bit length field from 200 to 199: the frame then reads
        // one byte short of payload and a misaligned CRC, so it must be dropped.
        val shorterLength = renderSymbols(intArrayOf(0, 0, 0, 0, 3, 0, 1, 3))
        val start = 16 * AudioModem.SYMBOL_SAMPLES
        shorterLength.copyInto(pcm, start)
        val frames = decode(pcm + ShortArray(3000))
        assertEquals(0, frames.size)
    }

    @Test
    fun detectsControlTonesButIgnoresData() {
        for (tone in AudioControl.Tone.values()) {
            val burst = AudioControl.pcm(tone)
            val clip = ShortArray(500) + burst + ShortArray(2000)
            val detector = AudioControlDetector()
            var found: AudioControl.Tone? = null
            var offset = 0
            while (offset < clip.size && found == null) {
                val count = minOf(480, clip.size - offset)
                found = detector.feed(clip, offset, count)
                offset += count
            }
            assertEquals(tone, found)
        }
        val data = AudioModem.encodeFramePcm(samplePayload())
        val detector = AudioControlDetector()
        var found: AudioControl.Tone? = null
        var offset = 0
        while (offset < data.size && found == null) {
            val count = minOf(480, data.size - offset)
            found = detector.feed(data, offset, count)
            offset += count
        }
        assertNull(found)
    }

    @Test
    fun encodesAndDecodesMessageChunks() {
        val name = "照片 2026.jpg"
        val data = ByteArray(AudioProtocol.maxFileChunk(name.toByteArray(Charsets.UTF_8).size)) {
            (it * 7).toByte()
        }
        val body = AudioProtocol.encodeFileChunk(123L, name, 100_000L, 4096L, data)
        val link = AudioProtocol.encodeLinkFrame(999, 7, body)
        assertTrue(link.size <= AudioProtocol.MAX_FRAME_PAYLOAD)

        val frame = AudioProtocol.decodeLinkFrame(link)
        assertNotNull(frame)
        assertEquals(999, frame!!.sessionId)
        assertEquals(7, frame.seq)
        val chunk = AudioProtocol.decodeBody(frame.body) as AudioProtocol.MessageChunk.File
        assertEquals(123L, chunk.id)
        assertEquals(name, chunk.name)
        assertEquals(100_000L, chunk.totalSize)
        assertEquals(4096L, chunk.offset)
        assertArrayEquals(data, chunk.data)

        val text = "你好，声波传文字！".toByteArray(Charsets.UTF_8)
        val textBody = AudioProtocol.encodeTextChunk(42L, text.size, 0, text)
        val textChunk = AudioProtocol.decodeBody(textBody) as AudioProtocol.MessageChunk.Text
        assertEquals(text.size, textChunk.totalBytes)
        assertArrayEquals(text, textChunk.data)
    }
}
