package io.github.youzixstar.tietie.protocol;

import java.util.zip.CRC32;

/**
 * Wire-level constants and helpers for TieTie Link v1.
 *
 * <p>Two Android phones exchange one payload each over a single NFC tap:
 * the reader runs {@link Initiator}, the card runs {@link CardSession} behind
 * a {@code HostApduService}. See {@code docs/protocol.md} for the full spec.
 */
public final class Protocol {

    private Protocol() {
    }

    /** ISO-DEP application identifier: {@code F0} followed by ASCII "TIETIE". */
    public static final byte[] AID = {
            (byte) 0xF0, 0x54, 0x49, 0x45, 0x54, 0x49, 0x45
    };

    /** Bytes per DATA/PULL chunk. Small enough for a short APDU. */
    public static final int CHUNK_SIZE = 240;

    /** Largest payload either side may send. */
    public static final int MAX_PAYLOAD = 65535;

    /** Proprietary CLA used by every command except SELECT. */
    public static final int CLA_PROPRIETARY = 0x80;

    public static final int INS_BEGIN = 0x10;
    public static final int INS_DATA = 0x11;
    public static final int INS_END = 0x12;
    public static final int INS_PULL = 0x13;
    public static final int INS_BYE = 0x14;

    public static final int SW_OK = 0x9000;
    public static final int SW_GENERIC = 0x6F00;
    public static final int SW_BAD_STATE = 0x6F01;
    public static final int SW_BAD_SEQUENCE = 0x6F02;
    public static final int SW_BAD_LENGTH = 0x6F03;
    public static final int SW_BAD_CRC = 0x6F04;
    public static final int SW_TOO_LARGE = 0x6F05;
    public static final int SW_UNSUPPORTED = 0x6F06;

    /** CRC32 (IEEE 802.3) over the whole payload; the empty payload has CRC 0. */
    public static int crc32(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data, 0, data.length);
        return (int) crc.getValue();
    }

    /** Number of {@link #CHUNK_SIZE}-byte chunks needed for a payload. */
    public static int chunkCount(int payloadLength) {
        if (payloadLength < 0) {
            throw new IllegalArgumentException("payload length is negative: " + payloadLength);
        }
        return (payloadLength + CHUNK_SIZE - 1) / CHUNK_SIZE;
    }

    /** A two-byte status word. */
    public static byte[] statusWord(int sw) {
        return new byte[]{(byte) ((sw >>> 8) & 0xFF), (byte) (sw & 0xFF)};
    }

    /** Writes the low 32 bits of {@code value} as big-endian bytes. */
    public static void putUInt32(byte[] buffer, int offset, long value) {
        buffer[offset] = (byte) ((value >>> 24) & 0xFF);
        buffer[offset + 1] = (byte) ((value >>> 16) & 0xFF);
        buffer[offset + 2] = (byte) ((value >>> 8) & 0xFF);
        buffer[offset + 3] = (byte) (value & 0xFF);
    }

    /** Reads four big-endian bytes as an unsigned 32-bit value. */
    public static long getUInt32(byte[] buffer, int offset) {
        return ((long) (buffer[offset] & 0xFF) << 24)
                | ((long) (buffer[offset + 1] & 0xFF) << 16)
                | ((long) (buffer[offset + 2] & 0xFF) << 8)
                | (long) (buffer[offset + 3] & 0xFF);
    }
}
