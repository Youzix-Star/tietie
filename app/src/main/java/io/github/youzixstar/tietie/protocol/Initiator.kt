package io.github.youzixstar.tietie.protocol

import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Reader side of TieTie Link v1.
 *
 * [exchange] drives one complete tap: SELECT, BEGIN, DATA*, END, PULL*, BYE.
 * It pushes the local payload to the card and returns the card's payload after
 * verifying both length and CRC32. It blocks on NFC I/O, so callers must run
 * it off the main thread.
 */
class Initiator(private val transport: Transport) {

    /** Sends one command APDU and returns the response (`data + SW`). */
    fun interface Transport {
        @Throws(IOException::class)
        fun transceive(commandApdu: ByteArray): ByteArray
    }

    init {
        requireNotNull(transport) { "transport is null" }
    }

    /**
     * Performs one bidirectional exchange.
     *
     * @param outgoingPayload local payload, 0..[Protocol.MAX_PAYLOAD] bytes
     * @return the card's payload
     * @throws ProtocolException if the peer rejects a step or its payload fails verification
     * @throws IOException       if the NFC link breaks
     */
    @Throws(IOException::class)
    fun exchange(outgoingPayload: ByteArray): ByteArray {
        if (outgoingPayload.size > Protocol.MAX_PAYLOAD) {
            throw ProtocolException(
                Protocol.SW_TOO_LARGE,
                "outgoing payload is ${outgoingPayload.size} bytes; max is ${Protocol.MAX_PAYLOAD}",
            )
        }

        // Start a fresh card session and make sure the peer speaks our protocol.
        var response = transceive(Apdus.selectAid(Protocol.AID))
        requireStatus(response, "SELECT")

        // Announce our payload and learn the card's length and CRC.
        val begin = ByteArray(8)
        Protocol.putUInt32(begin, 0, outgoingPayload.size.toLong())
        Protocol.putUInt32(begin, 4, Protocol.crc32(outgoingPayload).toLong() and 0xFFFFFFFFL)
        response = transceive(Apdus.command(Protocol.INS_BEGIN, 0, 0, begin))
        requireStatus(response, "BEGIN")
        val metadata = Apdus.data(response)
        if (metadata.size != 8) {
            throw ProtocolException(
                Protocol.SW_BAD_LENGTH,
                "BEGIN response must carry 8 bytes, got ${metadata.size}",
            )
        }
        val remoteLengthLong = Protocol.getUInt32(metadata, 0)
        if (remoteLengthLong > Protocol.MAX_PAYLOAD) {
            throw ProtocolException(
                Protocol.SW_TOO_LARGE,
                "card payload is $remoteLengthLong bytes; max is ${Protocol.MAX_PAYLOAD}",
            )
        }
        val remoteLength = remoteLengthLong.toInt()
        val remoteCrc = Protocol.getUInt32(metadata, 4).toInt()

        // Push our payload to the card, one chunk per DATA command.
        val chunks = Protocol.chunkCount(outgoingPayload.size)
        for (sequence in 0 until chunks) {
            val offset = sequence * Protocol.CHUNK_SIZE
            val length = minOf(Protocol.CHUNK_SIZE, outgoingPayload.size - offset)
            val chunk = outgoingPayload.copyOfRange(offset, offset + length)
            response = transceive(
                Apdus.commandWithSequence(Protocol.INS_DATA, sequence, chunk),
            )
            requireStatus(response, "DATA seq=$sequence")
        }

        // END: the card verifies and commits our payload.
        response = transceive(Apdus.command(Protocol.INS_END, 0, 0, null))
        requireStatus(response, "END")

        // Pull the card's payload chunk by chunk.
        val incoming = ByteArrayOutputStream(remoteLength)
        val remoteChunks = Protocol.chunkCount(remoteLength)
        for (sequence in 0 until remoteChunks) {
            response = transceive(
                Apdus.commandWithSequence(Protocol.INS_PULL, sequence, null),
            )
            requireStatus(response, "PULL seq=$sequence")
            val chunk = Apdus.data(response)
            val expected = minOf(Protocol.CHUNK_SIZE, remoteLength - sequence * Protocol.CHUNK_SIZE)
            if (chunk.size != expected) {
                throw ProtocolException(
                    Protocol.SW_BAD_LENGTH,
                    "PULL seq=$sequence returned ${chunk.size} bytes; expected $expected",
                )
            }
            incoming.write(chunk, 0, chunk.size)
        }
        val remotePayload = incoming.toByteArray()
        if (remotePayload.size != remoteLength ||
            Protocol.crc32(remotePayload) != remoteCrc
        ) {
            throw ProtocolException(
                Protocol.SW_BAD_CRC,
                "card payload failed length/CRC verification",
            )
        }

        // BYE: let the card mark its payload as delivered.
        response = transceive(Apdus.command(Protocol.INS_BYE, 0, 0, null))
        requireStatus(response, "BYE")

        return remotePayload
    }

    private fun transceive(commandApdu: ByteArray): ByteArray {
        val response = transport.transceive(commandApdu)
            ?: throw IOException("NFC transport returned a null response")
        if (response.size < 2) {
            throw IOException("NFC response is shorter than a status word")
        }
        return response
    }

    private fun requireStatus(response: ByteArray, step: String) {
        val status = Apdus.sw(response)
        if (status != Protocol.SW_OK) {
            throw ProtocolException(
                status,
                "card rejected $step with SW=" + String.format("%04X", status),
            )
        }
    }
}
