package io.github.youzixstar.tietie.protocol;

import java.util.Arrays;

/**
 * Encoding and decoding of the short APDUs used by TieTie Link v1.
 *
 * <p>Command shape: {@code CLA INS P1 P2 Lc [data]}. Response shape:
 * {@code [data] SW1 SW2}. The command data is at most 255 bytes; DATA and PULL
 * keep it to {@link Protocol#CHUNK_SIZE}.
 */
public final class Apdus {

    private Apdus() {
    }

    public static final int SELECT_CLA = 0x00;
    public static final int SELECT_INS = 0xA4;
    public static final int SELECT_P1 = 0x04;
    public static final int SELECT_P2 = 0x00;

    /** Standard SELECT by AID, without an Le byte. */
    public static byte[] selectAid(byte[] aid) {
        if (aid == null || aid.length == 0 || aid.length > 255) {
            throw new IllegalArgumentException("AID must be 1..255 bytes");
        }
        byte[] out = new byte[5 + aid.length];
        out[0] = (byte) SELECT_CLA;
        out[1] = (byte) SELECT_INS;
        out[2] = (byte) SELECT_P1;
        out[3] = (byte) SELECT_P2;
        out[4] = (byte) aid.length;
        System.arraycopy(aid, 0, out, 5, aid.length);
        return out;
    }

    /** Builds a proprietary command; always includes Lc (0 for no data). */
    public static byte[] command(int ins, int p1, int p2, byte[] data) {
        int length = data == null ? 0 : data.length;
        if (length > 255) {
            throw new IllegalArgumentException("short APDU data is limited to 255 bytes");
        }
        byte[] out = new byte[5 + length];
        out[0] = (byte) Protocol.CLA_PROPRIETARY;
        out[1] = (byte) ins;
        out[2] = (byte) p1;
        out[3] = (byte) p2;
        out[4] = (byte) length;
        if (length > 0) {
            System.arraycopy(data, 0, out, 5, length);
        }
        return out;
    }

    /** Builds a command whose P1P2 carry a 16-bit big-endian sequence number. */
    public static byte[] commandWithSequence(int ins, int sequence, byte[] data) {
        if (sequence < 0 || sequence > 0xFFFF) {
            throw new IllegalArgumentException("sequence out of range: " + sequence);
        }
        return command(ins, (sequence >>> 8) & 0xFF, sequence & 0xFF, data);
    }

    /** Parses a command APDU (4-byte header without Lc is also accepted). */
    public static ParsedCommand parse(byte[] commandApdu) {
        if (commandApdu == null) {
            throw new IllegalArgumentException("APDU is null");
        }
        if (commandApdu.length < 4) {
            throw new IllegalArgumentException("APDU header is incomplete");
        }
        int cla = commandApdu[0] & 0xFF;
        int ins = commandApdu[1] & 0xFF;
        int p1 = commandApdu[2] & 0xFF;
        int p2 = commandApdu[3] & 0xFF;

        byte[] data = new byte[0];
        if (commandApdu.length >= 5) {
            int lc = commandApdu[4] & 0xFF;
            if (commandApdu.length < 5 + lc) {
                throw new IllegalArgumentException("APDU data is truncated");
            }
            data = Arrays.copyOfRange(commandApdu, 5, 5 + lc);
        }
        return new ParsedCommand(cla, ins, p1, p2, data);
    }

    /** Status word of a response ({@code data + SW1 SW2}). */
    public static int sw(byte[] response) {
        if (response == null || response.length < 2) {
            throw new IllegalArgumentException("response is incomplete");
        }
        return ((response[response.length - 2] & 0xFF) << 8)
                | (response[response.length - 1] & 0xFF);
    }

    /** Response data without its trailing status word. */
    public static byte[] data(byte[] response) {
        if (response == null || response.length < 2) {
            throw new IllegalArgumentException("response is incomplete");
        }
        return Arrays.copyOf(response, response.length - 2);
    }

    /** Appends a trailing status word to response data. */
    public static byte[] withSw(byte[] data, int sw) {
        int length = data == null ? 0 : data.length;
        byte[] out = new byte[length + 2];
        if (length > 0) {
            System.arraycopy(data, 0, out, 0, length);
        }
        out[length] = (byte) ((sw >>> 8) & 0xFF);
        out[length + 1] = (byte) (sw & 0xFF);
        return out;
    }

    /** Decoded command header and data. */
    public static final class ParsedCommand {
        public final int cla;
        public final int ins;
        public final int p1;
        public final int p2;
        public final byte[] data;

        private ParsedCommand(int cla, int ins, int p1, int p2, byte[] data) {
            this.cla = cla;
            this.ins = ins;
            this.p1 = p1;
            this.p2 = p2;
            this.data = data;
        }
    }
}
