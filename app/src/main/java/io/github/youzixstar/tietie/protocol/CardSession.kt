package io.github.youzixstar.tietie.protocol

import java.util.Arrays

/**
 * Card side of TieTie Link v1: a pure state machine driven by command APDUs.
 *
 * One instance handles one tap. A fresh instance is created for every SELECT,
 * with the payload this phone wants to send; the payload it receives is
 * committed (and handed to the listener) once the reader's END validates its
 * length and CRC.
 */
class CardSession(
    outgoingPayload: ByteArray,
    private val listener: Listener?,
) {

    /** Callbacks for data received from the reader and delivery confirmation. */
    interface Listener {
        /** The reader's payload passed length and CRC checks. */
        fun onReceived(payload: ByteArray) {}

        /** The reader pulled every chunk of our payload and sent BYE. */
        fun onDelivered() {}
    }

    private enum class State { IDLE, RECEIVING, SERVING, FAILED }

    private val outgoing: ByteArray = outgoingPayload.copyOf()

    private var state = State.IDLE
    private var incomingLength = 0
    private var incomingCrc = 0
    private var incoming: ByteArray? = null
    private var incomingReceived = 0
    private var nextSequence = 0
    private var pulled: BooleanArray

    init {
        require(outgoing.size <= Protocol.MAX_PAYLOAD) {
            "outgoing payload exceeds ${Protocol.MAX_PAYLOAD} bytes"
        }
        pulled = BooleanArray(Protocol.chunkCount(outgoing.size))
    }

    /**
     * Handles one command APDU.
     *
     * @param commandApdu complete command APDU (`CLA INS P1 P2 Lc [data]`)
     * @return response (`[data] SW1 SW2`); never null
     */
    @Synchronized
    fun process(commandApdu: ByteArray): ByteArray {
        val command = try {
            Apdus.parse(commandApdu)
        } catch (_: IllegalArgumentException) {
            return Protocol.statusWord(Protocol.SW_GENERIC)
        }

        if (command.cla == Apdus.SELECT_CLA && command.ins == Apdus.SELECT_INS) {
            if (command.p1 == Apdus.SELECT_P1 &&
                command.p2 == Apdus.SELECT_P2 &&
                Arrays.equals(command.data, Protocol.AID)
            ) {
                reset()
                return Protocol.statusWord(Protocol.SW_OK)
            }
            return Protocol.statusWord(Protocol.SW_UNSUPPORTED)
        }

        if (state == State.FAILED) {
            return Protocol.statusWord(Protocol.SW_BAD_STATE)
        }
        if (command.cla != Protocol.CLA_PROPRIETARY) {
            return Protocol.statusWord(Protocol.SW_UNSUPPORTED)
        }

        return when (command.ins) {
            Protocol.INS_BEGIN -> onBegin(command)
            Protocol.INS_DATA -> onData(command)
            Protocol.INS_END -> onEnd(command)
            Protocol.INS_PULL -> onPull(command)
            Protocol.INS_BYE -> onBye(command)
            else -> Protocol.statusWord(Protocol.SW_UNSUPPORTED)
        }
    }

    private fun reset() {
        state = State.IDLE
        incomingLength = 0
        incomingCrc = 0
        incoming = null
        incomingReceived = 0
        nextSequence = 0
        pulled = BooleanArray(Protocol.chunkCount(outgoing.size))
    }

    private fun onBegin(command: Apdus.ParsedCommand): ByteArray {
        if (state != State.IDLE) {
            return status(Protocol.SW_BAD_STATE)
        }
        if (command.data.size != 8) {
            return status(Protocol.SW_BAD_LENGTH)
        }
        val length = Protocol.getUInt32(command.data, 0)
        if (length > Protocol.MAX_PAYLOAD) {
            return status(Protocol.SW_TOO_LARGE)
        }
        incomingLength = length.toInt()
        incomingCrc = Protocol.getUInt32(command.data, 4).toInt()
        incoming = ByteArray(incomingLength)
        incomingReceived = 0
        nextSequence = 0
        pulled = BooleanArray(Protocol.chunkCount(outgoing.size))
        state = State.RECEIVING

        val metadata = ByteArray(8)
        Protocol.putUInt32(metadata, 0, outgoing.size.toLong())
        Protocol.putUInt32(metadata, 4, Protocol.crc32(outgoing).toLong() and 0xFFFFFFFFL)
        return Apdus.withSw(metadata, Protocol.SW_OK)
    }

    private fun onData(command: Apdus.ParsedCommand): ByteArray {
        if (state != State.RECEIVING) {
            return status(Protocol.SW_BAD_STATE)
        }
        val sequence = sequenceOf(command)
        if (sequence != nextSequence) {
            return status(Protocol.SW_BAD_SEQUENCE)
        }
        val length = command.data.size
        if (length == 0 || length > Protocol.CHUNK_SIZE) {
            return status(Protocol.SW_BAD_LENGTH)
        }
        if (incomingReceived + length > incomingLength) {
            return status(Protocol.SW_BAD_LENGTH)
        }
        System.arraycopy(command.data, 0, incoming, incomingReceived, length)
        incomingReceived += length
        nextSequence++
        return status(Protocol.SW_OK)
    }

    private fun onEnd(command: Apdus.ParsedCommand): ByteArray {
        if (state != State.RECEIVING) {
            return status(Protocol.SW_BAD_STATE)
        }
        if (command.data.isNotEmpty()) {
            return status(Protocol.SW_BAD_LENGTH)
        }
        if (incomingReceived != incomingLength) {
            state = State.FAILED
            return status(Protocol.SW_BAD_LENGTH)
        }
        val received = incoming ?: ByteArray(0)
        if (Protocol.crc32(received) != incomingCrc) {
            state = State.FAILED
            return status(Protocol.SW_BAD_CRC)
        }

        incoming = null
        state = State.SERVING
        listener?.onReceived(received)
        return status(Protocol.SW_OK)
    }

    private fun onPull(command: Apdus.ParsedCommand): ByteArray {
        if (state != State.SERVING) {
            return status(Protocol.SW_BAD_STATE)
        }
        val sequence = sequenceOf(command)
        if (sequence >= pulled.size) {
            return status(Protocol.SW_BAD_SEQUENCE)
        }
        val offset = sequence * Protocol.CHUNK_SIZE
        val length = minOf(Protocol.CHUNK_SIZE, outgoing.size - offset)
        pulled[sequence] = true
        return Apdus.withSw(outgoing.copyOfRange(offset, offset + length), Protocol.SW_OK)
    }

    private fun onBye(command: Apdus.ParsedCommand): ByteArray {
        if (state != State.SERVING) {
            return status(Protocol.SW_BAD_STATE)
        }
        if (command.data.isNotEmpty()) {
            return status(Protocol.SW_BAD_LENGTH)
        }
        if (pulled.any { !it }) {
            return status(Protocol.SW_BAD_STATE)
        }
        state = State.IDLE
        listener?.onDelivered()
        return status(Protocol.SW_OK)
    }

    private fun sequenceOf(command: Apdus.ParsedCommand): Int =
        ((command.p1 and 0xFF) shl 8) or (command.p2 and 0xFF)

    private fun status(sw: Int): ByteArray = Protocol.statusWord(sw)
}
