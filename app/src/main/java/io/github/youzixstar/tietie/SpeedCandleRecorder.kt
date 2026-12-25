package io.github.youzixstar.tietie

/**
 * One second of transfer speed drawn as a candlestick (KB/s): [open] is the
 * first sample of the bucket, [high] / [low] its extremes and [close] the
 * latest sample.
 */
data class SpeedCandle(
    val open: Float,
    val high: Float,
    val low: Float,
    val close: Float,
) {
    val isUp: Boolean get() = close > open
    val isDown: Boolean get() = close < open
}

/**
 * Rolls irregular speed samples into fixed [bucketMs] candlesticks and keeps
 * at most [maxCandles] of them. The newest bucket is returned as a live
 * (still forming) candle. Thread-safe.
 */
class SpeedCandleRecorder(
    private val bucketMs: Long = 1000L,
    private val maxCandles: Int = 24,
) {
    private val lock = Any()
    private val closed = ArrayDeque<SpeedCandle>()
    private var bucketId = Long.MIN_VALUE
    private var open = 0f
    private var high = 0f
    private var low = 0f
    private var close = 0f

    fun reset() {
        synchronized(lock) {
            closed.clear()
            bucketId = Long.MIN_VALUE
            open = 0f
            high = 0f
            low = 0f
            close = 0f
        }
    }

    fun snapshot(): List<SpeedCandle> = synchronized(lock) { snapshotLocked() }

    /** Feeds one speed observation and returns the candle list including the live bucket. */
    fun sample(nowMs: Long, kbPerSec: Float): List<SpeedCandle> = synchronized(lock) {
        val v = if (kbPerSec.isFinite()) kbPerSec.coerceAtLeast(0f) else 0f
        val bucket = Math.floorDiv(nowMs, bucketMs)
        when {
            bucketId == Long.MIN_VALUE -> {
                bucketId = bucket
                open = v
                high = v
                low = v
                close = v
            }
            bucket == bucketId -> {
                if (v > high) high = v
                if (v < low) low = v
                close = v
            }
            bucket > bucketId -> {
                val prevClose = close
                val gap = bucket - bucketId
                pushLocked(SpeedCandle(open, high, low, close))
                if (gap > maxCandles) {
                    // Too long a pause to draw honestly; start a fresh series.
                    closed.clear()
                } else {
                    // Paused buckets close flat at the previous close.
                    var missing = gap - 1L
                    while (missing > 0L && closed.size < maxCandles) {
                        pushLocked(SpeedCandle(prevClose, prevClose, prevClose, prevClose))
                        missing--
                    }
                }
                bucketId = bucket
                open = v
                high = v
                low = v
                close = v
            }
            else -> {
                // Clock went backwards: keep folding into the current bucket.
                if (v > high) high = v
                if (v < low) low = v
                close = v
            }
        }
        snapshotLocked()
    }

    private fun pushLocked(candle: SpeedCandle) {
        closed.addLast(candle)
        while (closed.size > maxCandles) closed.removeFirst()
    }

    private fun snapshotLocked(): List<SpeedCandle> {
        if (bucketId == Long.MIN_VALUE) return emptyList()
        val total = closed.size + 1
        val skip = (total - maxCandles).coerceAtLeast(0)
        val out = ArrayList<SpeedCandle>(total - skip)
        var index = 0
        for (candle in closed) {
            if (index++ >= skip) out.add(candle)
        }
        out.add(SpeedCandle(open, high, low, close))
        return out
    }
}
