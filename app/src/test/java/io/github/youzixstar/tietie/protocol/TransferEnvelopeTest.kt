package io.github.youzixstar.tietie.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TransferEnvelopeTest {

    @Test
    fun roundTripsNoneWithAck() {
        val envelope = TransferEnvelope.Envelope(
            TransferEnvelope.Ack(123456789L, 65536L),
            TransferEnvelope.Payload.None,
        )
        val decoded = TransferEnvelope.decodeOrNull(TransferEnvelope.encode(envelope))
        assertNotNull(decoded)
        assertEquals(123456789L, decoded!!.ack.transferId)
        assertEquals(65536L, decoded.ack.offset)
        assertTrue(decoded.payload is TransferEnvelope.Payload.None)
    }

    @Test
    fun roundTripsText() {
        val text = "贴贴 · hello 🌍\n第二行"
        val envelope = TransferEnvelope.Envelope(
            TransferEnvelope.Ack(0L, 0L),
            TransferEnvelope.Payload.Text(text),
        )
        val decoded = TransferEnvelope.decodeOrNull(TransferEnvelope.encode(envelope))
        assertNotNull(decoded)
        val payload = decoded!!.payload as TransferEnvelope.Payload.Text
        assertEquals(text, payload.text)
    }

    @Test
    fun roundTripsFileChunk() {
        val data = ByteArray(TransferEnvelope.MAX_FILE_CHUNK) { (it * 31 + 7).toByte() }
        val chunk = TransferEnvelope.Payload.FileChunk(
            transferId = -42L,
            name = "照片 2026.jpg",
            totalSize = 1_000_000L,
            offset = 32768L,
            data = data,
        )
        val envelope = TransferEnvelope.Envelope(TransferEnvelope.Ack(9L, 123L), chunk)
        val decoded = TransferEnvelope.decodeOrNull(TransferEnvelope.encode(envelope))
        assertNotNull(decoded)
        val payload = decoded!!.payload as TransferEnvelope.Payload.FileChunk
        assertEquals(-42L, payload.transferId)
        assertEquals("照片 2026.jpg", payload.name)
        assertEquals(1_000_000L, payload.totalSize)
        assertEquals(32768L, payload.offset)
        assertArrayEquals(data, payload.data)
        assertEquals(9L, decoded.ack.transferId)
        assertEquals(123L, decoded.ack.offset)
    }

    @Test
    fun rejectsOversizedText() {
        val huge = "a".repeat(Protocol.MAX_PAYLOAD)
        val envelope = TransferEnvelope.Envelope(
            TransferEnvelope.Ack(0L, 0L),
            TransferEnvelope.Payload.Text(huge),
        )
        try {
            TransferEnvelope.encode(envelope)
            fail("oversized text must be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun rejectsInvalidFileChunksWhenEncoding() {
        val cases = listOf(
            // empty name
            TransferEnvelope.Payload.FileChunk(1L, "", 10L, 0L, byteArrayOf(1)),
            // zero total size
            TransferEnvelope.Payload.FileChunk(1L, "a", 0L, 0L, byteArrayOf(1)),
            // empty data
            TransferEnvelope.Payload.FileChunk(1L, "a", 10L, 0L, ByteArray(0)),
            // chunk exceeds total
            TransferEnvelope.Payload.FileChunk(1L, "a", 10L, 5L, ByteArray(6) { 1 }),
            // offset beyond total
            TransferEnvelope.Payload.FileChunk(1L, "a", 10L, 11L, byteArrayOf(1)),
            // chunk larger than MAX_FILE_CHUNK
            TransferEnvelope.Payload.FileChunk(
                1L, "a", 1_000_000L, 0L, ByteArray(TransferEnvelope.MAX_FILE_CHUNK + 1),
            ),
        )
        for (chunk in cases) {
            try {
                TransferEnvelope.encode(TransferEnvelope.Envelope(TransferEnvelope.Ack(0L, 0L), chunk))
                fail("invalid chunk should be rejected: $chunk")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun decodeReturnsNullForCorruptOrTruncatedData() {
        val valid = TransferEnvelope.encode(
            TransferEnvelope.Envelope(
                TransferEnvelope.Ack(1L, 2L),
                TransferEnvelope.Payload.Text("hello"),
            ),
        )
        assertNull(TransferEnvelope.decodeOrNull(valid.copyOf(TransferEnvelope.HEADER_SIZE - 1)))

        val wrongVersion = valid.clone()
        wrongVersion[5] = 9
        assertNull(TransferEnvelope.decodeOrNull(wrongVersion))

        val wrongKind = valid.clone()
        wrongKind[4] = 7
        assertNull(TransferEnvelope.decodeOrNull(wrongKind))

        val noneWithTrailing = valid.clone()
        noneWithTrailing[4] = TransferEnvelope.KIND_NONE.toByte()
        assertNull(TransferEnvelope.decodeOrNull(noneWithTrailing))
    }

    @Test
    fun detectsEnvelopeMagic() {
        val encoded = TransferEnvelope.encode(
            TransferEnvelope.Envelope(
                TransferEnvelope.Ack(0L, 0L),
                TransferEnvelope.Payload.None,
            ),
        )
        assertTrue(TransferEnvelope.looksLikeEnvelope(encoded))
        assertFalse(TransferEnvelope.looksLikeEnvelope("hello".toByteArray()))
    }
}
