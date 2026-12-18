package io.github.youzixstar.tietie.protocol;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

/**
 * JVM-only loopback tests: a fake transport feeds the initiator's APDUs
 * straight into a {@link CardSession}. No Android or NFC hardware needed.
 */
public class ProtocolLoopbackTest {

    private static final class LoopbackTransport implements Initiator.Transport {
        private final CardSession card;

        LoopbackTransport(CardSession card) {
            this.card = card;
        }

        @Override
        public byte[] transceive(byte[] commandApdu) {
            return card.process(commandApdu);
        }
    }

    private static final class RecordingListener implements CardSession.Listener {
        final AtomicReference<byte[]> received = new AtomicReference<>();
        final AtomicBoolean delivered = new AtomicBoolean();

        @Override
        public void onReceived(byte[] payload) {
            received.set(payload);
        }

        @Override
        public void onDelivered() {
            delivered.set(true);
        }
    }

    private static byte[] exchange(byte[] cardPayload, byte[] readerPayload,
                                   RecordingListener listener) throws IOException {
        CardSession card = new CardSession(cardPayload, listener);
        return new Initiator(new LoopbackTransport(card)).exchange(readerPayload);
    }

    private static byte[] randomBytes(int length, long seed) {
        byte[] data = new byte[length];
        new Random(seed).nextBytes(data);
        return data;
    }

    private static byte[] beginCommand(byte[] payload) {
        byte[] meta = new byte[8];
        Protocol.putUInt32(meta, 0, payload.length);
        Protocol.putUInt32(meta, 4, Protocol.crc32(payload) & 0xFFFFFFFFL);
        return Apdus.command(Protocol.INS_BEGIN, 0, 0, meta);
    }

    private static int sw(byte[] response) {
        return Apdus.sw(response);
    }

    private static final byte[] EMPTY = new byte[0];

    @Test
    public void exchangesSmallTextBothWays() throws Exception {
        byte[] cardText = "来自卡片的：贴贴！".getBytes(StandardCharsets.UTF_8);
        byte[] readerText = "来自读卡方的：碰一下。".getBytes(StandardCharsets.UTF_8);

        RecordingListener listener = new RecordingListener();
        byte[] remote = exchange(cardText, readerText, listener);

        assertArrayEquals(cardText, remote);
        assertArrayEquals(readerText, listener.received.get());
        assertTrue(listener.delivered.get());
    }

    @Test
    public void exchangesLargeRandomPayload() throws Exception {
        byte[] cardPayload = randomBytes(5000, 1L);
        byte[] readerPayload = randomBytes(4097, 2L);

        RecordingListener listener = new RecordingListener();
        byte[] remote = exchange(cardPayload, readerPayload, listener);

        assertArrayEquals(cardPayload, remote);
        assertArrayEquals(readerPayload, listener.received.get());
        assertTrue(listener.delivered.get());
    }

    @Test
    public void exchangesMaximumSizePayloads() throws Exception {
        byte[] cardPayload = randomBytes(Protocol.MAX_PAYLOAD, 3L);
        byte[] readerPayload = randomBytes(Protocol.MAX_PAYLOAD, 4L);

        RecordingListener listener = new RecordingListener();
        byte[] remote = exchange(cardPayload, readerPayload, listener);

        assertArrayEquals(cardPayload, remote);
        assertArrayEquals(readerPayload, listener.received.get());
        assertTrue(listener.delivered.get());
    }

    @Test
    public void handlesEmptyPayloadsInBothDirections() throws Exception {
        RecordingListener listener = new RecordingListener();
        byte[] remote = exchange(EMPTY, EMPTY, listener);

        assertArrayEquals(EMPTY, remote);
        assertTrue(listener.received.get() != null);
        assertEquals(0, listener.received.get().length);
        assertTrue(listener.delivered.get());
    }

    @Test
    public void handlesOneEmptyDirectionAtATime() throws Exception {
        byte[] text = "只有一边有字".getBytes(StandardCharsets.UTF_8);

        RecordingListener emptyCardListener = new RecordingListener();
        byte[] remote = exchange(EMPTY, text, emptyCardListener);
        assertArrayEquals(EMPTY, remote);
        assertArrayEquals(text, emptyCardListener.received.get());
        assertTrue(emptyCardListener.delivered.get());

        RecordingListener emptyReaderListener = new RecordingListener();
        remote = exchange(text, EMPTY, emptyReaderListener);
        assertArrayEquals(text, remote);
        assertTrue(emptyReaderListener.received.get() != null);
        assertEquals(0, emptyReaderListener.received.get().length);
        assertTrue(emptyReaderListener.delivered.get());
    }

    @Test
    public void corruptedIncomingDataIsRejected() {
        byte[] readerPayload = randomBytes(600, 7L);
        RecordingListener listener = new RecordingListener();
        CardSession card = new CardSession(EMPTY, listener);

        Initiator.Transport corruptingTransport = new Initiator.Transport() {
            private boolean corrupted;

            @Override
            public byte[] transceive(byte[] commandApdu) {
                byte[] apdu = commandApdu;
                if (!corrupted
                        && apdu.length > 5
                        && apdu[0] == (byte) Protocol.CLA_PROPRIETARY
                        && apdu[1] == Protocol.INS_DATA) {
                    corrupted = true;
                    apdu = apdu.clone();
                    apdu[apdu.length - 1] ^= 0x01;
                }
                return card.process(apdu);
            }
        };

        try {
            new Initiator(corruptingTransport).exchange(readerPayload);
            fail("corrupted DATA must be rejected at END");
        } catch (ProtocolException e) {
            assertEquals(Protocol.SW_BAD_CRC, e.getSw());
        } catch (IOException e) {
            fail("unexpected IOException: " + e);
        }

        assertNull(listener.received.get());
        assertFalse(listener.delivered.get());
    }

    @Test
    public void outOfOrderDataIsRejectedWithoutLosingTheSession() {
        byte[] payload = "hello".getBytes(StandardCharsets.UTF_8);
        RecordingListener listener = new RecordingListener();
        CardSession card = new CardSession(EMPTY, listener);

        assertEquals(Protocol.SW_OK, sw(card.process(Apdus.selectAid(Protocol.AID))));
        assertEquals(Protocol.SW_OK, sw(card.process(beginCommand(payload))));

        // seq 1 before seq 0: rejected, state stays RECEIVING.
        assertEquals(Protocol.SW_BAD_SEQUENCE, sw(card.process(
                Apdus.commandWithSequence(Protocol.INS_DATA, 1, payload))));
        assertNull(listener.received.get());

        // The retry with the right sequence still works.
        assertEquals(Protocol.SW_OK, sw(card.process(
                Apdus.commandWithSequence(Protocol.INS_DATA, 0, payload))));
        assertEquals(Protocol.SW_OK, sw(card.process(
                Apdus.command(Protocol.INS_END, 0, 0, null))));
        assertArrayEquals(payload, listener.received.get());

        // Card payload is empty, so PULL seq 0 is out of range.
        assertEquals(Protocol.SW_BAD_SEQUENCE, sw(card.process(
                Apdus.commandWithSequence(Protocol.INS_PULL, 0, null))));
        assertEquals(Protocol.SW_OK, sw(card.process(
                Apdus.command(Protocol.INS_BYE, 0, 0, null))));
        assertTrue(listener.delivered.get());
    }

    @Test
    public void pullIsIdempotentAndByeRequiresEveryChunk() {
        byte[] outgoing = randomBytes(500, 9L); // 240 + 240 + 20
        RecordingListener listener = new RecordingListener();
        CardSession card = new CardSession(outgoing, listener);

        assertEquals(Protocol.SW_OK, sw(card.process(Apdus.selectAid(Protocol.AID))));
        assertEquals(Protocol.SW_OK, sw(card.process(beginCommand(EMPTY))));
        assertEquals(Protocol.SW_OK, sw(card.process(
                Apdus.command(Protocol.INS_END, 0, 0, null))));
        assertTrue(listener.received.get() != null);

        // Nothing pulled yet.
        assertEquals(Protocol.SW_BAD_STATE, sw(card.process(
                Apdus.command(Protocol.INS_BYE, 0, 0, null))));

        byte[] firstPull = card.process(
                Apdus.commandWithSequence(Protocol.INS_PULL, 0, null));
        byte[] repeatedPull = card.process(
                Apdus.commandWithSequence(Protocol.INS_PULL, 0, null));
        assertEquals(Protocol.SW_OK, sw(firstPull));
        assertArrayEquals(firstPull, repeatedPull);
        assertArrayEquals(Arrays.copyOfRange(outgoing, 0, 240), Apdus.data(firstPull));

        // Still missing chunks 1 and 2.
        assertEquals(Protocol.SW_BAD_STATE, sw(card.process(
                Apdus.command(Protocol.INS_BYE, 0, 0, null))));

        byte[] secondPull = card.process(
                Apdus.commandWithSequence(Protocol.INS_PULL, 1, null));
        byte[] thirdPull = card.process(
                Apdus.commandWithSequence(Protocol.INS_PULL, 2, null));
        assertEquals(Protocol.SW_OK, sw(secondPull));
        assertEquals(Protocol.SW_OK, sw(thirdPull));
        assertArrayEquals(Arrays.copyOfRange(outgoing, 480, 500), Apdus.data(thirdPull));

        assertEquals(Protocol.SW_BAD_SEQUENCE, sw(card.process(
                Apdus.commandWithSequence(Protocol.INS_PULL, 3, null))));
        assertEquals(Protocol.SW_OK, sw(card.process(
                Apdus.command(Protocol.INS_BYE, 0, 0, null))));
        assertTrue(listener.delivered.get());
    }

    @Test
    public void noDeliveryConfirmationWithoutBye() {
        byte[] cardPayload = "card".getBytes(StandardCharsets.UTF_8);
        byte[] readerPayload = "reader".getBytes(StandardCharsets.UTF_8);
        RecordingListener listener = new RecordingListener();
        CardSession card = new CardSession(cardPayload, listener);
        Initiator.Transport losesBye = new Initiator.Transport() {
            @Override
            public byte[] transceive(byte[] commandApdu) throws IOException {
                if (commandApdu.length > 1
                        && commandApdu[0] == (byte) Protocol.CLA_PROPRIETARY
                        && commandApdu[1] == Protocol.INS_BYE) {
                    throw new IOException("hand slipped before BYE");
                }
                return card.process(commandApdu);
            }
        };

        try {
            new Initiator(losesBye).exchange(readerPayload);
            fail("the transport was supposed to fail on BYE");
        } catch (IOException expected) {
            // The card accepted the reader's payload at END, but BYE never arrived.
        }
        assertArrayEquals(readerPayload, listener.received.get());
        assertFalse(listener.delivered.get());
    }

    @Test
    public void rejectsMalformedAndUnknownCommands() {
        RecordingListener listener = new RecordingListener();
        CardSession card = new CardSession(EMPTY, listener);

        // Shorter than a header.
        assertEquals(Protocol.SW_GENERIC, sw(card.process(new byte[]{1, 2, 3})));
        // Lc says 5 bytes but only 2 follow.
        assertEquals(Protocol.SW_GENERIC, sw(card.process(
                new byte[]{(byte) 0x80, 0x11, 0, 0, 5, 1, 2})));
        // Unknown instruction.
        assertEquals(Protocol.SW_UNSUPPORTED, sw(card.process(
                Apdus.command(0x7F, 0, 0, null))));
        // Wrong AID.
        assertEquals(Protocol.SW_UNSUPPORTED, sw(card.process(
                Apdus.selectAid(new byte[]{0x01, 0x02, 0x03, 0x04, 0x05}))));
        // Wrong state.
        assertEquals(Protocol.SW_BAD_STATE, sw(card.process(
                Apdus.command(Protocol.INS_END, 0, 0, null))));
    }

    @Test
    public void initiatorRejectsOversizedPayloadBeforeTouchingTheLink() {
        Initiator.Transport neverCalled = new Initiator.Transport() {
            @Override
            public byte[] transceive(byte[] commandApdu) {
                throw new AssertionError("transport must not be used for an oversized payload");
            }
        };
        try {
            new Initiator(neverCalled).exchange(new byte[Protocol.MAX_PAYLOAD + 1]);
            fail("oversized payload must be rejected");
        } catch (ProtocolException e) {
            assertEquals(Protocol.SW_TOO_LARGE, e.getSw());
        } catch (IOException e) {
            fail("unexpected IOException: " + e);
        }
    }
}
