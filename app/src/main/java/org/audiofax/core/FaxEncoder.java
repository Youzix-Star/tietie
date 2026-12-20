package org.audiofax.core;

import org.audiofax.core.Profiles.Profile;

/** Turns JPEG bytes + image metadata into a complete transmit waveform. */
public final class FaxEncoder {
    public static final class Frame {
        public final double[] samples;
        public final FrameHeader header;
        public final Profile profile;

        Frame(double[] samples, FrameHeader header, Profile profile) {
            this.samples = samples;
            this.header = header;
            this.profile = profile;
        }

        public int durationMs() {
            return (int) (samples.length * 1000L / Protocol.FS);
        }
    }

    private FaxEncoder() {
    }

    public static Frame encode(byte[] jpeg, int width, int height, boolean color, boolean grayscaleMode,
                               Profile p, int msgId, int batchIndex, int batchTotal) {
        FrameHeader h = new FrameHeader();
        h.profileId = p.id;
        h.msgId = msgId & 0x7FFF;
        h.width = Math.min(width, 8000);
        h.height = Math.min(height, 8000);
        h.flags = (color ? 1 : 0) | (grayscaleMode ? 2 : 0);
        h.batchTotal = batchTotal & 0xFF;
        h.batchIndex = batchIndex & 0x7FFF;
        h.payloadLen = jpeg.length;
        h.payloadCrc = FrameHeader.crc32(jpeg, jpeg.length);
        h.blocks = (jpeg.length + p.k - 1) / p.k;
        double[] s = TxModem.buildFrame(jpeg, p, h);
        return new Frame(s, h, p);
    }

    public static long estimateMillis(int jpegBytes, Profile p) {
        int blocks = (jpegBytes + p.k - 1) / p.k;
        int nSym = (blocks * 255 + p.bytesPerSymbol - 1) / p.bytesPerSymbol;
        return (Protocol.LEAD_SAMPLES + (RxDemod.LOG_SYMBOLS + nSym) * Protocol.SYM + Protocol.TAIL_SAMPLES)
                * 1000L / Protocol.FS;
    }
}
