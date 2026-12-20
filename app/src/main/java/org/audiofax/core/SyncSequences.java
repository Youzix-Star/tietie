package org.audiofax.core;

/** Known OFDM sync preamble (3 ZC-like QPSK symbols) shared by transmitter and receiver. */
public final class SyncSequences {
    private static final int[] SEEDS = {0x5A17C3, 0x3C2D91, 0x77E1A5};

    private static final double[][] WAVE = new double[3][Protocol.SYM];
    private static final double[][] XRE = new double[3][Protocol.N];
    private static final double[][] XIM = new double[3][Protocol.N];
    private static final double[] TEMPLATE = new double[3 * Protocol.SYM];

    static {
        Fft fft = Fft.of(Protocol.N);
        double[][] raw = new double[3][Protocol.SYM];
        for (int s = 0; s < 3; s++) {
            double[] re = new double[Protocol.N];
            double[] im = new double[Protocol.N];
            int st = SEEDS[s];
            for (int k = 0; k < Protocol.NCAR; k++) {
                st = st * 1103515245 + 12345;
                double si = ((st >>> 16) & 1) == 0 ? Qam.QPSK : -Qam.QPSK;
                st = st * 1103515245 + 12345;
                double sq = ((st >>> 16) & 1) == 0 ? Qam.QPSK : -Qam.QPSK;
                int bin = Protocol.BIN_LO + k;
                re[bin] = si;
                im[bin] = sq;
                re[Protocol.N - bin] = si;
                im[Protocol.N - bin] = -sq;
                XRE[s][bin] = si;
                XIM[s][bin] = sq;
            }
            fft.inverse(re, im);
            for (int t = 0; t < Protocol.CP; t++) raw[s][t] = re[Protocol.N - Protocol.CP + t];
            for (int t = 0; t < Protocol.N; t++) raw[s][Protocol.CP + t] = re[t];
        }
        // Keep the same absolute scale as payload symbols so that channel estimates
        // derived from the preamble are valid for the whole frame.
        for (int s = 0; s < 3; s++) {
            for (int t = 0; t < Protocol.SYM; t++) {
                WAVE[s][t] = raw[s][t];
                TEMPLATE[s * Protocol.SYM + t] = raw[s][t];
            }
        }
    }

    private SyncSequences() {
    }

    public static double[] wave(int seq) {
        return WAVE[seq];
    }

    public static double[] template() {
        return TEMPLATE;
    }

    public static double xre(int seq, int bin) {
        return XRE[seq][bin];
    }

    public static double xim(int seq, int bin) {
        return XIM[seq][bin];
    }
}
