package org.audiofax.core;

import org.audiofax.core.Profiles.Profile;

import java.util.Arrays;

/** Preamble acquisition, channel estimation, header decoding and payload demodulation. */
public final class RxDemod {
    public static final int LOG_SYMBOLS = Protocol.SYNC_SYMS
            + Protocol.HEADER_COPIES * Protocol.HEADER_SYMS_PER_COPY;

    public static final class Result {
        public boolean detected;
        public boolean headerOk;
        public boolean complete;
        public boolean crcOk;
        public int start;
        public int end;
        public int requiredEnd;
        public FrameHeader header;
        public Profile profile;
        public byte[] payload;
        public int corrected;
        public int failedBlocks;
        public int totalBlocks;
        public int headerCopies;
        public double snrDb;
        public double metric;
        public String status = "";
    }

    private static final Fft FFT = Fft.of(Protocol.N);
    private static final double KC = (Protocol.BIN_LO + Protocol.BIN_HI) / 2.0;
    public static boolean DEBUG = false;

    private final SyncDetector detector = new SyncDetector();

    public Result scan(double[] x, int from, int to, Profile forced) {
        SyncDetector.Hit hit = detector.detect(x, from, to);
        if (hit == null) return null;
        return decodeAt(x, hit.pos, hit.metric, forced);
    }

    public Result decodeAt(double[] x, int syncPos, double metric, Profile forced) {
        PayloadCursor cursor = openPayload(x, syncPos, forced);
        if (cursor == null) {
            Result res = new Result();
            res.detected = true;
            res.metric = metric;
            res.start = syncPos;
            res.headerOk = false;
            res.status = "同步成功，报头校验失败";
            return res;
        }
        cursor.decodeAvailable(x, x.length);
        Result res = cursor.result();
        res.metric = metric;
        return res;
    }

    /** Preamble/header acquisition shared by the offline and progressive decoders. */
    public static final class Acquired {
        public int start;
        public FrameHeader header;
        public Profile profile;
        public int headerCopies;
        public double snrDb;
        double[] hRe;
        double[] hIm;
        PhaseState ps;
    }

    public SyncDetector.Hit detect(double[] x, int from, int to) {
        return detector.detect(x, from, to);
    }

    public Acquired acquire(double[] x, int syncPos, Profile forced) {
        Acquired a = new Acquired();
        a.start = syncPos;
        if (syncPos < 0 || syncPos + Protocol.SYNC_SAMPLES > x.length) return a;
        int start = refine(x, syncPos);
        a.start = start;
        int[] deltas = {0, -24, 24, -48, 48, -72, 72};
        for (int d : deltas) {
            int st = start + d;
            if (st < 0 || st + LOG_SYMBOLS * Protocol.SYM > x.length) continue;
            double[][] h = estimateChannel(x, st);
            PhaseState p = new PhaseState();
            HeaderDec hd = decodeHeader(x, st, h[0], h[1], p, forced);
            if (hd.header != null) {
                a.start = st;
                a.header = hd.header;
                a.profile = Profiles.byId(hd.header.profileId);
                a.headerCopies = hd.copies;
                a.hRe = h[0];
                a.hIm = h[1];
                a.ps = p;
                a.snrDb = p.snrDb();
                return a;
            }
        }
        return a;
    }

    public PayloadCursor openPayload(double[] x, int syncPos, Profile forced) {
        Acquired a = acquire(x, syncPos, forced);
        if (a.header == null) return null;
        return new PayloadCursor(a);
    }

    /** CP-based timing refinement around the matched-filter peak. */
    private int refine(double[] x, int pos) {
        int bestD = 0;
        double best = -1e9;
        int len = x.length;
        for (int d = -150; d <= 150; d++) {
            int base = pos + d;
            if (base < 0 || base + Protocol.SYNC_SAMPLES > len) continue;
            double m = 0;
            for (int s = 0; s < Protocol.SYNC_SYMS; s++) {
                int b = base + s * Protocol.SYM;
                double corr = 0, ea = 0, eb = 0;
                for (int t = 0; t < Protocol.CP; t++) {
                    double v1 = x[b + t];
                    double v2 = x[b + Protocol.N + t];
                    corr += v1 * v2;
                    ea += v1 * v1;
                    eb += v2 * v2;
                }
                if (ea > 1e-9 && eb > 1e-9) m += corr / Math.sqrt(ea * eb);
            }
            if (m > best) {
                best = m;
                bestD = d;
            }
        }
        return pos + bestD;
    }

    private double[][] estimateChannel(double[] x, int start) {
        double[] hRe = new double[Protocol.N];
        double[] hIm = new double[Protocol.N];
        double[] re = new double[Protocol.N];
        double[] im = new double[Protocol.N];
        for (int s = 0; s < Protocol.SYNC_SYMS; s++) {
            Arrays.fill(re, 0);
            Arrays.fill(im, 0);
            int base = start + s * Protocol.SYM + Protocol.CP;
            for (int t = 0; t < Protocol.N; t++) re[t] = x[base + t];
            FFT.forward(re, im);
            for (int c = 0; c < Protocol.NCAR; c++) {
                int bin = Protocol.BIN_LO + c;
                double xr = SyncSequences.xre(s, bin);
                double xi = SyncSequences.xim(s, bin);
                // H = Y * conj(X) / |X|^2, |X| = 1
                hRe[bin] += re[bin] * xr + im[bin] * xi;
                hIm[bin] += im[bin] * xr - re[bin] * xi;
            }
        }
        double inv = 1.0 / Protocol.SYNC_SYMS;
        for (int c = 0; c < Protocol.NCAR; c++) {
            int bin = Protocol.BIN_LO + c;
            hRe[bin] *= inv;
            hIm[bin] *= inv;
        }
        return new double[][]{hRe, hIm};
    }

    private static final class HeaderDec {
        FrameHeader header;
        int copies;
    }

    private HeaderDec decodeHeader(double[] x, int start, double[] hRe, double[] hIm, PhaseState ps,
                                   Profile forced) {
        HeaderDec out = new HeaderDec();
        byte[] decoded = new byte[Protocol.HEADER_BYTES_PER_SYM * Protocol.HEADER_SYMS_PER_COPY];
        FrameHeader chosen = null;
        int validCount = 0;
        double[] snr = new double[1];
        for (int c = 0; c < Protocol.HEADER_COPIES; c++) {
            Arrays.fill(decoded, (byte) 0);
            for (int s = 0; s < Protocol.HEADER_SYMS_PER_COPY; s++) {
                int base = start + (Protocol.SYNC_SYMS + c * Protocol.HEADER_SYMS_PER_COPY + s) * Protocol.SYM;
                decodeSymbol(x, base, 2, ps, hRe, hIm, decoded, s * Protocol.HEADER_BYTES_PER_SYM, snr);
            }
            byte[] cw = Arrays.copyOf(decoded, Protocol.HEADER_CODE);
            int corr = ReedSolomon.decode(cw, Protocol.HEADER_CODE, Protocol.HEADER_DATA);
            if (DEBUG) {
                StringBuilder sb = new StringBuilder("hdr copy " + c + " rs=" + corr + " raw:");
                for (int i = 0; i < 6; i++) sb.append(' ').append(decoded[i] & 0xFF);
                System.out.println(sb);
            }
            if (corr < 0) continue;
            FrameHeader h = FrameHeader.fromBytes(cw);
            if (DEBUG) System.out.println("  parsed=" + (h == null ? "null" : ("prof=" + h.profileId + " len=" + h.payloadLen + " blocks=" + h.blocks)));
            if (h == null) continue;
            Profile pp = Profiles.byId(h.profileId);
            if (h.blocks != (h.payloadLen + pp.k - 1) / pp.k) continue;
            if (forced != null && h.profileId != forced.id) continue;
            validCount++;
            if (chosen == null) chosen = h;
        }
        out.header = chosen;
        out.copies = validCount;
        return out;
    }

    static final class PhaseState {
        double a;
        double b;
        double gain = 1.0;
        double errAccum;
        int errCount;

        double snrDb() {
            if (errCount == 0) return 0;
            double mean = errAccum / errCount;
            return 10 * Math.log10(1.0 / Math.max(1e-6, mean));
        }
    }

    /**
     * FFTs one symbol, tracks residual phase/gain from pilots, and writes hard-decision bytes.
     */
    static void decodeSymbol(double[] x, int start, int bits, PhaseState ps, double[] hRe, double[] hIm,
                              byte[] out, int off, double[] snrOut) {
        double[] re = new double[Protocol.N];
        double[] im = new double[Protocol.N];
        int base = start + Protocol.CP;
        for (int t = 0; t < Protocol.N; t++) re[t] = x[base + t];
        FFT.forward(re, im);

        double sw = 0, swk = 0, swkk = 0, swo = 0, swko = 0;
        double[] ratios = new double[Protocol.NPILOT];
        int nr = 0;
        double err = 0;
        int errN = 0;
        for (int i = 0; i < Protocol.NPILOT; i++) {
            int bin = Protocol.PILOT_BINS[i];
            double hr = hRe[bin], hi = hIm[bin];
            double mag2 = hr * hr + hi * hi;
            if (mag2 < 1e-9) continue;
            double zr = (re[bin] * hr + im[bin] * hi) / mag2;
            double zi = (im[bin] * hr - re[bin] * hi) / mag2;
            if (Protocol.PILOT_SIGNS[i] < 0) {
                zr = -zr;
                zi = -zi;
            }
            double theta = Math.atan2(zi, zr);
            double kk = bin - KC;
            double pred = ps.a + ps.b * kk;
            double obs = pred + wrap(theta - pred);
            double w = mag2;
            sw += w;
            swk += w * kk;
            swkk += w * kk * kk;
            swo += w * obs;
            swko += w * kk * obs;
            ratios[nr++] = Math.sqrt((re[bin] * re[bin] + im[bin] * im[bin]) / mag2);
            double cr = Math.cos(obs), si = Math.sin(obs);
            double er = zr * cr + zi * si - 1.0;
            double ei = zi * cr - zr * si;
            err += er * er + ei * ei;
            errN++;
        }
        if (nr >= 3) {
            double det = sw * swkk - swk * swk;
            double a;
            double b;
            if (det > 1e-12) {
                a = (swo * swkk - swko * swk) / det;
                b = (sw * swko - swk * swo) / det;
            } else {
                a = swo / sw;
                b = ps.b;
            }
            if (b > 2.5) b = 2.5;
            if (b < -2.5) b = -2.5;
            ps.a = a;
            ps.b = b;
            Arrays.sort(ratios, 0, nr);
            double gEst = ratios[nr / 2];
            if (gEst > 0.2 && gEst < 5) ps.gain = 0.85 * ps.gain + 0.15 * gEst;
        }
        if (errN > 0) {
            ps.errAccum += err / errN;
            ps.errCount++;
            double mean = ps.errAccum / ps.errCount;
            snrOut[0] = 10 * Math.log10(1.0 / Math.max(1e-6, mean));
        }

        int bit = 0;
        double gain = Math.max(0.2, ps.gain);
        for (int d = 0; d < Protocol.NDATA; d++) {
            int bin = Protocol.DATA_BINS[d];
            double hr = hRe[bin], hi = hIm[bin];
            double mag2 = hr * hr + hi * hi;
            if (mag2 < 1e-9) {
                mag2 = 1e-9;
            }
            double zr = (re[bin] * hr + im[bin] * hi) / mag2;
            double zi = (im[bin] * hr - re[bin] * hi) / mag2;
            double kk = bin - KC;
            double th = ps.a + ps.b * kk;
            double cr = Math.cos(th), si = Math.sin(th);
            double vr = (zr * cr + zi * si) / gain;
            double vi = (zi * cr - zr * si) / gain;
            if (bits == 2) {
                int b0 = vr < 0 ? 1 : 0;
                int b1 = vi < 0 ? 1 : 0;
                putBits(out, off, bit, (b0 << 1) | b1, 2);
                bit += 2;
            } else if (bits == 4) {
                int g = (Qam.gray16(vr) << 2) | Qam.gray16(vi);
                putBits(out, off, bit, g, 4);
                bit += 4;
            } else {
                int g = (Qam.gray64(vr) << 3) | Qam.gray64(vi);
                putBits(out, off, bit, g, 6);
                bit += 6;
            }
        }
    }

    private static void putBits(byte[] out, int off, int bitIndex, int value, int count) {
        for (int i = 0; i < count; i++) {
            int b = (value >> (count - 1 - i)) & 1;
            int idx = bitIndex + i;
            if (b != 0) out[off + (idx >> 3)] |= (byte) (1 << (7 - (idx & 7)));
        }
    }

    private static double wrap(double v) {
        while (v > Math.PI) v -= 2 * Math.PI;
        while (v < -Math.PI) v += 2 * Math.PI;
        return v;
    }
}
