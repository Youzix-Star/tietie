package org.audiofax.core;

import java.util.zip.CRC32;

/** 24-byte message header, protected by a shortened RS(40,24) code on air. */
public final class FrameHeader {
    public static final int SIZE = 24;

    public int version = 1;
    public int profileId;
    public int msgId;
    public int width;
    public int height;
    public int flags;          // bit0: colour image, bit1: grayscale source
    public int batchTotal;
    public int batchIndex;
    public int payloadLen;
    public long payloadCrc;
    public int blocks;

    public boolean isColor() {
        return (flags & 1) != 0;
    }

    public byte[] toBytes() {
        byte[] b = new byte[SIZE];
        b[0] = (byte) version;
        b[1] = (byte) profileId;
        putShort(b, 2, msgId);
        putShort(b, 4, width);
        putShort(b, 6, height);
        b[8] = (byte) flags;
        b[9] = (byte) batchTotal;
        putShort(b, 10, batchIndex);
        putInt(b, 12, payloadLen);
        putInt(b, 16, (int) payloadCrc);
        putShort(b, 20, blocks);
        putShort(b, 22, crc16(b, 0, 22));
        return b;
    }

    public static FrameHeader fromBytes(byte[] b) {
        if (b == null || b.length < SIZE) return null;
        if (crc16(b, 0, 22) != ((b[22] & 0xFF) | ((b[23] & 0xFF) << 8))) return null;
        FrameHeader h = new FrameHeader();
        h.version = b[0] & 0xFF;
        if (h.version != 1) return null;
        h.profileId = b[1] & 0xFF;
        h.msgId = getShort(b, 2);
        h.width = getShort(b, 4);
        h.height = getShort(b, 6);
        h.flags = b[8] & 0xFF;
        h.batchTotal = b[9] & 0xFF;
        h.batchIndex = getShort(b, 10);
        h.payloadLen = getInt(b, 12);
        h.payloadCrc = getInt(b, 16) & 0xFFFFFFFFL;
        h.blocks = getShort(b, 20);
        if (h.profileId < 0 || h.profileId >= Profiles.ALL.length) return null;
        if (h.width <= 0 || h.height <= 0 || h.width > 8000 || h.height > 8000) return null;
        if (h.payloadLen <= 0 || h.payloadLen > 40 * 1024 * 1024) return null;
        if (h.blocks <= 0 || h.blocks > 200000) return null;
        return h;
    }

    public static long crc32(byte[] data, int len) {
        CRC32 c = new CRC32();
        c.update(data, 0, len);
        return c.getValue();
    }

    public static int crc16(byte[] data, int off, int len) {
        int crc = 0xFFFF;
        for (int i = 0; i < len; i++) {
            crc ^= (data[off + i] & 0xFF) << 8;
            for (int b = 0; b < 8; b++) {
                if ((crc & 0x8000) != 0) crc = ((crc << 1) ^ 0x1021) & 0xFFFF;
                else crc = (crc << 1) & 0xFFFF;
            }
        }
        return crc & 0xFFFF;
    }

    private static void putShort(byte[] b, int o, int v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >> 8);
    }

    private static void putInt(byte[] b, int o, int v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >> 8);
        b[o + 2] = (byte) (v >> 16);
        b[o + 3] = (byte) (v >> 24);
    }

    private static int getShort(byte[] b, int o) {
        return (short) ((b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8));
    }

    private static int getInt(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
    }
}
