package org.audiofax.core;

import org.audiofax.core.Profiles.Profile;

/** Builds a complete OFDM frame (preamble + protected header + RS-coded, interleaved payload). */
public final class TxModem {
    private static final Fft FFT = Fft.of(Protocol.N);

    private static final int LOG_SYMBOLS = Protocol.SYNC_SYMS
            + Protocol.HEADER_COPIES * Protocol.HEADER_SYMS_PER_COPY;

    private TxModem() {
    }

    public static int totalSymbols(int payloadBytes, Profile p) {
        int blocks = (payloadBytes + p.k - 1) / p.k;
        return LOG_SYMBOLS + (blocks * 255 + p.bytesPerSymbol - 1) / p.bytesPerSymbol;
    }

    public static double[] buildFrame(byte[] payload, Profile p, FrameHeader hdr) {
        int k = p.k;
        int blocks = (payload.length + k - 1) / k;
        int bps = p.bytesPerSymbol;
        byte[] codewords = new byte[blocks * 255];
        byte[] block = new byte[k];
        for (int b = 0; b < blocks; b++) {
            System.arraycopy(payload, b * k, block, 0, Math.min(k, payload.length - b * k));
            pad(block, Math.min(k, payload.length - b * k), k, 0x1234 + b * 7919 + hdr.msgId);
            byte[] cw = ReedSolomon.encode(block, 255, k);
            System.arraycopy(cw, 0, codewords, b * 255, 255);
        }
        int total = blocks * 255;
        int nSym = (total + bps - 1) / bps;
        byte[] inter = new byte[nSym * bps];
        pad(inter, 0, inter.length, 0x55AA + hdr.msgId);
        // Interleave only inside small stripes that end on OFDM symbol boundaries.
        // The receiver can therefore decode and display the image progressively.
        int sb = p.stripeBlocks;
        int outPos = 0;
        for (int b0 = 0; b0 < blocks; b0 += sb) {
            int cnt = Math.min(sb, blocks - b0);
            int cntBytes = cnt * 255;
            for (int j = 0; j < cntBytes; j++) {
                inter[outPos + j] = codewords[(b0 + (j % cnt)) * 255 + (j / cnt)];
            }
            outPos += cntBytes;
        }

        byte[] headerCode = ReedSolomon.encode(hdr.toBytes(), Protocol.HEADER_CODE, Protocol.HEADER_DATA);
        byte[] headerBlock = new byte[Protocol.HEADER_BYTES_PER_SYM * Protocol.HEADER_SYMS_PER_COPY];
        pad(headerBlock, 0, headerBlock.length, 0x0BADF00D + hdr.msgId);
        System.arraycopy(headerCode, 0, headerBlock, 0, headerCode.length);

        int size = Protocol.LEAD_SAMPLES + (LOG_SYMBOLS + nSym) * Protocol.SYM + Protocol.TAIL_SAMPLES;
        double[] out = new double[size];
        int pos = Protocol.LEAD_SAMPLES;
        for (int s = 0; s < Protocol.SYNC_SYMS; s++) {
            System.arraycopy(SyncSequences.wave(s), 0, out, pos, Protocol.SYM);
            pos += Protocol.SYM;
        }
        for (int c = 0; c < Protocol.HEADER_COPIES; c++) {
            for (int s = 0; s < Protocol.HEADER_SYMS_PER_COPY; s++) {
                writeSymbol(out, pos, headerBlock, s * Protocol.HEADER_BYTES_PER_SYM, 2);
                pos += Protocol.SYM;
            }
        }
        for (int s = 0; s < nSym; s++) {
            writeSymbol(out, pos, inter, s * bps, p.bits);
            pos += Protocol.SYM;
        }

        double max = 1e-9;
        for (double v : out) max = Math.max(max, Math.abs(v));
        double gain = 0.85 / max;
        for (int i = 0; i < out.length; i++) out[i] *= gain;
        return out;
    }

    static void pad(byte[] dst, int from, int to, int seed) {
        int st = seed;
        for (int i = from; i < to; i++) {
            st = st * 1103515245 + 12345;
            dst[i] = (byte) (st >>> 24);
        }
    }

    /** Writes one 1024+CP OFDM symbol carrying bytes[off..off+NDATA*bits/8). */
    static void writeSymbol(double[] out, int pos, byte[] bytes, int off, int bitsPerCarrier) {
        double[] re = new double[Protocol.N];
        double[] im = new double[Protocol.N];
        for (int i = 0; i < Protocol.NPILOT; i++) {
            int bin = Protocol.PILOT_BINS[i];
            double s = Protocol.PILOT_SIGNS[i];
            re[bin] = s;
            re[Protocol.N - bin] = s;
        }
        int bit = 0;
        for (int d = 0; d < Protocol.NDATA; d++) {
            int bin = Protocol.DATA_BINS[d];
            double vi;
            double vq;
            if (bitsPerCarrier == 2) {
                int b0 = bit(bytes, off, bit++);
                int b1 = bit(bytes, off, bit++);
                vi = b0 == 0 ? Qam.QPSK : -Qam.QPSK;
                vq = b1 == 0 ? Qam.QPSK : -Qam.QPSK;
            } else if (bitsPerCarrier == 4) {
                int g = (bit(bytes, off, bit++) << 1) | bit(bytes, off, bit++);
                vi = Qam.i16(g);
                g = (bit(bytes, off, bit++) << 1) | bit(bytes, off, bit++);
                vq = Qam.i16(g);
            } else {
                int g = (bit(bytes, off, bit++) << 2) | (bit(bytes, off, bit++) << 1) | bit(bytes, off, bit++);
                vi = Qam.i64(g);
                g = (bit(bytes, off, bit++) << 2) | (bit(bytes, off, bit++) << 1) | bit(bytes, off, bit++);
                vq = Qam.i64(g);
            }
            re[bin] = vi;
            im[bin] = vq;
            re[Protocol.N - bin] = vi;
            im[Protocol.N - bin] = -vq;
        }
        FFT.inverse(re, im);
        for (int t = 0; t < Protocol.CP; t++) out[pos + t] = re[Protocol.N - Protocol.CP + t];
        for (int t = 0; t < Protocol.N; t++) out[pos + Protocol.CP + t] = re[t];
    }

    private static int bit(byte[] b, int off, int index) {
        return (b[off + (index >> 3)] >> (7 - (index & 7))) & 1;
    }
}
