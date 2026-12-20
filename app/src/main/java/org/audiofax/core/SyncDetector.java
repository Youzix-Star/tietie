package org.audiofax.core;

/** FFT-based normalized matched-filter detector for the 3-symbol sync preamble. */
public final class SyncDetector {
    public static final int FFT_SIZE = 32768;
    public static final int MAX_CHUNK = 24000;
    private static final int TPL = Protocol.SYNC_SAMPLES;

    public static final class Hit {
        public final int pos;
        public final double metric;

        Hit(int pos, double metric) {
            this.pos = pos;
            this.metric = metric;
        }
    }

    private final Fft fft = Fft.of(FFT_SIZE);
    private final double[] tpl = SyncSequences.template();
    private final double[] tr = new double[FFT_SIZE];
    private final double[] ti = new double[FFT_SIZE];
    private final double[] xr = new double[FFT_SIZE];
    private final double[] xi = new double[FFT_SIZE];
    private final double[] cr = new double[FFT_SIZE];
    private final double[] ci = new double[FFT_SIZE];
    private final double[] energy = new double[MAX_CHUNK + 1];
    private final double tplEnergy;

    public SyncDetector() {
        for (int i = 0; i < TPL; i++) tr[i] = tpl[i];
        fft.forward(tr, ti);
        double e = 0;
        for (int i = 0; i < TPL; i++) e += tpl[i] * tpl[i];
        tplEnergy = e;
    }

    /**
     * Searches x[from..to) for the preamble. Returns null when no candidate is above threshold.
     */
    public Hit detect(double[] x, int from, int to) {
        int len = Math.min(to - from, MAX_CHUNK);
        if (len < TPL + 8) return null;
        for (int i = 0; i < FFT_SIZE; i++) {
            xr[i] = 0;
            xi[i] = 0;
        }
        System.arraycopy(x, from, xr, 0, len);
        fft.forward(xr, xi);
        for (int i = 0; i < FFT_SIZE; i++) {
            double ar = xr[i], ai = xi[i];
            double br = tr[i], bi = ti[i];
            cr[i] = ar * br + ai * bi;
            ci[i] = ai * br - ar * bi;
        }
        fft.inverse(cr, ci);

        double acc = 0;
        energy[0] = 0;
        for (int i = 0; i < len; i++) {
            double v = x[from + i];
            acc += v * v;
            energy[i + 1] = acc;
        }
        int limit = len - TPL;
        double best = 0;
        int bestPos = -1;
        for (int i = 0; i <= limit; i++) {
            double e = energy[i + TPL] - energy[i];
            if (e < 1e-9) continue;
            double pr = cr[i], pi = ci[i];
            double m = (pr * pr + pi * pi) / (e * tplEnergy);
            if (m > best) {
                best = m;
                bestPos = i;
            }
        }
        if (bestPos < 0 || best < 0.22) return null;
        return new Hit(from + bestPos, best);
    }
}
