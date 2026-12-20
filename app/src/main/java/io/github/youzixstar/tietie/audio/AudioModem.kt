package io.github.youzixstar.tietie.audio

import io.github.youzixstar.tietie.protocol.Protocol
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val TWO_PI = 2.0 * PI

/**
 * Acoustic modem for TieTie's speaker-to-microphone file transfer.
 *
 * Modulation: 4-FSK (2 bits per symbol), 200 symbols/s at 48 kHz. One symbol is
 * [SYMBOL_SAMPLES] long and carries one of four tones; the receiver analyses a
 * centred [WINDOW_SAMPLES] window whose DFT bins are exactly the four tones
 * (bins 4..7, 300 Hz apart).
 *
 * Frame layout:
 * ```
 * preamble (16 known symbols for sync)
 * length   (16 bits, payload byte count)
 * payload  (length bytes)
 * crc32    (32 bits over the payload)
 * ```
 * Bits are sent MSB first, two bits per symbol. The same pure-JVM code is used
 * by the Android audio threads and by the unit tests.
 */
object AudioModem {
    const val SAMPLE_RATE = 48000
    const val SYMBOL_SAMPLES = 240
    const val WINDOW_SAMPLES = 160
    const val HOP_SAMPLES = 20
    const val HOPS_PER_SYMBOL = SYMBOL_SAMPLES / HOP_SAMPLES

    const val TONE_COUNT = 4
    val TONES = intArrayOf(1200, 1500, 1800, 2100)

    /** DFT bins of [TONES] inside an [WINDOW_SAMPLES]-sample window (300 Hz/bin). */
    val TONE_BINS = intArrayOf(4, 5, 6, 7)

    const val MAX_FRAME_PAYLOAD = 256
    const val AMPLITUDE = 0.62

    /** 16-symbol sync word (low periodic autocorrelation). */
    val PREAMBLE = intArrayOf(1, 3, 2, 1, 3, 0, 2, 3, 2, 0, 1, 0, 1, 2, 0, 3)

    /** Renders one complete frame (preamble + length + payload + CRC) as 16-bit PCM. */
    fun encodeFramePcm(payload: ByteArray): ShortArray {
        require(payload.isNotEmpty() && payload.size <= MAX_FRAME_PAYLOAD) {
            "audio frame payload must be 1..$MAX_FRAME_PAYLOAD bytes, got ${payload.size}"
        }
        val symbols = buildSymbols(payload)
        val out = ShortArray(symbols.size * SYMBOL_SAMPLES)
        var phase = 0.0
        var index = 0
        for (symbol in symbols) {
            val increment = TWO_PI * TONES[symbol] / SAMPLE_RATE
            for (i in 0 until SYMBOL_SAMPLES) {
                val sample = sin(phase) * AMPLITUDE * 32767.0
                out[index++] = sample.toInt().toShort()
                phase += increment
                if (phase >= TWO_PI) phase -= TWO_PI
            }
        }
        return out
    }

    private fun buildSymbols(payload: ByteArray): IntArray {
        val totalBits = 16 + payload.size * 8 + 32
        require(totalBits % 2 == 0)
        val symbols = IntArray(PREAMBLE.size + totalBits / 2)
        PREAMBLE.copyInto(symbols, 0)
        val bits = IntArray(totalBits)
        var cursor = 0

        fun pushBit(bit: Int) {
            bits[cursor++] = bit and 1
        }

        val length = payload.size
        for (i in 15 downTo 0) pushBit(length ushr i)
        for (byte in payload) {
            val value = byte.toInt() and 0xFF
            for (i in 7 downTo 0) pushBit(value ushr i)
        }
        val crc = Protocol.crc32(payload)
        for (i in 31 downTo 0) pushBit(crc ushr i)

        var outIndex = PREAMBLE.size
        var bitIndex = 0
        while (bitIndex < totalBits) {
            symbols[outIndex++] = (bits[bitIndex] shl 1) or bits[bitIndex + 1]
            bitIndex += 2
        }
        return symbols
    }
}

/**
 * Streaming demodulator for [AudioModem] frames.
 *
 * Feed arbitrary PCM chunks with [feed]; when a complete frame passes its CRC32
 * [onFrame] is invoked with the payload. The demodulator never blocks and uses
 * bounded memory, so it can run directly on the microphone read thread.
 *
 * Sync works by keeping, for each of the [AudioModem.HOPS_PER_SYMBOL] hop
 * phases, a ring of the last 16 symbol decisions; a full 16/16 match with the
 * preamble selects the timing phase for the rest of the frame.
 */
class AudioDemodulator(private val onFrame: (ByteArray) -> Unit) {

    private val cosTable: Array<DoubleArray>
    private val sinTable: Array<DoubleArray>

    private val window = ShortArray(AudioModem.WINDOW_SAMPLES)
    private val pending = ShortArray(AudioModem.HOP_SAMPLES)
    private var pendingCount = 0
    private var samplesSeen = 0L

    private var hopIndex = 0L

    private val phaseTones = Array(AudioModem.HOPS_PER_SYMBOL) { IntArray(PREAMBLE_SIZE) { -1 } }
    private val phaseQuals = Array(AudioModem.HOPS_PER_SYMBOL) { FloatArray(PREAMBLE_SIZE) }

    private var decoding = false
    private var nextSymbolHop = 0L
    private var bits = IntArray(MAX_BITS)
    private var bitCount = 0
    private var symbolCount = 0
    private var payloadLength = 0
    private var neededSymbols = 0

    init {
        cosTable = Array(AudioModem.TONE_COUNT) { tone ->
            val bin = AudioModem.TONE_BINS[tone]
            DoubleArray(AudioModem.WINDOW_SAMPLES) { n ->
                cos(TWO_PI * bin * n / AudioModem.WINDOW_SAMPLES)
            }
        }
        sinTable = Array(AudioModem.TONE_COUNT) { tone ->
            val bin = AudioModem.TONE_BINS[tone]
            DoubleArray(AudioModem.WINDOW_SAMPLES) { n ->
                sin(TWO_PI * bin * n / AudioModem.WINDOW_SAMPLES)
            }
        }
    }

    fun feed(samples: ShortArray, offset: Int = 0, length: Int = samples.size) {
        var i = offset
        val end = offset + length
        while (i < end) {
            val take = minOf(AudioModem.HOP_SAMPLES - pendingCount, end - i)
            System.arraycopy(samples, i, pending, pendingCount, take)
            pendingCount += take
            i += take
            if (pendingCount == AudioModem.HOP_SAMPLES) {
                pendingCount = 0
                val keep = AudioModem.WINDOW_SAMPLES - AudioModem.HOP_SAMPLES
                System.arraycopy(window, AudioModem.HOP_SAMPLES, window, 0, keep)
                System.arraycopy(pending, 0, window, keep, AudioModem.HOP_SAMPLES)
                samplesSeen += AudioModem.HOP_SAMPLES
                if (samplesSeen >= AudioModem.WINDOW_SAMPLES) {
                    processHop()
                }
            }
        }
    }

    private fun processHop() {
        val best = bestTone()
        if (!decoding) {
            searchStep(best.tone, best.quality, best.total)
        } else if (hopIndex == nextSymbolHop) {
            nextSymbolHop += AudioModem.HOPS_PER_SYMBOL
            feedSymbol(best.tone)
        }
        hopIndex++
    }

    private class Decision(val tone: Int, val quality: Double, val total: Double)

    private fun bestTone(): Decision {
        val energies = DoubleArray(AudioModem.TONE_COUNT)
        var total = 0.0
        for (tone in 0 until AudioModem.TONE_COUNT) {
            val cos = cosTable[tone]
            val sin = sinTable[tone]
            var re = 0.0
            var im = 0.0
            for (n in 0 until AudioModem.WINDOW_SAMPLES) {
                val x = window[n].toDouble()
                re += x * cos[n]
                im += x * sin[n]
            }
            val energy = re * re + im * im
            energies[tone] = energy
            total += energy
        }
        var best = 0
        for (tone in 1 until AudioModem.TONE_COUNT) {
            if (energies[tone] > energies[best]) best = tone
        }
        val quality = if (total > 0.0) energies[best] / total else 0.0
        return Decision(best, quality, total)
    }

    private fun searchStep(tone: Int, quality: Double, total: Double) {
        val phase = (hopIndex % AudioModem.HOPS_PER_SYMBOL).toInt()
        val round = hopIndex / AudioModem.HOPS_PER_SYMBOL
        val slot = (round % PREAMBLE_SIZE).toInt()
        if (quality >= SEARCH_MIN_QUALITY && total >= SEARCH_MIN_ENERGY) {
            phaseTones[phase][slot] = tone
            phaseQuals[phase][slot] = quality.toFloat()
        } else {
            phaseTones[phase][slot] = -1
            phaseQuals[phase][slot] = 0f
        }
        if (round < PREAMBLE_SIZE - 1) return

        var matches = 0
        for (j in 0 until PREAMBLE_SIZE) {
            var pos = slot - (PREAMBLE_SIZE - 1) + j
            while (pos < 0) pos += PREAMBLE_SIZE
            if (phaseTones[phase][pos % PREAMBLE_SIZE] == AudioModem.PREAMBLE[j]) matches++
        }
        if (matches == PREAMBLE_SIZE) {
            decoding = true
            nextSymbolHop = hopIndex + AudioModem.HOPS_PER_SYMBOL
            bitCount = 0
            symbolCount = 0
            neededSymbols = 8
            payloadLength = 0
            for (p in 0 until AudioModem.HOPS_PER_SYMBOL) {
                for (j in 0 until PREAMBLE_SIZE) {
                    phaseTones[p][j] = -1
                    phaseQuals[p][j] = 0f
                }
            }
        }
    }

    private fun feedSymbol(symbol: Int) {
        bits[bitCount++] = (symbol shr 1) and 1
        bits[bitCount++] = symbol and 1
        symbolCount++
        if (symbolCount == 8) {
            var length = 0
            for (i in 0 until 16) length = (length shl 1) or bits[i]
            if (length <= 0 || length > AudioModem.MAX_FRAME_PAYLOAD) {
                resetSearch()
                return
            }
            payloadLength = length
            neededSymbols = 8 + payloadLength * 4 + 16
            if (bitCount > MAX_BITS) {
                resetSearch()
                return
            }
        }
        if (neededSymbols > 0 && symbolCount == neededSymbols) {
            val payload = ByteArray(payloadLength)
            var pos = 16
            for (i in 0 until payloadLength) {
                var value = 0
                for (b in 0 until 8) value = (value shl 1) or bits[pos++]
                payload[i] = value.toByte()
            }
            var crc = 0
            for (i in 0 until 32) crc = (crc shl 1) or bits[pos++]
            if (crc == Protocol.crc32(payload)) {
                onFrame(payload)
            }
            resetSearch()
        }
    }

    private fun resetSearch() {
        decoding = false
        bitCount = 0
        symbolCount = 0
        neededSymbols = 0
        payloadLength = 0
        for (p in 0 until AudioModem.HOPS_PER_SYMBOL) {
            for (j in 0 until PREAMBLE_SIZE) {
                phaseTones[p][j] = -1
                phaseQuals[p][j] = 0f
            }
        }
    }

    private companion object {
        const val PREAMBLE_SIZE = 16
        const val MAX_BITS = 16 + AudioModem.MAX_FRAME_PAYLOAD * 8 + 32
        const val SEARCH_MIN_QUALITY = 0.6
        const val SEARCH_MIN_ENERGY = 100_000.0
    }
}
