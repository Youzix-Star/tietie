package org.audiofax.core;

/** Gray-coded square QAM constellations (QPSK / 16QAM / 64QAM), average power = 1. */
public final class Qam {
    private Qam() {
    }

    public static final double QPSK = 1.0 / Math.sqrt(2.0);
    private static final double S16 = 1.0 / Math.sqrt(10.0);
    private static final double S64 = 1.0 / Math.sqrt(42.0);

    /** levels -3,-1,+1,+3 scaled. */
    public static final double[] L16 = {-3 * S16, -S16, S16, 3 * S16};
    /** levels -7..+7 scaled. */
    public static final double[] L64 = {-7 * S64, -5 * S64, -3 * S64, -S64, S64, 3 * S64, 5 * S64, 7 * S64};

    /** Gray code value -> level index. */
    private static final int[] G2L = {0, 1, 3, 2};
    private static final int[] L2G = {0, 1, 3, 2};
    private static final int[] G3L = {0, 1, 3, 2, 7, 6, 4, 5};
    private static final int[] L3G = {0, 1, 3, 2, 6, 7, 5, 4};

    public static double i16(int gray2) {
        return L16[G2L[gray2 & 3]];
    }

    public static double i64(int gray3) {
        return L64[G3L[gray3 & 7]];
    }

    public static int gray16(double v) {
        return L2G[nearest(v, L16)];
    }

    public static int gray64(double v) {
        return L3G[nearest(v, L64)];
    }

    private static int nearest(double v, double[] levels) {
        int best = 0;
        double d = Double.MAX_VALUE;
        for (int i = 0; i < levels.length; i++) {
            double e = Math.abs(v - levels[i]);
            if (e < d) {
                d = e;
                best = i;
            }
        }
        return best;
    }

    /** Packs gray values into a ceiling division helper. */
    public static int levelsForBits(int bits) {
        return 1 << (bits / 2);
    }
}
