package org.audiofax.core;

import java.util.HashMap;
import java.util.Map;

/** Radix-2 in-place complex FFT with cached bit-reversal / twiddle tables. */
public final class Fft {
    private static final Map<Integer, Fft> CACHE = new HashMap<Integer, Fft>();

    public static synchronized Fft of(int n) {
        Fft f = CACHE.get(n);
        if (f == null) {
            f = new Fft(n);
            CACHE.put(n, f);
        }
        return f;
    }

    public final int n;
    private final int[] rev;
    private final double[] cos;
    private final double[] sin;

    private Fft(int n) {
        if (Integer.bitCount(n) != 1) throw new IllegalArgumentException("FFT size must be power of two: " + n);
        this.n = n;
        rev = new int[n];
        int bits = Integer.numberOfTrailingZeros(n);
        for (int i = 0; i < n; i++) {
            int r = 0;
            int v = i;
            for (int b = 0; b < bits; b++) {
                r = (r << 1) | (v & 1);
                v >>= 1;
            }
            rev[i] = r;
        }
        cos = new double[n / 2 + 1];
        sin = new double[n / 2 + 1];
        for (int i = 0; i <= n / 2; i++) {
            double a = 2.0 * Math.PI * i / n;
            cos[i] = Math.cos(a);
            sin[i] = Math.sin(a);
        }
    }

    public void forward(double[] re, double[] im) {
        transform(re, im, false);
    }

    public void inverse(double[] re, double[] im) {
        transform(re, im, true);
    }

    private void transform(double[] re, double[] im, boolean inverse) {
        for (int i = 0; i < n; i++) {
            int j = rev[i];
            if (j > i) {
                double t = re[i];
                re[i] = re[j];
                re[j] = t;
                t = im[i];
                im[i] = im[j];
                im[j] = t;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            int half = len >> 1;
            int step = n / len;
            for (int base = 0; base < n; base += len) {
                int idx = 0;
                for (int k = 0; k < half; k++) {
                    double wr = cos[idx];
                    double wi = inverse ? sin[idx] : -sin[idx];
                    int a = base + k;
                    int b = a + half;
                    double xr = re[b];
                    double xi = im[b];
                    double tr = xr * wr - xi * wi;
                    double ti = xr * wi + xi * wr;
                    re[b] = re[a] - tr;
                    im[b] = im[a] - ti;
                    re[a] += tr;
                    im[a] += ti;
                    idx += step;
                }
            }
        }
        if (inverse) {
            double s = 1.0 / n;
            for (int i = 0; i < n; i++) {
                re[i] *= s;
                im[i] *= s;
            }
        }
    }
}
