package org.audiofax.core;

import org.audiofax.core.Profiles.Profile;

import java.util.ArrayList;
import java.util.List;

/** Offline decoding of a recorded WAV / PCM buffer, with automatic rate detection. */
public final class FaxDecoder {
    private static final int WINDOW = SyncDetector.MAX_CHUNK;
    private static final int STEP = 20000;

    private FaxDecoder() {
    }

    public static List<RxDemod.Result> decodeAll(double[] pcm, Profile forced) {
        List<RxDemod.Result> out = new ArrayList<RxDemod.Result>();
        RxDemod demod = new RxDemod();
        int pos = 0;
        int guard = 0;
        while (pos + Protocol.SYNC_SAMPLES <= pcm.length && guard++ < 10000) {
            int to = Math.min(pcm.length, pos + WINDOW);
            RxDemod.Result r = demod.scan(pcm, pos, to, forced);
            if (r == null) {
                if (to - pos < WINDOW) break;
                pos += STEP;
                continue;
            }
            if (!r.headerOk) {
                pos = r.start + Protocol.SYNC_SAMPLES;
                continue;
            }
            if (r.complete) {
                out.add(r);
                pos = Math.max(pos + 1, r.end - Protocol.SYNC_SAMPLES / 2);
            } else {
                pos = r.start + Protocol.SYNC_SAMPLES;
            }
        }
        return out;
    }

    public static RxDemod.Result decodeFirst(double[] pcm, Profile forced) {
        List<RxDemod.Result> all = decodeAll(pcm, forced);
        for (RxDemod.Result r : all) if (r.crcOk) return r;
        return all.isEmpty() ? null : all.get(0);
    }
}
