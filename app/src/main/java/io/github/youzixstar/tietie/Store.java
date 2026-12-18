package io.github.youzixstar.tietie;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * SharedPreferences-backed state shared by {@link MainActivity} and
 * {@link NfcCardService}.
 *
 * <p>It stores the text this phone will send on the next tap and a short
 * history of texts received from the other phone. The activity observes the
 * same preferences, so data committed by the HCE service shows up in the UI
 * immediately while both phones are touching.
 */
public final class Store {

    public static final String PREFS_NAME = "tietie";
    public static final String KEY_HISTORY = "history";

    /** App-level text limit (bytes of UTF-8), also enforced by the input filter. */
    public static final int MAX_TEXT_BYTES = 16384;

    /** How many received entries are kept on the device. */
    public static final int MAX_HISTORY = 20;

    private static final String KEY_OUTBOX = "outbox";
    private static final String KEY_HISTORY_DEFAULT = "[]";

    private static Store instance;

    private final SharedPreferences prefs;

    private Store(Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static synchronized Store get(Context context) {
        if (instance == null) {
            instance = new Store(context);
        }
        return instance;
    }

    /** One received entry: epoch milliseconds plus decoded UTF-8 text. */
    public static final class Entry {
        public final long time;
        public final String text;

        Entry(long time, String text) {
            this.time = time;
            this.text = text;
        }
    }

    public synchronized String getOutbox() {
        String value = prefs.getString(KEY_OUTBOX, "");
        return value == null ? "" : value;
    }

    public synchronized void setOutbox(String text) {
        prefs.edit().putString(KEY_OUTBOX, text == null ? "" : text).apply();
    }

    public synchronized byte[] getOutboxBytes() {
        return getOutbox().getBytes(StandardCharsets.UTF_8);
    }

    /** Received entries, newest first. Never null; unmodifiable. */
    public synchronized List<Entry> getHistory() {
        String raw = prefs.getString(KEY_HISTORY, KEY_HISTORY_DEFAULT);
        List<Entry> entries = new ArrayList<>();
        if (raw != null && !raw.isEmpty()) {
            try {
                JSONArray array = new JSONArray(raw);
                for (int i = 0; i < array.length(); i++) {
                    JSONObject item = array.optJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    entries.add(new Entry(item.optLong("t", 0L), item.optString("text", "")));
                }
            } catch (JSONException ignored) {
                // Corrupt history is treated as empty instead of crashing the app.
            }
        }
        return Collections.unmodifiableList(entries);
    }

    /** Prepends one received text, trimming the history to {@link #MAX_HISTORY}. */
    public synchronized void addReceived(String text) {
        List<Entry> entries = new ArrayList<>(getHistory());
        entries.add(0, new Entry(System.currentTimeMillis(), text == null ? "" : text));
        while (entries.size() > MAX_HISTORY) {
            entries.remove(entries.size() - 1);
        }

        JSONArray array = new JSONArray();
        for (Entry entry : entries) {
            JSONObject item = new JSONObject();
            try {
                item.put("t", entry.time);
                item.put("text", entry.text);
            } catch (JSONException ignored) {
                // put() only rejects non-finite numbers; long/String cannot fail.
            }
            array.put(item);
        }
        prefs.edit().putString(KEY_HISTORY, array.toString()).apply();
    }

    public synchronized void clearHistory() {
        prefs.edit().putString(KEY_HISTORY, KEY_HISTORY_DEFAULT).apply();
    }
}
