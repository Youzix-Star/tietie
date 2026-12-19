package io.github.youzixstar.tietie.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Random

/**
 * JVM-only loopback tests: a fake transport feeds the initiator's APDUs
 * straight into a [CardSession]. No Android or NFC hardware needed.
 */
class ProtocolLoopbackTest {

    private class LoopbackTransport(private val card: CardSession) : Initiator.Transport {
        override fun transceive(commandApdu: ByteArray): ByteArray = card.process(commandApdu)
    }

    private class RecordingListener : CardSession.Listener {
        @Volatile
        var received: ByteArray? = null

        @Volatile
        var delivered: Boolean = false

        override fun onReceived(payload: ByteArray) {
            received = payload
        }

        override fun onDelivered() {
            delivered = true
        }
    }

    private fun exchange(
        cardPayload: ByteArray,
        readerPayload: ByteArray,
        listener: RecordingListener,
    ): ByteArray {
        val card = CardSession(cardPayload, listener)
        return Initiator(LoopbackTransport(card)).exchange(readerPayload)
    }

    private fun randomBytes(length: Int, seed: Long): ByteArray {
        val data = ByteArray(length)
        Random(seed).nextBytes(data)
        return data
    }

    private fun beginCommand(payload: ByteArray): ByteArray {
        val meta = ByteArray(8)
        Protocol.putUInt32(meta, 0, payload.size.toLong())
        Protocol.putUInt32(meta, 4, Protocol.crc32(payload).toLong() and 0xFFFFFFFFL)
        return Apdus.command(Protocol.INS_BEGIN, 0, 0, meta)
    }

    private fun sw(response: ByteArray): Int = Apdus.sw(response)

    private val empty = ByteArray(0)

    @Test
    fun exchangesSmallTextBothWays() {
        val cardText = "来自卡片的：贴贴！".toByteArray(StandardCharsets.UTF_8)
        val readerText = "来自读卡方的：碰一下。".toByteArray(StandardCharsets.UTF_8)

        val listener = RecordingListener()
        val remote = exchange(cardText, readerText, listener)

        assertArrayEquals(cardText, remote)
        assertArrayEquals(readerText, listener.received)
        assertTrue(listener.delivered)
    }

    @Test
    fun exchangesLargeRandomPayload() {
        val cardPayload = randomBytes(5000, 1L)
        val readerPayload = randomBytes(4097, 2L)

        val listener = RecordingListener()
        val remote = exchange(cardPayload, readerPayload, listener)

        assertArrayEquals(cardPayload, remote)
        assertArrayEquals(readerPayload, listener.received)
        assertTrue(listener.delivered)
    }

    @Test
    fun exchangesMaximumSizePayloads() {
        val cardPayload = randomBytes(Protocol.MAX_PAYLOAD, 3L)
        val readerPayload = randomBytes(Protocol.MAX_PAYLOAD, 4L)

        val listener = RecordingListener()
        val remote = exchange(cardPayload, readerPayload, listener)

        assertArrayEquals(cardPayload, remote)
        assertArrayEquals(readerPayload, listener.received)
        assertTrue(listener.delivered)
    }

    @Test
    fun handlesEmptyPayloadsInBothDirections() {
        val listener = RecordingListener()
        val remote = exchange(empty, empty, listener)

        assertArrayEquals(empty, remote)
        assertTrue(listener.received != null)
        assertEquals(0, listener.received!!.size)
        assertTrue(listener.delivered)
    }

    @Test
    fun handlesOneEmptyDirectionAtATime() {
        val text = "只有一边有字".toByteArray(StandardCharsets.UTF_8)

        val emptyCardListener = RecordingListener()
        var remote = exchange(empty, text, emptyCardListener)
        assertArrayEquals(empty, remote)
        assertArrayEquals(text, emptyCardListener.received)
        assertTrue(emptyCardListener.delivered)

        val emptyReaderListener = RecordingListener()
        remote = exchange(text, empty, emptyReaderListener)
        assertArrayEquals(text, remote)
        assertTrue(emptyReaderListener.received != null)
        assertEquals(0, emptyReaderListener.received!!.size)
        assertTrue(emptyReaderListener.delivered)
    }

    @Test
    fun corruptedIncomingDataIsRejected() {
        val readerPayload = randomBytes(600, 7L)
        val listener = RecordingListener()
        val card = CardSession(empty, listener)

        val corruptingTransport = object : Initiator.Transport {
            private var corrupted = false

            override fun transceive(commandApdu: ByteArray): ByteArray {
                var apdu = commandApdu
                if (!corrupted &&
                    apdu.size > 5 &&
                    apdu[0] == Protocol.CLA_PROPRIETARY.toByte() &&
                    apdu[1] == Protocol.INS_DATA.toByte()
                ) {
                    corrupted = true
                    apdu = apdu.clone()
                    apdu[apdu.size - 1] = (apdu[apdu.size - 1].toInt() xor 0x01).toByte()
                }
                return card.process(apdu)
            }
        }

        try {
            Initiator(corruptingTransport).exchange(readerPayload)
            fail("corrupted DATA must be rejected at END")
        } catch (e: ProtocolException) {
            assertEquals(Protocol.SW_BAD_CRC, e.sw)
        } catch (e: IOException) {
            fail("unexpected IOException: $e")
        }

        assertNull(listener.received)
        assertFalse(listener.delivered)
    }

    @Test
    fun outOfOrderDataIsRejectedWithoutLosingTheSession() {
        val payload = "hello".toByteArray(StandardCharsets.UTF_8)
        val listener = RecordingListener()
        val card = CardSession(empty, listener)

        assertEquals(Protocol.SW_OK, sw(card.process(Apdus.selectAid(Protocol.AID))))
        assertEquals(Protocol.SW_OK, sw(card.process(beginCommand(payload))))

        // seq 1 before seq 0: rejected, state stays RECEIVING.
        assertEquals(
            Protocol.SW_BAD_SEQUENCE,
            sw(card.process(Apdus.commandWithSequence(Protocol.INS_DATA, 1, payload))),
        )
        assertNull(listener.received)

        // The retry with the right sequence still works.
        assertEquals(
            Protocol.SW_OK,
            sw(card.process(Apdus.commandWithSequence(Protocol.INS_DATA, 0, payload))),
        )
        assertEquals(Protocol.SW_OK, sw(card.process(Apdus.command(Protocol.INS_END, 0, 0, null))))
        assertArrayEquals(payload, listener.received)

        // Card payload is empty, so PULL seq 0 is out of range.
        assertEquals(
            Protocol.SW_BAD_SEQUENCE,
            sw(card.process(Apdus.commandWithSequence(Protocol.INS_PULL, 0, null))),
        )
        assertEquals(Protocol.SW_OK, sw(card.process(Apdus.command(Protocol.INS_BYE, 0, 0, null))))
        assertTrue(listener.delivered)
    }

    @Test
    fun pullIsIdempotentAndByeRequiresEveryChunk() {
        val outgoing = randomBytes(500, 9L) // 240 + 240 + 20
        val listener = RecordingListener()
        val card = CardSession(outgoing, listener)

        assertEquals(Protocol.SW_OK, sw(card.process(Apdus.selectAid(Protocol.AID))))
        assertEquals(Protocol.SW_OK, sw(card.process(beginCommand(empty))))
        assertEquals(Protocol.SW_OK, sw(card.process(Apdus.command(Protocol.INS_END, 0, 0, null))))
        assertTrue(listener.received != null)

        // Nothing pulled yet.
        assertEquals(
            Protocol.SW_BAD_STATE,
            sw(card.process(Apdus.command(Protocol.INS_BYE, 0, 0, null))),
        )

        val firstPull = card.process(Apdus.commandWithSequence(Protocol.INS_PULL, 0, null))
        val repeatedPull = card.process(Apdus.commandWithSequence(Protocol.INS_PULL, 0, null))
        assertEquals(Protocol.SW_OK, sw(firstPull))
        assertArrayEquals(firstPull, repeatedPull)
        assertArrayEquals(outgoing.copyOfRange(0, 240), Apdus.data(firstPull))

        // Still missing chunks 1 and 2.
        assertEquals(
            Protocol.SW_BAD_STATE,
            sw(card.process(Apdus.command(Protocol.INS_BYE, 0, 0, null))),
        )

        val secondPull = card.process(Apdus.commandWithSequence(Protocol.INS_PULL, 1, null))
        val thirdPull = card.process(Apdus.commandWithSequence(Protocol.INS_PULL, 2, null))
        assertEquals(Protocol.SW_OK, sw(secondPull))
        assertEquals(Protocol.SW_OK, sw(thirdPull))
        assertArrayEquals(outgoing.copyOfRange(480, 500), Apdus.data(thirdPull))

        assertEquals(
            Protocol.SW_BAD_SEQUENCE,
            sw(card.process(Apdus.commandWithSequence(Protocol.INS_PULL, 3, null))),
        )
        assertEquals(Protocol.SW_OK, sw(card.process(Apdus.command(Protocol.INS_BYE, 0, 0, null))))
        assertTrue(listener.delivered)
    }

    @Test
    fun noDeliveryConfirmationWithoutBye() {
        val cardPayload = "card".toByteArray(StandardCharsets.UTF_8)
        val readerPayload = "reader".toByteArray(StandardCharsets.UTF_8)
        val listener = RecordingListener()
        val card = CardSession(cardPayload, listener)
        val losesBye = object : Initiator.Transport {
            override fun transceive(commandApdu: ByteArray): ByteArray {
                if (commandApdu.size > 1 &&
                    commandApdu[0] == Protocol.CLA_PROPRIETARY.toByte() &&
                    commandApdu[1] == Protocol.INS_BYE.toByte()
                ) {
                    throw IOException("hand slipped before BYE")
                }
                return card.process(commandApdu)
            }
        }

        try {
            Initiator(losesBye).exchange(readerPayload)
            fail("the transport was supposed to fail on BYE")
        } catch (_: IOException) {
            // The card accepted the reader's payload at END, but BYE never arrived.
        }
        assertArrayEquals(readerPayload, listener.received)
        assertFalse(listener.delivered)
    }

    @Test
    fun rejectsMalformedAndUnknownCommands() {
        val listener = RecordingListener()
        val card = CardSession(empty, listener)

        // Shorter than a header.
        assertEquals(Protocol.SW_GENERIC, sw(card.process(byteArrayOf(1, 2, 3))))
        // Lc says 5 bytes but only 2 follow.
        assertEquals(
            Protocol.SW_GENERIC,
            sw(card.process(byteArrayOf(0x80.toByte(), 0x11, 0, 0, 5, 1, 2))),
        )
        // Unknown instruction.
        assertEquals(Protocol.SW_UNSUPPORTED, sw(card.process(Apdus.command(0x7F, 0, 0, null))))
        // Wrong AID.
        assertEquals(
            Protocol.SW_UNSUPPORTED,
            sw(card.process(Apdus.selectAid(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)))),
        )
        // Wrong state.
        assertEquals(
            Protocol.SW_BAD_STATE,
            sw(card.process(Apdus.command(Protocol.INS_END, 0, 0, null))),
        )
    }

    @Test
    fun initiatorRejectsOversizedPayloadBeforeTouchingTheLink() {
        val neverCalled = object : Initiator.Transport {
            override fun transceive(commandApdu: ByteArray): ByteArray {
                throw AssertionError("transport must not be used for an oversized payload")
            }
        }
        try {
            Initiator(neverCalled).exchange(ByteArray(Protocol.MAX_PAYLOAD + 1))
            fail("oversized payload must be rejected")
        } catch (e: ProtocolException) {
            assertEquals(Protocol.SW_TOO_LARGE, e.sw)
        } catch (e: IOException) {
            fail("unexpected IOException: $e")
        }
    }
}
