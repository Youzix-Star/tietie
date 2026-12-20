package org.audiofax.core;

/** Transmission profiles: subcarrier modulation + Reed-Solomon code rate. */
public final class Profiles {
    private Profiles() {
    }

    public static final class Profile {
        public final int id;
        public final String name;
        public final int bits;        // bits per data subcarrier
        public final int k;           // RS(255,k)
        public final int bytesPerSymbol;
        /** RS codewords transmitted as one interleaved stripe (aligned to whole OFDM symbols). */
        public final int stripeBlocks;

        Profile(int id, String name, int bits, int k) {
            this.id = id;
            this.name = name;
            this.bits = bits;
            this.k = k;
            this.bytesPerSymbol = Protocol.NDATA * bits / 8;
            // Each stripe spans exactly 34 OFDM symbols (~1.09 s) for all profiles.
            this.stripeBlocks = this.bytesPerSymbol == 30 ? 4
                    : (this.bytesPerSymbol == 60 ? 8 : 12);
        }

        public double kbps() {
            return Protocol.NDATA * bits * (Protocol.FS / (double) Protocol.SYM) * (k / 255.0) / 1000.0;
        }

        public int redundancyPercent() {
            return (int) Math.round((1 - k / 255.0) * 100);
        }
    }

    public static final Profile P0 = new Profile(0, "P0 · QPSK · RS 1/2 · ~3.7 kbps", 2, 127);
    public static final Profile P1 = new Profile(1, "P1 · QPSK · RS 3/4 · ~5.6 kbps", 2, 191);
    public static final Profile P2 = new Profile(2, "P2 · 16QAM · RS 1/2 · ~7.5 kbps", 4, 127);
    public static final Profile P3 = new Profile(3, "P3 · 16QAM · RS 3/4 · ~11.2 kbps", 4, 191);
    public static final Profile P4 = new Profile(4, "P4 · 64QAM · RS 3/4 · ~16.9 kbps", 6, 191);
    public static final Profile P5 = new Profile(5, "P5 · 64QAM · RS 7/8 · ~19.7 kbps", 6, 223);

    public static final Profile[] ALL = {P0, P1, P2, P3, P4, P5};
    public static final Profile DEFAULT = P2;

    public static Profile byId(int id) {
        for (Profile p : ALL) if (p.id == id) return p;
        return P0;
    }

    public static String nameOf(int id) {
        return byId(id).name;
    }
}
