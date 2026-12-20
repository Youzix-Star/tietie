package io.github.youzixstar.tietie.imagefax

import org.audiofax.core.FaxDecoder
import org.audiofax.core.FaxEncoder
import org.audiofax.core.LiveDecoder
import org.audiofax.core.Profiles
import org.audiofax.core.RxDemod
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ImageFaxCoreTest {

    @Test
    fun offlineRoundTrip() {
        val payload = Random(42).nextBytes(300)
        val frame = FaxEncoder.encode(payload, 640, 480, true, false, Profiles.P4, 7, 0, 1)
        val results = FaxDecoder.decodeAll(frame.samples, null)
        assertTrue(results.isNotEmpty())
        val result = results.firstOrNull { it.crcOk }
        assertNotNull(result)
        assertArrayEquals(payload, result!!.payload)
        assertEquals(640, result.header.width)
        assertEquals(480, result.header.height)
        assertEquals(4, result.profile.id)
        assertEquals(7, result.header.msgId)
    }

    @Test
    fun liveDecoderDeliversFrameAndProgress() {
        val payload = Random(7).nextBytes(450)
        val frame = FaxEncoder.encode(payload, 800, 600, true, true, Profiles.P5, 9, 0, 1)
        val live = LiveDecoder()
        val received = ArrayList<RxDemod.Result>()
        var partialCalls = 0
        live.setPartialListener { _, prefix, _, progress ->
            partialCalls++
            assertTrue(prefix.isNotEmpty())
            assertTrue(progress in 0.0..1.0)
        }
        val chunk = 960
        var pos = 0
        while (pos < frame.samples.size) {
            val n = minOf(chunk, frame.samples.size - pos)
            val part = DoubleArray(n)
            System.arraycopy(frame.samples, pos, part, 0, n)
            received += live.feed(part, 0, n)
            pos += n
        }
        val result = received.firstOrNull { it.crcOk }
        assertNotNull(result)
        assertArrayEquals(payload, result!!.payload)
        assertTrue("expected progressive updates, got $partialCalls", partialCalls > 0)
    }
}
