package org.audiofax.core;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Minimal WAV reader (PCM 8/16/24/32-bit, float32) + 16-bit mono writer, 48 kHz target. */
public final class WavIO {
    public static final class Audio {
        public final double[] samples;
        public final int sampleRate;

        Audio(double[] samples, int sampleRate) {
            this.samples = samples;
            this.sampleRate = sampleRate;
        }

        public double seconds() {
            return samples.length / (double) Protocol.FS;
        }
    }

    private WavIO() {
    }

    public static Audio read(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            return read(in);
        } finally {
            in.close();
        }
    }

    public static Audio read(InputStream in) throws IOException {
        byte[] head = new byte[12];
        readFully(in, head, 12);
        if (new String(head, 0, 4, "ISO-8859-1").equals("RIFF")) {
            if (!new String(head, 8, 4, "ISO-8859-1").equals("WAVE")) throw new IOException("not WAVE");
        } else {
            throw new IOException("not RIFF/WAVE file");
        }
        int format = 1;
        int channels = 1;
        int rate = 48000;
        int bits = 16;
        byte[] data = null;
        while (true) {
            byte[] id = new byte[8];
            if (!readFullyOrEOF(in, id, 8)) break;
            String cid = new String(id, 0, 4, "ISO-8859-1");
            long size = le32(id, 4);
            if (cid.equals("fmt ")) {
                byte[] fmt = new byte[(int) size];
                readFully(in, fmt, fmt.length);
                format = le16(fmt, 0);
                channels = le16(fmt, 2);
                rate = (int) le32(fmt, 4);
                bits = le16(fmt, 14);
                if (format == 0xFFFE && fmt.length >= 26) format = le16(fmt, 24);
                if (size % 2 == 1) skipOne(in);
            } else if (cid.equals("data")) {
                data = new byte[(int) size];
                readFully(in, data, data.length);
                if (size % 2 == 1) skipOne(in);
                break;
            } else {
                skip(in, size + (size % 2));
            }
        }
        if (data == null) throw new IOException("missing data chunk");
        double[] mono = decode(data, format, channels, bits);
        double[] out = resample(mono, rate, Protocol.FS);
        return new Audio(out, Protocol.FS);
    }

    private static double[] decode(byte[] d, int format, int channels, int bits) throws IOException {
        int frameBytes = channels * (bits / 8);
        if (frameBytes <= 0) throw new IOException("bad wav format");
        int frames = d.length / frameBytes;
        double[] out = new double[frames];
        int bps = bits / 8;
        for (int i = 0; i < frames; i++) {
            double sum = 0;
            for (int c = 0; c < channels; c++) {
                int o = i * frameBytes + c * bps;
                double v;
                if (format == 3) {
                    int raw = (int) le32(d, o);
                    v = Float.intBitsToFloat(raw);
                } else if (bits == 8) {
                    v = ((d[o] & 0xFF) - 128) / 128.0;
                } else if (bits == 16) {
                    int raw = (short) ((d[o] & 0xFF) | ((d[o + 1] & 0xFF) << 8));
                    v = raw / 32768.0;
                } else if (bits == 24) {
                    int raw = (d[o] & 0xFF) | ((d[o + 1] & 0xFF) << 8) | ((d[o + 2] & 0xFF) << 16);
                    if ((raw & 0x800000) != 0) raw -= 0x1000000;
                    v = raw / 8388608.0;
                } else if (bits == 32) {
                    long raw = le32(d, o) & 0xFFFFFFFFL;
                    if ((raw & 0x80000000L) != 0) raw -= 0x100000000L;
                    v = raw / 2147483648.0;
                } else {
                    throw new IOException("unsupported wav bits: " + bits);
                }
                sum += v;
            }
            out[i] = sum / channels;
        }
        return out;
    }

    public static double[] resample(double[] in, int srcRate, int dstRate) {
        if (srcRate == dstRate || in.length == 0) return in;
        int n = (int) Math.round(in.length * (double) dstRate / srcRate);
        double[] out = new double[n];
        double ratio = srcRate / (double) dstRate;
        for (int i = 0; i < n; i++) {
            double x = i * ratio;
            int i0 = (int) Math.floor(x);
            int i1 = Math.min(in.length - 1, i0 + 1);
            double f = x - i0;
            out[i] = in[Math.min(i0, in.length - 1)] * (1 - f) + in[i1] * f;
        }
        return out;
    }

    public static byte[] toWavBytes(double[] samples, int rate, double gain) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(samples.length * 2 + 44);
        try {
            writeWav(bos, samples, rate, gain);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return bos.toByteArray();
    }

    public static void write(File f, double[] samples) throws IOException {
        FileOutputStream out = new FileOutputStream(f);
        try {
            writeWav(out, samples, Protocol.FS, 1.0);
        } finally {
            out.close();
        }
    }

    public static void writeWav(OutputStream out, double[] samples, int rate, double gain) throws IOException {
        int dataLen = samples.length * 2;
        writeIntLE(out, 0x46464952); // RIFF
        writeIntLE(out, 36 + dataLen);
        writeIntLE(out, 0x45564157); // WAVE
        writeIntLE(out, 0x20746D66); // fmt
        writeIntLE(out, 16);
        writeShortLE(out, 1);
        writeShortLE(out, 1);
        writeIntLE(out, rate);
        writeIntLE(out, rate * 2);
        writeShortLE(out, 2);
        writeShortLE(out, 16);
        writeIntLE(out, 0x61746164); // data
        writeIntLE(out, dataLen);
        byte[] buf = new byte[Math.min(8192, Math.max(2, dataLen))];
        int bi = 0;
        for (double s : samples) {
            double v = s * gain;
            if (v > 1) v = 1;
            if (v < -1) v = -1;
            int q = (int) Math.round(v * 32767);
            buf[bi] = (byte) q;
            buf[bi + 1] = (byte) (q >> 8);
            bi += 2;
            if (bi >= buf.length) {
                out.write(buf, 0, bi);
                bi = 0;
            }
        }
        if (bi > 0) out.write(buf, 0, bi);
    }

    private static void writeIntLE(OutputStream o, int v) throws IOException {
        o.write(v & 0xFF);
        o.write((v >> 8) & 0xFF);
        o.write((v >> 16) & 0xFF);
        o.write((v >> 24) & 0xFF);
    }

    private static void writeShortLE(OutputStream o, int v) throws IOException {
        o.write(v & 0xFF);
        o.write((v >> 8) & 0xFF);
    }

    private static long le32(byte[] b, int o) {
        return (b[o] & 0xFFL) | ((b[o + 1] & 0xFFL) << 8) | ((b[o + 2] & 0xFFL) << 16) | ((b[o + 3] & 0xFFL) << 24);
    }

    private static int le16(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    private static void readFully(InputStream in, byte[] b, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(b, off, len - off);
            if (n < 0) throw new EOFException();
            off += n;
        }
    }

    private static boolean readFullyOrEOF(InputStream in, byte[] b, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(b, off, len - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    private static void skip(InputStream in, long n) throws IOException {
        while (n > 0) {
            long k = in.skip(n);
            if (k <= 0) {
                if (in.read() < 0) throw new EOFException();
                k = 1;
            }
            n -= k;
        }
    }

    private static void skipOne(InputStream in) throws IOException {
        in.read();
    }
}
