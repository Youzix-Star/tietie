package org.audiofax.core;

import org.audiofax.core.Profiles.Profile;
import org.audiofax.core.RxDemod.Result;

import java.util.ArrayList;
import java.util.List;

/**
 * Streaming decoder with progressive image display: as each interleave stripe arrives
 * it is RS-decoded and the receiver is notified with the clean JPEG prefix received so far.
 */
public final class LiveDecoder {
    public interface PartialListener {
        /** Called from the audio thread whenever new image bytes become available. */
        void onPartial(FrameHeader header, byte[] imagePrefix, int totalBytes, double progress);
    }

    public static boolean DEBUG = false;
    private static final int WINDOW = SyncDetector.MAX_CHUNK;
    private static final int STEP = 20000;

    private final RxDemod demod = new RxDemod();
    private double[] buf = new double[Protocol.FS * 30];
    private int len;
    private int scanPos;
    private int pendingStart = -1;
    private int pendingRequired;
    private PayloadCursor cursor;
    private int lastNotified;
    private Profile forced;
    private PartialListener partialListener;

    public void setForcedProfile(Profile p) {
        this.forced = p;
        reset();
    }

    public void setPartialListener(PartialListener l) {
        this.partialListener = l;
    }

    public synchronized void reset() {
        len = 0;
        scanPos = 0;
        pendingStart = -1;
        pendingRequired = 0;
        cursor = null;
        lastNotified = 0;
    }

    /** Appends captured samples and decodes everything currently possible. */
    public synchronized List<Result> feed(double[] pcm, int off, int count) {
        List<Result> results = new ArrayList<Result>();
        ensure(len + count);
        System.arraycopy(pcm, off, buf, len, count);
        len += count;
        while (true) {
            if (cursor != null) {
                boolean changed = cursor.decodeAvailable(buf, len);
                int bytes = cursor.imageBytes();
                if (changed && bytes > lastNotified) {
                    lastNotified = bytes;
                    if (partialListener != null) {
                        partialListener.onPartial(cursor.header(), cursor.payloadPrefix(),
                                cursor.totalBytes(), cursor.progress());
                    }
                }
                if (cursor.complete()) {
                    Result r = cursor.result();
                    cursor = null;
                    lastNotified = 0;
                    scanPos = Math.max(scanPos, r.end + Protocol.SYM);
                    results.add(r);
                    continue;
                }
                break;
            }
            if (pendingStart >= 0) {
                if (len < pendingRequired) break;
                int start = pendingStart;
                pendingStart = -1;
                PayloadCursor c = demod.openPayload(buf, start, forced);
                if (c == null) {
                    scanPos = Math.max(scanPos, start + Protocol.SYNC_SAMPLES);
                    continue;
                }
                cursor = c;
                lastNotified = 0;
                continue;
            }
            if (scanPos + Protocol.SYNC_SAMPLES > len) break;
            int to = Math.min(len, scanPos + WINDOW);
            SyncDetector.Hit hit = demod.detect(buf, scanPos, to);
            if (DEBUG) {
                System.out.println("scan pos=" + scanPos + " to=" + to
                        + " hit=" + (hit == null ? "null" : ("start=" + hit.pos + " metric=" + hit.metric)));
            }
            if (hit == null) {
                if (to - scanPos >= WINDOW) {
                    scanPos += STEP;
                    continue;
                }
                break;
            }
            int headerEnd = hit.pos + RxDemod.LOG_SYMBOLS * Protocol.SYM;
            if (len < headerEnd) {
                pendingStart = hit.pos;
                pendingRequired = headerEnd;
                break;
            }
            PayloadCursor c = demod.openPayload(buf, hit.pos, forced);
            if (c == null) {
                scanPos = hit.pos + Protocol.SYNC_SAMPLES;
                continue;
            }
            cursor = c;
            lastNotified = 0;
        }
        trim();
        return results;
    }

    /** Current reception progress (0..1) while a frame is being received. */
    public synchronized double pendingProgress() {
        return cursor == null ? 0 : cursor.progress();
    }

    /** Current JPEG prefix length (bytes) that is already clean. */
    public synchronized int receivedImageBytes() {
        return cursor == null ? 0 : cursor.imageBytes();
    }

    public synchronized boolean isReceiving() {
        return cursor != null || pendingStart >= 0;
    }

    private void ensure(int need) {
        if (need <= buf.length) return;
        int cap = buf.length;
        while (cap < need) cap <<= 1;
        double[] n = new double[cap];
        System.arraycopy(buf, 0, n, 0, len);
        buf = n;
    }

    private void trim() {
        if (cursor != null || pendingStart >= 0) return;
        if (scanPos > Protocol.FS * 5) {
            int drop = scanPos - Protocol.FS * 2;
            System.arraycopy(buf, drop, buf, 0, len - drop);
            len -= drop;
            scanPos -= drop;
            if (scanPos < 0) scanPos = 0;
        }
    }
}
