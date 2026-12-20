package org.audiofax.core;

/**
 * Reed-Solomon codec over GF(2^8), primitive polynomial 0x11D.
 * Supports shortened codes: any n <= 255, k = n - 2t.
 * Systematic: codeword = [message bytes][parity bytes].
 */
public final class ReedSolomon {
    private static final int[] EXP = new int[512];
    private static final int[] LOG = new int[256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            EXP[i] = x;
            LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) x ^= 0x11D;
        }
        for (int i = 255; i < 512; i++) EXP[i] = EXP[i - 255];
        LOG[0] = 0;
    }

    private static int mul(int a, int b) {
        if (a == 0 || b == 0) return 0;
        return EXP[LOG[a] + LOG[b]];
    }

    private static int div(int a, int b) {
        if (b == 0) throw new ArithmeticException("GF divide by zero");
        if (a == 0) return 0;
        return EXP[LOG[a] + 255 - LOG[b]];
    }

    private static int inv(int a) {
        if (a == 0) throw new ArithmeticException("GF inverse of zero");
        return EXP[255 - LOG[a]];
    }

    private static int pow(int a, int e) {
        if (e == 0) return 1;
        if (a == 0) return 0;
        return EXP[(LOG[a] * (e % 255)) % 255];
    }

    private ReedSolomon() {
    }

    /** Generator polynomial for n-k parity bytes, monic, coefficients highest degree first. */
    private static int[] generator(int parity) {
        int[] g = new int[]{1};
        for (int i = 0; i < parity; i++) {
            int[] ng = new int[g.length + 1];
            int root = EXP[i];
            for (int j = 0; j < g.length; j++) {
                ng[j] ^= g[j];
                ng[j + 1] ^= mul(g[j], root);
            }
            g = ng;
        }
        return g;
    }

    /** Message length k, codeword length n (n<=255), parity count = n-k (even). */
    public static byte[] encode(byte[] message, int n, int k) {
        int parity = n - k;
        if (message.length != k) throw new IllegalArgumentException("message length != k");
        if (n > 255 || k <= 0 || parity <= 0 || (parity & 1) != 0) throw new IllegalArgumentException("bad RS params");
        int[] gen = generator(parity);
        int[] rem = new int[parity];
        for (int i = 0; i < k; i++) {
            int fb = (message[i] & 0xFF) ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, parity - 1);
            rem[parity - 1] = 0;
            if (fb != 0) {
                for (int j = 0; j < parity; j++) rem[j] ^= mul(gen[j + 1], fb);
            }
        }
        byte[] out = new byte[n];
        System.arraycopy(message, 0, out, 0, k);
        for (int j = 0; j < parity; j++) out[k + j] = (byte) rem[j];
        return out;
    }

    /**
     * Corrects received bytes in place. Returns number of corrected symbols, or -1 if uncorrectable.
     */
    public static int decode(byte[] received, int n, int k) {
        int parity = n - k;
        int t = parity / 2;
        int[] syn = syndromes(received, n, parity);
        boolean clean = true;
        for (int i = 0; i < parity; i++) if (syn[i] != 0) { clean = false; break; }
        if (clean) return 0;

        // Berlekamp-Massey
        int[] c = new int[parity + 1];
        int[] b = new int[parity + 1];
        c[0] = 1;
        b[0] = 1;
        int l = 0, m = 1, bb = 1;
        for (int r = 0; r < parity; r++) {
            int d = syn[r];
            for (int i = 1; i <= l; i++) d ^= mul(c[i], syn[r - i]);
            if (d == 0) {
                m++;
                continue;
            }
            int coef = div(d, bb);
            int[] tmp = c.clone();
            for (int i = 0; i + m <= parity; i++) {
                if (b[i] != 0) c[i + m] ^= mul(coef, b[i]);
            }
            if (2 * l <= r) {
                l = r + 1 - l;
                b = tmp;
                bb = d;
                m = 1;
            } else {
                m++;
            }
        }
        if (l > t) return -1;

        // Chien search over degree positions p (0..n-1), byte index = n-1-p
        int[] errPos = new int[l];
        int[] errX = new int[l];
        int found = 0;
        for (int p = 0; p < n && found < l; p++) {
            int x = EXP[(255 - (p % 255)) % 255];
            int v = 0;
            for (int i = l; i >= 0; i--) v = mul(v, x) ^ c[i];
            if (v == 0) {
                errPos[found] = n - 1 - p;
                errX[found] = x;
                found++;
            }
        }
        if (found != l) return -1;

        // Omega(x) = S(x) * Lambda(x) mod x^parity
        int[] omega = new int[parity];
        for (int i = 0; i < parity; i++) {
            int v = 0;
            for (int j = 0; j <= i && j <= l; j++) v ^= mul(syn[i - j], c[j]);
            omega[i] = v;
        }

        for (int e = 0; e < l; e++) {
            int x = errX[e];
            // Omega(x)
            int ov = 0;
            for (int i = parity - 1; i >= 0; i--) ov = mul(ov, x) ^ omega[i];
            // Lambda'(x) = sum over odd i of c[i] * x^(i-1)
            int lv = 0;
            for (int i = 1; i <= l; i += 2) {
                int term = c[i];
                for (int j = 1; j < i; j++) term = mul(term, x);
                lv ^= term;
            }
            if (lv == 0) return -1;
            int mag = div(mul(ov, inv(x)), lv);
            if (mag == 0) return -1;
            received[errPos[e]] ^= (byte) mag;
        }

        // verify
        int[] check = syndromes(received, n, parity);
        for (int i = 0; i < parity; i++) if (check[i] != 0) return -1;
        return l;
    }

    private static int[] syndromes(byte[] r, int n, int parity) {
        int[] s = new int[parity];
        for (int j = 0; j < parity; j++) {
            int x = EXP[j];
            int v = 0;
            for (int i = 0; i < n; i++) v = mul(v, x) ^ (r[i] & 0xFF);
            s[j] = v;
        }
        return s;
    }
}
