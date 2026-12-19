package io.github.youzixstar.tietie.protocol

import io.github.youzixstar.tietie.Logs
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale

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
        val startedNs = System.nanoTime()
        Logs.i(
            TAG,
            "exchange start outgoing=${outgoingPayload.size}B crc=${crcHex(outgoingPayload)}",
        )
        if (outgoingPayload.size > Protocol.MAX_PAYLOAD) {
            Logs.e(
                TAG,
                "exchange aborted: outgoing payload ${outgoingPayload.size}B exceeds ${Protocol.MAX_PAYLOAD}B",
            )
            throw ProtocolException(
                Protocol.SW_TOO_LARGE,
                "outgoing payload is ${outgoingPayload.size} bytes; max is ${Protocol.MAX_PAYLOAD}",
            )
        }

        try {
            // Start a fresh card session and make sure the peer speaks our protocol.
            var response = transceive(Apdus.selectAid(Protocol.AID), "SELECT")
            requireStatus(response, "SELECT")

            // Announce our payload and learn the card's length and CRC.
            val begin = ByteArray(8)
            Protocol.putUInt32(begin, 0, outgoingPayload.size.toLong())
            Protocol.putUInt32(begin, 4, Protocol.crc32(outgoingPayload).toLong() and 0xFFFFFFFFL)
            response = transceive(Apdus.command(Protocol.INS_BEGIN, 0, 0, begin), "BEGIN")
            requireStatus(response, "BEGIN")
            val metadata = Apdus.data(response)
            if (metadata.size != 8) {
                Logs.e(TAG, "BEGIN response data must be 8B, got ${metadata.size}B")
                throw ProtocolException(
                    Protocol.SW_BAD_LENGTH,
                    "BEGIN response must carry 8 bytes, got ${metadata.size}",
                )
            }
            val remoteLengthLong = Protocol.getUInt32(metadata, 0)
            if (remoteLengthLong > Protocol.MAX_PAYLOAD) {
                Logs.e(TAG, "card payload $remoteLengthLong B exceeds ${Protocol.MAX_PAYLOAD}B")
                throw ProtocolException(
                    Protocol.SW_TOO_LARGE,
                    "card payload is $remoteLengthLong bytes; max is ${Protocol.MAX_PAYLOAD}",
                )
            }
            val remoteLength = remoteLengthLong.toInt()
            val remoteCrc = Protocol.getUInt32(metadata, 4).toInt()
            Logs.i(
                TAG,
                "BEGIN ok remote=${remoteLength}B crc=${String.format(Locale.US, "%08X", remoteCrc)}",
            )

            // Push our payload to the card, one chunk per DATA command.
            val outgoingCrc = Protocol.crc32(outgoingPayload)
            val chunks = Protocol.chunkCount(outgoingPayload.size)
            Logs.i(TAG, "pushing outgoing payload: chunks=$chunks chunkSize=${Protocol.CHUNK_SIZE}")
            for (sequence in 0 until chunks) {
                val offset = sequence * Protocol.CHUNK_SIZE
                val length = minOf(Protocol.CHUNK_SIZE, outgoingPayload.size - offset)
                val chunk = outgoingPayload.copyOfRange(offset, offset + length)
                response = transceive(
                    Apdus.commandWithSequence(Protocol.INS_DATA, sequence, chunk),
                    "DATA[$sequence/$chunks off=$offset len=$length crc=${crcHex(chunk)}]",
                )
                requireStatus(response, "DATA seq=$sequence")
            }
            Logs.i(
                TAG,
                "outgoing payload sent: ${outgoingPayload.size}B crc=${crcHex(outgoingCrc)}",
            )

            // END: the card verifies and commits our payload.
            response = transceive(Apdus.command(Protocol.INS_END, 0, 0, null), "END")
            requireStatus(response, "END")
            Logs.i(TAG, "END accepted by card")

            // Pull the card's payload chunk by chunk.
            val incoming = ByteArrayOutputStream(remoteLength)
            val remoteChunks = Protocol.chunkCount(remoteLength)
            Logs.i(TAG, "pulling remote payload: chunks=$remoteChunks")
            for (sequence in 0 until remoteChunks) {
                response = transceive(
                    Apdus.commandWithSequence(Protocol.INS_PULL, sequence, null),
                    "PULL[$sequence/$remoteChunks]",
                )
                requireStatus(response, "PULL seq=$sequence")
                val chunk = Apdus.data(response)
                val expected = minOf(Protocol.CHUNK_SIZE, remoteLength - sequence * Protocol.CHUNK_SIZE)
                if (chunk.size != expected) {
                    Logs.e(TAG, "PULL seq=$sequence returned ${chunk.size}B expected ${expected}B")
                    throw ProtocolException(
                        Protocol.SW_BAD_LENGTH,
                        "PULL seq=$sequence returned ${chunk.size} bytes; expected $expected",
                    )
                }
                incoming.write(chunk, 0, chunk.size)
            }
            val remotePayload = incoming.toByteArray()
            val actualCrc = Protocol.crc32(remotePayload)
            if (remotePayload.size != remoteLength || actualCrc != remoteCrc) {
                Logs.e(
                    TAG,
                    "remote payload verification failed: size=${remotePayload.size}/$remoteLength " +
                        "crc=${crcHex(actualCrc)}/${
                            String.format(Locale.US, "%08X", remoteCrc)
                        }",
                )
                throw ProtocolException(
                    Protocol.SW_BAD_CRC,
                    "card payload failed length/CRC verification",
                )
            }
            Logs.i(
                TAG,
                "remote payload verified: ${remotePayload.size}B crc=${crcHex(actualCrc)}",
            )

            // BYE: let the card mark its payload as delivered.
            response = transceive(Apdus.command(Protocol.INS_BYE, 0, 0, null), "BYE")
            requireStatus(response, "BYE")

            Logs.i(
                TAG,
                "exchange ok total=${elapsedMs(startedNs)}ms outgoing=${outgoingPayload.size}B " +
                    "incoming=${remotePayload.size}B",
            )
            return remotePayload
        } catch (e: Exception) {
            Logs.e(
                TAG,
                "exchange failed after ${elapsedMs(startedNs)}ms: ${e.javaClass.simpleName}: ${e.message}",
                e,
            )
            throw e
        }
    }

    private fun transceive(commandApdu: ByteArray, step: String): ByteArray {
        Logs.d(TAG, "TX $step len=${commandApdu.size} hex=${Apdus.hex(commandApdu)}")
        val startedNs = System.nanoTime()
        val response = try {
            transport.transceive(commandApdu)
        } catch (e: IOException) {
            Logs.e(TAG, "TX $step threw after ${elapsedMs(startedNs)}ms: ${e.message}", e)
            throw e
        }
        if (response == null) {
            Logs.e(TAG, "RX $step null response after ${elapsedMs(startedNs)}ms")
            throw IOException("NFC transport returned a null response")
        }
        Logs.d(
            TAG,
            "RX $step len=${response.size} ${elapsedMs(startedNs)}ms hex=${Apdus.hex(response)}",
        )
        if (response.size < 2) {
            Logs.e(TAG, "RX $step response shorter than a status word: ${response.size}B")
            throw IOException("NFC response is shorter than a status word")
        }
        return response
    }

    private fun requireStatus(response: ByteArray, step: String) {
        val status = Apdus.sw(response)
        if (status != Protocol.SW_OK) {
            Logs.w(
                TAG,
                "card rejected $step: SW=${String.format(Locale.US, "%04X", status)} " +
                    "response=${Apdus.hex(response)}",
            )
            throw ProtocolException(
                status,
                "card rejected $step with SW=" + String.format("%04X", status),
            )
        }
    }

    private fun crcHex(value: Int): String = String.format(Locale.US, "%08X", value)

    private fun crcHex(bytes: ByteArray): String = crcHex(Protocol.crc32(bytes))

    private fun elapsedMs(startedNs: Long): String =
        String.format(Locale.US, "%.1f", (System.nanoTime() - startedNs) / 1_000_000.0)

    private companion object {
        const val TAG = "NFC-R"
    }
}
