package io.github.youzixstar.tietie

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedCandleRecorderTest {

    @Test
    fun foldsSamplesIntoOhlcBuckets() {
        val recorder = SpeedCandleRecorder(bucketMs = 1000L, maxCandles = 24)
        assertEquals(listOf(SpeedCandle(10f, 10f, 10f, 10f)), recorder.sample(1000L, 10f))
        assertEquals(listOf(SpeedCandle(10f, 20f, 10f, 20f)), recorder.sample(1250L, 20f))
        val wickDown = recorder.sample(1500L, 5f)
        assertEquals(1, wickDown.size)
        assertEquals(SpeedCandle(10f, 20f, 5f, 5f), wickDown.single())

        val stillLive = recorder.sample(1750L, 15f)
        assertEquals(listOf(SpeedCandle(10f, 20f, 5f, 15f)), stillLive)

        val rolled = recorder.sample(2000L, 30f)
        assertEquals(2, rolled.size)
        assertEquals(SpeedCandle(10f, 20f, 5f, 15f), rolled[0])
        assertTrue(rolled[0].isUp)
        assertEquals(SpeedCandle(30f, 30f, 30f, 30f), rolled[1])
        assertTrue(!rolled[1].isUp && !rolled[1].isDown)
    }

    @Test
    fun keepsAtMostMaxCandles() {
        val recorder = SpeedCandleRecorder(bucketMs = 1000L, maxCandles = 3)
        for (i in 0..4) {
            recorder.sample(1000L + i * 1000L, (i + 1).toFloat())
        }
        val snapshot = recorder.snapshot()
        assertEquals(3, snapshot.size)
        assertEquals(listOf(3f, 4f, 5f), snapshot.map { it.close })
        // First returned candle is the oldest retained closed bucket (3s).
        assertEquals(SpeedCandle(3f, 3f, 3f, 3f), snapshot[0])
        assertEquals(SpeedCandle(5f, 5f, 5f, 5f), snapshot[2])
    }

    @Test
    fun fillsPausedBucketsWithFlatDojiAtPreviousClose() {
        val recorder = SpeedCandleRecorder(bucketMs = 1000L, maxCandles = 24)
        recorder.sample(1000L, 10f)
        val list = recorder.sample(4000L, 20f)
        assertEquals(4, list.size)
        assertEquals(SpeedCandle(10f, 10f, 10f, 10f), list[0])
        assertEquals(SpeedCandle(10f, 10f, 10f, 10f), list[1])
        assertEquals(SpeedCandle(10f, 10f, 10f, 10f), list[2])
        assertEquals(SpeedCandle(20f, 20f, 20f, 20f), list[3])
    }

    @Test
    fun hugePauseRestartsTheSeries() {
        val recorder = SpeedCandleRecorder(bucketMs = 1000L, maxCandles = 4)
        recorder.sample(1000L, 1f)
        val list = recorder.sample(11000L, 5f)
        assertEquals(listOf(SpeedCandle(5f, 5f, 5f, 5f)), list)
    }

    @Test
    fun resetClearsHistory() {
        val recorder = SpeedCandleRecorder(bucketMs = 1000L, maxCandles = 8)
        recorder.sample(1000L, 4f)
        recorder.sample(2000L, 8f)
        assertEquals(2, recorder.snapshot().size)
        recorder.reset()
        assertTrue(recorder.snapshot().isEmpty())
        assertEquals(listOf(SpeedCandle(0f, 0f, 0f, 0f)), recorder.sample(3000L, Float.NaN))
    }
}
