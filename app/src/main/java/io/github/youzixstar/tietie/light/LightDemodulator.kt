package io.github.youzixstar.tietie.light

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToLong

/**
 * Streaming demodulator fed with (elapsedMs, lux) samples.
 *
 * Brightness levels are tracked with fast-attack / slow-decay envelopes to
 * follow ambient light; edges are hysteretic threshold crossings. Clock
 * recovery locks onto alternating preamble edges and then tracks all edges
 * with a simple phase correction. Pure Kotlin so unit tests can drive it
 * with synthetic lux traces.
 */
class LightDemodulator(
    private val halfBitMs: Long = LightModem.HALF_BIT_MS,
    private val minContrast: Float = 3f,
) {
    private companion object {
        const val SYNC_SHIFT_BITS = 24
        const val SYNC_PATTERN = 0xAAAA7E
    }

    private var hi = Float.NaN
    private var lo = Float.NaN
    private var lastSampleT = Long.MIN_VALUE
    private var lit = false

    private var lastEdgeT = Long.MIN_VALUE
    private var locked = false
    private var bitMs = halfBitMs * 2
    private var nextMidT = Long.MIN_VALUE
    private var lastDecodeMidT = Long.MIN_VALUE

    private var candidateDir = 0
    private var candidateEdgeT = 0L
    private var candidateEdges = 0
    private var candidateInterval = 0L
    private var intervalSum = 0L
    private var intervalCount = 0

    private var shift = 0
    private var shiftBits = 0
    private var inFrame = false
    private var expectingLength = false
    private var frameLen = 0
    private var payload = ByteArray(0)
    private var payloadPos = 0
    private var byteAcc = 0
    private var byteBits = 0
    private var crcHi = 0
    private var crcBytes = 0

    fun reset() {
        hi = Float.NaN
        lo = Float.NaN
        lastSampleT = Long.MIN_VALUE
        lit = false
        lastEdgeT = Long.MIN_VALUE
        locked = false
        bitMs = halfBitMs * 2
        nextMidT = Long.MIN_VALUE
        lastDecodeMidT = Long.MIN_VALUE
        clearLockCandidate()
        clearParser()
    }

    fun feed(tMs: Long, lux: Float): ByteArray? {
        val value = if (lux.isFinite()) lux.coerceAtLeast(0f) else 0f
        if (hi.isNaN()) {
            hi = value
            lo = value
            lastSampleT = tMs
            lit = value > (hi + lo) * 0.5f
            return null
        }
        val dt = (tMs - lastSampleT).coerceAtLeast(0L)
        lastSampleT = tMs
        val alpha = (1.0 - exp(-dt / 1200.0)).toFloat().coerceIn(0.01f, 0.5f)
        if (value > hi) hi += (value - hi) * 0.75f else hi += (value - hi) * alpha
        if (value < lo) lo += (value - lo) * 0.75f else lo += (value - lo) * alpha

        val contrast = hi - lo
        if (contrast < minContrast) {
            if (locked) unlock()
            return null
        }
        if (locked && tMs - lastEdgeT > maxOf(bitMs * 5, 900L)) {
            unlock()
        }

        val mid = (hi + lo) * 0.5f
        val band = contrast * 0.18f
        var edgeDir = 0
        if (!lit && value > mid + band) {
            lit = true
            edgeDir = 1
        } else if (lit && value < mid - band) {
            lit = false
            edgeDir = -1
        }

        var result: ByteArray? = null
        if (edgeDir != 0) {
            lastEdgeT = tMs
            if (locked) {
                reconcileEdge(tMs)
            } else {
                result = tryLock(tMs, edgeDir)
            }
        }

        if (locked) {
            var guard = 0
            while (tMs >= nextMidT - bitMs / 4 && guard < 4) {
                val bit = if (lit) 1 else 0
                lastDecodeMidT = nextMidT
                nextMidT += bitMs
                guard++
                val maybe = pushBit(bit)
                if (maybe != null) result = maybe
            }
        }
        return result
    }

    private fun unlock() {
        locked = false
        clearLockCandidate()
        clearParser()
    }

    private fun clearLockCandidate() {
        candidateDir = 0
        candidateEdgeT = 0L
        candidateEdges = 0
        candidateInterval = 0L
        intervalSum = 0L
        intervalCount = 0
    }

    private fun clearParser() {
        shift = 0
        shiftBits = 0
        inFrame = false
        expectingLength = false
        frameLen = 0
        payload = ByteArray(0)
        payloadPos = 0
        byteAcc = 0
        byteBits = 0
        crcHi = 0
        crcBytes = 0
    }

    private fun tryLock(tMs: Long, dir: Int): ByteArray? {
        if (candidateDir == 0) {
            candidateDir = dir
            candidateEdgeT = tMs
            candidateEdges = 1
            return null
        }
        if (dir == candidateDir) {
            candidateDir = dir
            candidateEdgeT = tMs
            candidateEdges = 1
            candidateInterval = 0L
            intervalSum = 0L
            intervalCount = 0
            return null
        }
        val interval = tMs - candidateEdgeT
        if (candidateEdges > 1) {
            val tolerance = (candidateInterval * 0.30f).toLong().coerceAtLeast(8L)
            if (abs(interval - candidateInterval) > tolerance) {
                candidateDir = dir
                candidateEdgeT = tMs
                candidateEdges = 1
                candidateInterval = 0L
                intervalSum = 0L
                intervalCount = 0
                return null
            }
        }
        candidateInterval = interval
        candidateEdgeT = tMs
        candidateDir = dir
        candidateEdges++
        intervalSum += interval
        intervalCount++
        if (candidateEdges >= 4) {
            val avg = intervalSum / intervalCount
            val nominal = halfBitMs * 2
            val plausible = avg in (nominal * 0.6).toLong()..(nominal * 1.8).toLong()
            if (plausible) {
                bitMs = avg
                nextMidT = tMs + bitMs
                lastDecodeMidT = tMs
                locked = true
                clearParser()
            }
            clearLockCandidate()
        }
        return null
    }

    private fun reconcileEdge(tMs: Long) {
        val step = bitMs / 2.0
        if (step <= 0.0) return
        val delta = tMs - nextMidT
        val nearest = (delta / step).roundToLong()
        val err = delta - nearest * step
        if (abs(err) <= bitMs * 0.30) {
            val adjust = (err * 0.30).roundToLong()
            val candidate = nextMidT + adjust
            nextMidT = maxOf(candidate, lastDecodeMidT + bitMs - bitMs / 4)
        }
    }

    private fun pushBit(bit: Int): ByteArray? {
        shift = ((shift shl 1) or bit) and 0xFFFFFF
        if (shiftBits < 32) shiftBits++
        if (!inFrame) {
            if (shiftBits >= SYNC_SHIFT_BITS && shift == SYNC_PATTERN) {
                inFrame = true
                expectingLength = true
                frameLen = 0
                payload = ByteArray(0)
                payloadPos = 0
                byteAcc = 0
                byteBits = 0
                crcHi = 0
                crcBytes = 0
            }
            return null
        }
        byteAcc = (byteAcc shl 1) or bit
        byteBits++
        if (byteBits < 8) return null
        val b = byteAcc and 0xFF
        byteAcc = 0
        byteBits = 0
        return handleByte(b)
    }

    private fun handleByte(b: Int): ByteArray? {
        if (expectingLength) {
            expectingLength = false
            if (b !in 1..LightProtocol.MAX_FRAME_PAYLOAD) {
                inFrame = false
                shift = 0
                shiftBits = 0
                return null
            }
            frameLen = b
            payload = ByteArray(b)
            payloadPos = 0
            return null
        }
        if (payloadPos < frameLen) {
            payload[payloadPos++] = b.toByte()
            return null
        }
        if (crcBytes == 0) {
            crcHi = b
            crcBytes = 1
            return null
        }
        val crc = (crcHi shl 8) or b
        val ok = crc == LightProtocol.crc16(payload)
        val out = if (ok) payload else null
        inFrame = false
        shift = 0
        shiftBits = 0
        return out
    }
}
