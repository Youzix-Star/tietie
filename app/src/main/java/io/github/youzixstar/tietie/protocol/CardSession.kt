package io.github.youzixstar.tietie.protocol

import io.github.youzixstar.tietie.Logs
import java.util.Arrays
import java.util.Locale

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
    private val outgoingCrc: Int = Protocol.crc32(outgoing)
    private val outgoingChunks: Int = Protocol.chunkCount(outgoing.size)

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
        pulled = BooleanArray(outgoingChunks)
        Logs.i(
            TAG,
            "session created outgoing=${outgoing.size}B crc=${crcHex(outgoingCrc)} " +
                "chunks=$outgoingChunks",
        )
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
        } catch (e: IllegalArgumentException) {
            Logs.w(TAG, "malformed command APDU (${commandApdu.size}B): ${e.message}")
            return respond(Protocol.SW_GENERIC)
        }

        if (command.cla == Apdus.SELECT_CLA && command.ins == Apdus.SELECT_INS) {
            if (command.p1 == Apdus.SELECT_P1 &&
                command.p2 == Apdus.SELECT_P2 &&
                Arrays.equals(command.data, Protocol.AID)
            ) {
                Logs.i(TAG, "SELECT AID=${Apdus.hex(command.data)} -> reset session (accept)")
                reset()
                return respond(Protocol.SW_OK)
            }
            Logs.w(
                TAG,
                "SELECT rejected: p1=${command.p1.toHexByte()} p2=${command.p2.toHexByte()} " +
                    "aid=${Apdus.hex(command.data)}",
            )
            return respond(Protocol.SW_UNSUPPORTED)
        }

        if (state == State.FAILED) {
            Logs.w(TAG, "reject command in FAILED state: ins=${command.ins.toHexByte()}")
            return respond(Protocol.SW_BAD_STATE)
        }
        if (command.cla != Protocol.CLA_PROPRIETARY) {
            Logs.w(
                TAG,
                "reject unsupported CLA=${command.cla.toHexByte()} ins=${command.ins.toHexByte()}",
            )
            return respond(Protocol.SW_UNSUPPORTED)
        }

        return when (command.ins) {
            Protocol.INS_BEGIN -> onBegin(command)
            Protocol.INS_DATA -> onData(command)
            Protocol.INS_END -> onEnd(command)
            Protocol.INS_PULL -> onPull(command)
            Protocol.INS_BYE -> onBye(command)
            else -> {
                Logs.w(TAG, "unknown INS=${command.ins.toHexByte()}")
                respond(Protocol.SW_UNSUPPORTED)
            }
        }
    }

    private fun reset() {
        state = State.IDLE
        incomingLength = 0
        incomingCrc = 0
        incoming = null
        incomingReceived = 0
        nextSequence = 0
        pulled = BooleanArray(outgoingChunks)
        Logs.d(TAG, "state=IDLE incoming=null pulled=0/$outgoingChunks")
    }

    private fun onBegin(command: Apdus.ParsedCommand): ByteArray {
        if (state != State.IDLE) {
            Logs.w(TAG, "BEGIN rejected: state=$state expected IDLE")
            return status(Protocol.SW_BAD_STATE)
        }
        if (command.data.size != 8) {
            Logs.w(TAG, "BEGIN rejected: data=${command.data.size}B expected 8B")
            return status(Protocol.SW_BAD_LENGTH)
        }
        val length = Protocol.getUInt32(command.data, 0)
        if (length > Protocol.MAX_PAYLOAD) {
            Logs.w(TAG, "BEGIN rejected: remote length=$length > ${Protocol.MAX_PAYLOAD}")
            return status(Protocol.SW_TOO_LARGE)
        }
        incomingLength = length.toInt()
        incomingCrc = Protocol.getUInt32(command.data, 4).toInt()
        incoming = ByteArray(incomingLength)
        incomingReceived = 0
        nextSequence = 0
        pulled = BooleanArray(outgoingChunks)
        state = State.RECEIVING
        Logs.i(
            TAG,
            "BEGIN accepted remote=${incomingLength}B crc=${crcHex(incomingCrc)} " +
                "replyOutgoing=${outgoing.size}B crc=${crcHex(outgoingCrc)} state=RECEIVING",
        )

        val metadata = ByteArray(8)
        Protocol.putUInt32(metadata, 0, outgoing.size.toLong())
        Protocol.putUInt32(metadata, 4, outgoingCrc.toLong() and 0xFFFFFFFFL)
        return Apdus.withSw(metadata, Protocol.SW_OK)
    }

    private fun onData(command: Apdus.ParsedCommand): ByteArray {
        if (state != State.RECEIVING) {
            Logs.w(TAG, "DATA rejected: state=$state expected RECEIVING")
            return status(Protocol.SW_BAD_STATE)
        }
        val sequence = sequenceOf(command)
        if (sequence != nextSequence) {
            Logs.w(TAG, "DATA rejected: seq=$sequence expected=$nextSequence")
            return status(Protocol.SW_BAD_SEQUENCE)
        }
        val length = command.data.size
        if (length == 0 || length > Protocol.CHUNK_SIZE) {
            Logs.w(TAG, "DATA seq=$sequence rejected: bad length=$length")
            return status(Protocol.SW_BAD_LENGTH)
        }
        if (incomingReceived + length > incomingLength) {
            Logs.w(
                TAG,
                "DATA seq=$sequence rejected: overflow received=$incomingReceived " +
                    "len=$length total=$incomingLength",
            )
            return status(Protocol.SW_BAD_LENGTH)
        }
        val target = incoming ?: return status(Protocol.SW_BAD_STATE)
        System.arraycopy(command.data, 0, target, incomingReceived, length)
        incomingReceived += length
        nextSequence++
        Logs.d(
            TAG,
            "DATA seq=$sequence len=$length crc=${crcHex(Protocol.crc32(command.data))} " +
                "received=$incomingReceived/$incomingLength",
        )
        return status(Protocol.SW_OK)
    }

    private fun onEnd(command: Apdus.ParsedCommand): ByteArray {
        if (state != State.RECEIVING) {
            Logs.w(TAG, "END rejected: state=$state expected RECEIVING")
            return status(Protocol.SW_BAD_STATE)
        }
        if (command.data.isNotEmpty()) {
            Logs.w(TAG, "END rejected: unexpected data ${command.data.size}B")
            return status(Protocol.SW_BAD_LENGTH)
        }
        if (incomingReceived != incomingLength) {
            state = State.FAILED
            Logs.w(
                TAG,
                "END rejected: received=$incomingReceived expected=$incomingLength -> state=FAILED",
            )
            return status(Protocol.SW_BAD_LENGTH)
        }
        val received = incoming ?: ByteArray(0)
        val actualCrc = Protocol.crc32(received)
        if (actualCrc != incomingCrc) {
            state = State.FAILED
            Logs.w(
                TAG,
                "END rejected: crc=${crcHex(actualCrc)} expected=${crcHex(incomingCrc)} -> state=FAILED",
            )
            return status(Protocol.SW_BAD_CRC)
        }

        incoming = null
        state = State.SERVING
        Logs.i(TAG, "END accepted: received=${received.size}B crc=${crcHex(actualCrc)} state=SERVING")
        try {
            listener?.onReceived(received)
        } catch (e: RuntimeException) {
            Logs.e(TAG, "onReceived listener failed", e)
        }
        return status(Protocol.SW_OK)
    }

    private fun onPull(command: Apdus.ParsedCommand): ByteArray {
        if (state != State.SERVING) {
            Logs.w(TAG, "PULL rejected: state=$state expected SERVING")
            return status(Protocol.SW_BAD_STATE)
        }
        val sequence = sequenceOf(command)
        if (sequence >= pulled.size) {
            Logs.w(TAG, "PULL rejected: seq=$sequence out of range chunks=${pulled.size}")
            return status(Protocol.SW_BAD_SEQUENCE)
        }
        val offset = sequence * Protocol.CHUNK_SIZE
        val length = minOf(Protocol.CHUNK_SIZE, outgoing.size - offset)
        pulled[sequence] = true
        val chunk = outgoing.copyOfRange(offset, offset + length)
        Logs.d(
            TAG,
            "PULL seq=$sequence off=$offset len=$length crc=${crcHex(Protocol.crc32(chunk))} " +
                "pulled=${pulled.count { it }}/${pulled.size}",
        )
        return Apdus.withSw(chunk, Protocol.SW_OK)
    }

    private fun onBye(command: Apdus.ParsedCommand): ByteArray {
        if (state != State.SERVING) {
            Logs.w(TAG, "BYE rejected: state=$state expected SERVING")
            return status(Protocol.SW_BAD_STATE)
        }
        if (command.data.isNotEmpty()) {
            Logs.w(TAG, "BYE rejected: unexpected data ${command.data.size}B")
            return status(Protocol.SW_BAD_LENGTH)
        }
        if (pulled.any { !it }) {
            Logs.w(
                TAG,
                "BYE rejected: pulled=${pulled.count { it }}/${pulled.size} (not all chunks pulled)",
            )
            return status(Protocol.SW_BAD_STATE)
        }
        state = State.IDLE
        Logs.i(TAG, "BYE accepted: outgoing=${outgoing.size}B delivered onDelivered")
        try {
            listener?.onDelivered()
        } catch (e: RuntimeException) {
            Logs.e(TAG, "onDelivered listener failed", e)
        }
        return status(Protocol.SW_OK)
    }

    private fun sequenceOf(command: Apdus.ParsedCommand): Int =
        ((command.p1 and 0xFF) shl 8) or (command.p2 and 0xFF)

    private fun status(sw: Int): ByteArray {
        Logs.d(TAG, "status=${sw.toHexWord()} state=$state")
        return Protocol.statusWord(sw)
    }

    private fun respond(sw: Int): ByteArray = status(sw)

    private fun Int.toHexByte(): String = String.format(Locale.US, "%02X", this and 0xFF)

    private fun Int.toHexWord(): String = String.format(Locale.US, "%04X", this and 0xFFFF)

    private fun crcHex(value: Int): String = String.format(Locale.US, "%08X", value)

    private companion object {
        const val TAG = "HCE-SESSION"
    }
}
