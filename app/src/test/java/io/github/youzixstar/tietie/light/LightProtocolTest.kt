package io.github.youzixstar.tietie.light

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LightProtocolTest {

    @Test
    fun textChunkRoundTrip() {
        val body = LightProtocol.encodeTextChunk(1234, 12, 6, "world!".toByteArray())
        val chunk = LightProtocol.decodeBody(body)
        assertNotNull(chunk)
        assertEquals(1234, chunk!!.id)
        assertEquals(12, chunk.totalBytes)
        assertEquals(6, chunk.offset)
        assertArrayEquals("world!".toByteArray(), chunk.data)
    }

    @Test
    fun linkFrameRoundTrip() {
        val body = byteArrayOf(1, 2, 3, 4, 5)
        val frame = LightProtocol.encodeLinkFrame(7, 3, body)
        val decoded = LightProtocol.decodeLinkFrame(frame)
        assertNotNull(decoded)
        assertEquals(7, decoded!!.sessionId)
        assertEquals(3, decoded.seq)
        assertArrayEquals(body, decoded.body)
        assertNull(LightProtocol.decodeLinkFrame(byteArrayOf(0, 0, 0, 1)))
    }

    @Test
    fun airFrameRejectsBadCrc() {
        val payload = byteArrayOf(9, 8, 7, 6, 5)
        val air = LightModem.encodeAirFrame(payload)
        assertArrayEquals(payload, LightModem.decodeAirFrame(air))
        air[air.size - 1] = (air.last().toInt() xor 0x55).toByte()
        assertNull(LightModem.decodeAirFrame(air))
    }

    @Test
    fun demodulatorDecodesSyntheticTorchTrace() {
        val payload = LightProtocol.encodeLinkFrame(
            5,
            0,
            LightProtocol.encodeTextChunk(77, 5, 0, "hello".toByteArray()),
        )
        val air = LightModem.encodeAirFrame(payload)
        val levels = LightModem.encodeLevels(air)
        val demod = LightDemodulator()
        var t = 0L
        val half = LightModem.HALF_BIT_MS
        while (t < 600L) {
            demod.feed(t, 100f)
            t += 4L
        }
        val start = t + 100L
        var decoded: ByteArray? = null
        for (i in levels.indices) {
            val until = start + (i + 1) * half
            while (t < until) {
                val lux = 100f + if (levels[i]) 180f else 0f
                val out = demod.feed(t, lux)
                if (out != null) decoded = out
                t += 4L
            }
        }
        assertNotNull("payload should be decoded", decoded)
        assertArrayEquals(payload, decoded)
    }

    @Test
    fun crcIsStable() {
        val crc = LightProtocol.crc16("123456789".toByteArray())
        assertEquals(0x29B1, crc)
        assertTrue(LightProtocol.MAX_TEXT_CHUNK > 0)
    }
}
