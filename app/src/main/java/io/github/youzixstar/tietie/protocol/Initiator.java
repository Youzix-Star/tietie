package io.github.youzixstar.tietie.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;

/**
 * Reader side of TieTie Link v1.
 *
 * <p>{@link #exchange(byte[])} drives one complete tap: SELECT, BEGIN, DATA*,
 * END, PULL*, BYE. It pushes the local payload to the card and returns the
 * card's payload after verifying both length and CRC32. It blocks on NFC I/O,
 * so callers must run it off the main thread.
 */
public final class Initiator {

    /** Sends one command APDU and returns the response ({@code data + SW}). */
    public interface Transport {
        byte[] transceive(byte[] commandApdu) throws IOException;
    }

    private final Transport transport;

    public Initiator(Transport transport) {
        if (transport == null) {
            throw new IllegalArgumentException("transport is null");
        }
        this.transport = transport;
    }

    /**
     * Performs one bidirectional exchange.
     *
     * @param outgoingPayload local payload, 0..{@link Protocol#MAX_PAYLOAD} bytes
     * @return the card's payload
     * @throws ProtocolException if the peer rejects a step or its payload fails
     *                           verification
     * @throws IOException       if the NFC link breaks
     */
    public byte[] exchange(byte[] outgoingPayload) throws IOException {
        if (outgoingPayload == null) {
            throw new IllegalArgumentException("outgoing payload is null");
        }
        if (outgoingPayload.length > Protocol.MAX_PAYLOAD) {
            throw new ProtocolException(Protocol.SW_TOO_LARGE,
                    "outgoing payload is " + outgoingPayload.length + " bytes; max is "
                            + Protocol.MAX_PAYLOAD);
        }

        // Start a fresh card session and make sure the peer speaks our protocol.
        byte[] response = transceive(Apdus.selectAid(Protocol.AID));
        requireStatus(response, "SELECT");

        // Announce our payload and learn the card's length and CRC.
        byte[] begin = new byte[8];
        Protocol.putUInt32(begin, 0, outgoingPayload.length);
        Protocol.putUInt32(begin, 4, Protocol.crc32(outgoingPayload) & 0xFFFFFFFFL);
        response = transceive(Apdus.command(Protocol.INS_BEGIN, 0, 0, begin));
        requireStatus(response, "BEGIN");
        byte[] metadata = Apdus.data(response);
        if (metadata.length != 8) {
            throw new ProtocolException(Protocol.SW_BAD_LENGTH,
                    "BEGIN response must carry 8 bytes, got " + metadata.length);
        }
        long remoteLengthLong = Protocol.getUInt32(metadata, 0);
        if (remoteLengthLong > Protocol.MAX_PAYLOAD) {
            throw new ProtocolException(Protocol.SW_TOO_LARGE,
                    "card payload is " + remoteLengthLong + " bytes; max is "
                            + Protocol.MAX_PAYLOAD);
        }
        int remoteLength = (int) remoteLengthLong;
        int remoteCrc = (int) Protocol.getUInt32(metadata, 4);

        // Push our payload to the card, one chunk per DATA command.
        int chunks = Protocol.chunkCount(outgoingPayload.length);
        for (int sequence = 0; sequence < chunks; sequence++) {
            int offset = sequence * Protocol.CHUNK_SIZE;
            int length = Math.min(Protocol.CHUNK_SIZE, outgoingPayload.length - offset);
            byte[] chunk = Arrays.copyOfRange(outgoingPayload, offset, offset + length);
            response = transceive(
                    Apdus.commandWithSequence(Protocol.INS_DATA, sequence, chunk));
            requireStatus(response, "DATA seq=" + sequence);
        }

        // END: the card verifies and commits our payload.
        response = transceive(Apdus.command(Protocol.INS_END, 0, 0, null));
        requireStatus(response, "END");

        // Pull the card's payload chunk by chunk.
        ByteArrayOutputStream incoming = new ByteArrayOutputStream(remoteLength);
        int remoteChunks = Protocol.chunkCount(remoteLength);
        for (int sequence = 0; sequence < remoteChunks; sequence++) {
            response = transceive(
                    Apdus.commandWithSequence(Protocol.INS_PULL, sequence, null));
            requireStatus(response, "PULL seq=" + sequence);
            byte[] chunk = Apdus.data(response);
            int expected = Math.min(Protocol.CHUNK_SIZE,
                    remoteLength - sequence * Protocol.CHUNK_SIZE);
            if (chunk.length != expected) {
                throw new ProtocolException(Protocol.SW_BAD_LENGTH,
                        "PULL seq=" + sequence + " returned " + chunk.length
                                + " bytes; expected " + expected);
            }
            incoming.write(chunk, 0, chunk.length);
        }
        byte[] remotePayload = incoming.toByteArray();
        if (remotePayload.length != remoteLength
                || Protocol.crc32(remotePayload) != remoteCrc) {
            throw new ProtocolException(Protocol.SW_BAD_CRC,
                    "card payload failed length/CRC verification");
        }

        // BYE: let the card mark its payload as delivered.
        response = transceive(Apdus.command(Protocol.INS_BYE, 0, 0, null));
        requireStatus(response, "BYE");

        return remotePayload;
    }

    private byte[] transceive(byte[] commandApdu) throws IOException {
        byte[] response = transport.transceive(commandApdu);
        if (response == null) {
            throw new IOException("NFC transport returned a null response");
        }
        if (response.length < 2) {
            throw new IOException("NFC response is shorter than a status word");
        }
        return response;
    }

    private static void requireStatus(byte[] response, String step) throws ProtocolException {
        int status = Apdus.sw(response);
        if (status != Protocol.SW_OK) {
            throw new ProtocolException(status,
                    "card rejected " + step + " with SW=" + String.format("%04X", status));
        }
    }
}
