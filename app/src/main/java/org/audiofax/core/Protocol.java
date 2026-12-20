package org.audiofax.core;

/** Air-interface constants for the OFDM audio fax modem. */
public final class Protocol {
    private Protocol() {
    }

    public static final int FS = 48000;
    public static final int N = 1024;
    public static final int CP = 512;
    public static final int SYM = N + CP;

    /** Occupied carriers: 1031 Hz .. 7547 Hz (bin 22 .. 161 of 46.875 Hz). */
    public static final int BIN_LO = 22;
    public static final int BIN_HI = 161;
    public static final int NCAR = BIN_HI - BIN_LO + 1; // 140

    public static final int PILOT_STEP = 7;
    public static final int NPILOT = 20;
    public static final int NDATA = NCAR - NPILOT; // 120

    public static final int HEADER_DATA = 24;
    public static final int HEADER_CODE = 40;
    public static final int HEADER_COPIES = 3;
    public static final int HEADER_BYTES_PER_SYM = 30;
    public static final int HEADER_SYMS_PER_COPY = 2;
    public static final int SYNC_SYMS = 3;
    public static final int SYNC_SAMPLES = SYNC_SYMS * SYM;
    public static final int HEADER_SAMPLES = HEADER_COPIES * HEADER_SYMS_PER_COPY * SYM;

    public static final int LEAD_SAMPLES = 4800;   // 100 ms
    public static final int TAIL_SAMPLES = 4800;   // 100 ms

    public static final int[] PILOT_BINS = new int[NPILOT];
    public static final int[] DATA_BINS = new int[NDATA];
    public static final double[] PILOT_SIGNS = new double[NPILOT];

    static {
        int[] data = new int[NDATA];
        int nd = 0;
        int np = 0;
        for (int i = 0; i < NCAR; i++) {
            int bin = BIN_LO + i;
            if (i % PILOT_STEP == 0) {
                PILOT_BINS[np++] = bin;
            } else {
                data[nd++] = bin;
            }
        }
        for (int i = 0; i < NPILOT; i++) PILOT_SIGNS[i] = 1.0;
        System.arraycopy(data, 0, DATA_BINS, 0, NDATA);
        // deterministic BPSK pilot sequence (same on TX and RX)
        int st = 0x2B7E1516;
        for (int i = 0; i < NPILOT; i++) {
            st = st * 1103515245 + 12345;
            PILOT_SIGNS[i] = ((st >>> 16) & 1) == 0 ? 1.0 : -1.0;
        }
    }

    /** Number of audio samples needed for sync + header before payload starts. */
    public static int preambleSamples() {
        return SYNC_SAMPLES + HEADER_SAMPLES;
    }
}
