package io.github.youzixstar.tietie.protocol;

import java.util.Arrays;

/**
 * Card side of TieTie Link v1: a pure state machine driven by command APDUs.
 *
 * <p>One instance handles one tap. {@code HostApduService.processCommandApdu()}
 * forwards each command here and returns the response ({@code data + SW}).
 * The instance is created with the payload this phone wants to send; the
 * payload it receives is committed (and handed to the listener) when the
 * reader's END command validates its length and CRC.
 *
 * <p>All methods are thread-safe.
 */
public final class CardSession {

    /** Callbacks for data received from the reader and delivery confirmation. */
    public interface Listener {

        /** The reader's payload passed length and CRC checks. */
        default void onReceived(byte[] payload) {
        }

        /** The reader pulled every chunk of our payload and sent BYE. */
        default void onDelivered() {
        }
    }

    private enum State { IDLE, RECEIVING, SERVING, FAILED }

    private final byte[] outgoing;
    private final Listener listener;

    private State state = State.IDLE;
    private int incomingLength;
    private int incomingCrc;
    private byte[] incoming;
    private int incomingReceived;
    private int nextSequence;
    private boolean[] pulled;

    /**
     * @param outgoingPayload payload served to the next reader; copied, max
     *                        {@link Protocol#MAX_PAYLOAD} bytes
     * @param listener        optional callbacks
     */
    public CardSession(byte[] outgoingPayload, Listener listener) {
        if (outgoingPayload == null) {
            throw new IllegalArgumentException("outgoing payload is null");
        }
        if (outgoingPayload.length > Protocol.MAX_PAYLOAD) {
            throw new IllegalArgumentException(
                    "outgoing payload exceeds " + Protocol.MAX_PAYLOAD + " bytes");
        }
        this.outgoing = Arrays.copyOf(outgoingPayload, outgoingPayload.length);
        this.listener = listener;
        this.pulled = new boolean[Protocol.chunkCount(outgoing.length)];
    }

    /**
     * Handles one command APDU.
     *
     * @param commandApdu complete command APDU ({@code CLA INS P1 P2 Lc [data]})
     * @return response ({@code [data] SW1 SW2}); never null
     */
    public synchronized byte[] process(byte[] commandApdu) {
        Apdus.ParsedCommand command;
        try {
            command = Apdus.parse(commandApdu);
        } catch (IllegalArgumentException e) {
            return Protocol.statusWord(Protocol.SW_GENERIC);
        }

        if (command.cla == Apdus.SELECT_CLA && command.ins == Apdus.SELECT_INS) {
            if (command.p1 == Apdus.SELECT_P1
                    && command.p2 == Apdus.SELECT_P2
                    && Arrays.equals(command.data, Protocol.AID)) {
                reset();
                return Protocol.statusWord(Protocol.SW_OK);
            }
            return Protocol.statusWord(Protocol.SW_UNSUPPORTED);
        }

        if (state == State.FAILED) {
            return Protocol.statusWord(Protocol.SW_BAD_STATE);
        }
        if (command.cla != Protocol.CLA_PROPRIETARY) {
            return Protocol.statusWord(Protocol.SW_UNSUPPORTED);
        }

        switch (command.ins) {
            case Protocol.INS_BEGIN:
                return onBegin(command);
            case Protocol.INS_DATA:
                return onData(command);
            case Protocol.INS_END:
                return onEnd(command);
            case Protocol.INS_PULL:
                return onPull(command);
            case Protocol.INS_BYE:
                return onBye(command);
            default:
                return Protocol.statusWord(Protocol.SW_UNSUPPORTED);
        }
    }

    private void reset() {
        state = State.IDLE;
        incomingLength = 0;
        incomingCrc = 0;
        incoming = null;
        incomingReceived = 0;
        nextSequence = 0;
        pulled = new boolean[Protocol.chunkCount(outgoing.length)];
    }

    private byte[] onBegin(Apdus.ParsedCommand command) {
        if (state != State.IDLE) {
            return status(Protocol.SW_BAD_STATE);
        }
        if (command.data.length != 8) {
            return status(Protocol.SW_BAD_LENGTH);
        }
        long length = Protocol.getUInt32(command.data, 0);
        if (length > Protocol.MAX_PAYLOAD) {
            return status(Protocol.SW_TOO_LARGE);
        }
        incomingLength = (int) length;
        incomingCrc = (int) Protocol.getUInt32(command.data, 4);
        incoming = new byte[incomingLength];
        incomingReceived = 0;
        nextSequence = 0;
        pulled = new boolean[Protocol.chunkCount(outgoing.length)];
        state = State.RECEIVING;

        byte[] metadata = new byte[8];
        Protocol.putUInt32(metadata, 0, outgoing.length);
        Protocol.putUInt32(metadata, 4, Protocol.crc32(outgoing) & 0xFFFFFFFFL);
        return Apdus.withSw(metadata, Protocol.SW_OK);
    }

    private byte[] onData(Apdus.ParsedCommand command) {
        if (state != State.RECEIVING) {
            return status(Protocol.SW_BAD_STATE);
        }
        int sequence = sequenceOf(command);
        if (sequence != nextSequence) {
            return status(Protocol.SW_BAD_SEQUENCE);
        }
        int length = command.data.length;
        if (length == 0 || length > Protocol.CHUNK_SIZE) {
            return status(Protocol.SW_BAD_LENGTH);
        }
        if (incomingReceived + length > incomingLength) {
            return status(Protocol.SW_BAD_LENGTH);
        }
        System.arraycopy(command.data, 0, incoming, incomingReceived, length);
        incomingReceived += length;
        nextSequence++;
        return status(Protocol.SW_OK);
    }

    private byte[] onEnd(Apdus.ParsedCommand command) {
        if (state != State.RECEIVING) {
            return status(Protocol.SW_BAD_STATE);
        }
        if (command.data.length != 0) {
            return status(Protocol.SW_BAD_LENGTH);
        }
        if (incomingReceived != incomingLength) {
            state = State.FAILED;
            return status(Protocol.SW_BAD_LENGTH);
        }
        if (Protocol.crc32(incoming) != incomingCrc) {
            state = State.FAILED;
            return status(Protocol.SW_BAD_CRC);
        }

        byte[] received = incoming;
        incoming = null;
        state = State.SERVING;
        if (listener != null) {
            listener.onReceived(received);
        }
        return status(Protocol.SW_OK);
    }

    private byte[] onPull(Apdus.ParsedCommand command) {
        if (state != State.SERVING) {
            return status(Protocol.SW_BAD_STATE);
        }
        int sequence = sequenceOf(command);
        if (sequence >= pulled.length) {
            return status(Protocol.SW_BAD_SEQUENCE);
        }
        int offset = sequence * Protocol.CHUNK_SIZE;
        int length = Math.min(Protocol.CHUNK_SIZE, outgoing.length - offset);
        pulled[sequence] = true;
        return Apdus.withSw(
                Arrays.copyOfRange(outgoing, offset, offset + length), Protocol.SW_OK);
    }

    private byte[] onBye(Apdus.ParsedCommand command) {
        if (state != State.SERVING) {
            return status(Protocol.SW_BAD_STATE);
        }
        if (command.data.length != 0) {
            return status(Protocol.SW_BAD_LENGTH);
        }
        for (boolean served : pulled) {
            if (!served) {
                return status(Protocol.SW_BAD_STATE);
            }
        }
        state = State.IDLE;
        if (listener != null) {
            listener.onDelivered();
        }
        return status(Protocol.SW_OK);
    }

    private static int sequenceOf(Apdus.ParsedCommand command) {
        return ((command.p1 & 0xFF) << 8) | (command.p2 & 0xFF);
    }

    private static byte[] status(int sw) {
        return Protocol.statusWord(sw);
    }
}
