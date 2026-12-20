package org.audiofax.core;

import org.audiofax.core.Profiles.Profile;

import java.util.Arrays;

/**
 * Incremental payload decoder. It consumes whole OFDM symbols as they arrive, RS-decodes
 * one interleave stripe at a time and exposes the clean JPEG prefix for progressive display.
 */
public final class PayloadCursor {
    private final FrameHeader header;
    private final Profile profile;
    private final int start;
    private final int end;
    private final int blocks;
    private final int k;
    private final int bps;
    private final int nSym;
    private final int sb;
    private final int headerCopies;
    private final double[] hRe;
    private final double[] hIm;
    private final RxDemod.PhaseState ps;
    private final byte[] symBytes;
    private final byte[] payload;
    private final double[] snr = new double[1];

    private int nextSym;
    private int nextStripe;
    private int doneBlocks;
    private int cleanBlocks;
    private int corrected;
    private int failed;

    PayloadCursor(RxDemod.Acquired a) {
        this.header = a.header;
        this.profile = a.profile;
        this.start = a.start;
        this.headerCopies = a.headerCopies;
        this.hRe = a.hRe;
        this.hIm = a.hIm;
        this.ps = a.ps;
        this.blocks = header.blocks;
        this.k = profile.k;
        this.bps = profile.bytesPerSymbol;
        this.nSym = (blocks * 255 + bps - 1) / bps;
        this.sb = profile.stripeBlocks;
        this.end = start + (RxDemod.LOG_SYMBOLS + nSym) * Protocol.SYM;
        this.symBytes = new byte[nSym * bps];
        this.payload = new byte[blocks * k];
    }

    public FrameHeader header() {
        return header;
    }

    public Profile profile() {
        return profile;
    }

    public int start() {
        return start;
    }

    public int requiredEnd() {
        return end;
    }

    public int totalBytes() {
        return header.payloadLen;
    }

    /** Bytes that can actually be displayed (all preceding RS blocks decoded cleanly). */
    public int imageBytes() {
        return Math.min(cleanBlocks * k, header.payloadLen);
    }

    /** Bytes received and RS-decoded, regardless of failures. */
    public int decodedBytes() {
        return Math.min(doneBlocks * k, header.payloadLen);
    }

    public boolean complete() {
        return doneBlocks >= blocks;
    }

    public double snrDb() {
        return ps.snrDb();
    }

    public double progress() {
        return blocks == 0 ? 0 : doneBlocks / (double) blocks;
    }

    public byte[] payloadPrefix() {
        return Arrays.copyOf(payload, imageBytes());
    }

    /**
     * Decodes every symbol/stripe fully contained in x[0..availableEnd).
     * Returns true when new symbols or stripes were processed.
     */
    public synchronized boolean decodeAvailable(double[] x, int availableEnd) {
        boolean changed = false;
        int avail = (availableEnd - (start + RxDemod.LOG_SYMBOLS * Protocol.SYM)) / Protocol.SYM;
        if (avail < 0) avail = 0;
        if (avail > nSym) avail = nSym;
        while (nextSym < avail) {
            int base = start + (RxDemod.LOG_SYMBOLS + nextSym) * Protocol.SYM;
            RxDemod.decodeSymbol(x, base, profile.bits, ps, hRe, hIm, symBytes, nextSym * bps, snr);
            nextSym++;
            changed = true;
        }
        while (nextStripe * sb < blocks) {
            int b0 = nextStripe * sb;
            int cnt = Math.min(sb, blocks - b0);
            int firstSym = (b0 * 255) / bps;
            int stripeSyms = (cnt * 255 + bps - 1) / bps;
            if (nextSym < firstSym + stripeSyms) break;
            decodeStripe(b0, cnt, firstSym);
            nextStripe++;
            changed = true;
        }
        return changed;
    }

    private void decodeStripe(int b0, int cnt, int firstSym) {
        byte[] coded = new byte[cnt * 255];
        int off = firstSym * bps;
        for (int j = 0; j < cnt * 255; j++) {
            coded[(j % cnt) * 255 + (j / cnt)] = symBytes[off + j];
        }
        byte[] block = new byte[255];
        for (int i = 0; i < cnt; i++) {
            System.arraycopy(coded, i * 255, block, 0, 255);
            int c = ReedSolomon.decode(block, 255, k);
            if (c < 0) {
                failed++;
            } else {
                corrected += c;
                if (cleanBlocks == b0 + i) cleanBlocks = b0 + i + 1;
            }
            System.arraycopy(block, 0, payload, (b0 + i) * k, k);
        }
        doneBlocks = b0 + cnt;
    }

    public synchronized RxDemod.Result result() {
        RxDemod.Result r = new RxDemod.Result();
        r.detected = true;
        r.headerOk = true;
        r.start = start;
        r.end = end;
        r.requiredEnd = end;
        r.header = header;
        r.profile = profile;
        r.headerCopies = headerCopies;
        r.totalBlocks = blocks;
        r.failedBlocks = failed;
        r.corrected = corrected;
        r.snrDb = ps.snrDb();
        r.complete = complete();
        if (r.complete) {
            r.payload = Arrays.copyOf(payload, header.payloadLen);
            long crc = FrameHeader.crc32(r.payload, header.payloadLen);
            r.crcOk = (crc == header.payloadCrc) && failed == 0;
            r.status = r.crcOk ? ("CRC 校验通过 · 纠错 " + corrected + " 字节")
                    : ("CRC 校验失败 · " + failed + "/" + blocks + " 个纠错块不可恢复");
        } else {
            r.payload = payloadPrefix();
            r.crcOk = false;
            r.status = "接收中… 已解码 " + imageBytes() + "/" + header.payloadLen + " 字节";
        }
        return r;
    }
}
