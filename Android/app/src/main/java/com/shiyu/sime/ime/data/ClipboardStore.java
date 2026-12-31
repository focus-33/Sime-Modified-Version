package com.shiyu.sime.ime.data;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Collections;
import java.util.List;

/**
 * Stores only the latest copied or cut text for the clipboard picker.
 */
public class ClipboardStore {

    public static final int MAX_ITEMS = 1;
    private static final long MAX_AGE_MS = 60L * 60L * 1000L;

    private static final String PREFS_NAME = "sime_clipboard";
    private static final String KEY_COUNT = "count";
    private static final String KEY_PREFIX = "clip_";
    private static final String KEY_TIME_PREFIX = "clip_time_";

    private final SharedPreferences prefs;

    public ClipboardStore(Context context) {
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public List<String> getAll() {
        String text = prefs.getString(KEY_PREFIX + "0", null);
        if (text == null || text.isEmpty()) {
            if (!prefs.getAll().isEmpty()) clearAll();
            return Collections.emptyList();
        }

        long now = System.currentTimeMillis();
        long savedAt = prefs.getLong(KEY_TIME_PREFIX + "0", now);
        if (savedAt > now || now - savedAt >= MAX_AGE_MS) {
            clearAll();
            return Collections.emptyList();
        }

        // Discard any older multi-item history left by a previous version.
        if (prefs.getInt(KEY_COUNT, 0) != 1
                || !prefs.contains(KEY_TIME_PREFIX + "0")
                || prefs.getAll().size() != 3) {
            save(text, savedAt);
        }
        return Collections.singletonList(text);
    }

    /** Keep only the newest copied or cut text. */
    public void add(String text) {
        if (text == null || text.isEmpty()) return;
        save(text, System.currentTimeMillis());
    }

    public int getMaxItems() {
        return MAX_ITEMS;
    }

    public void removeAt(int index) {
        if (index == 0) clearAll();
    }

    public void clearAll() {
        prefs.edit().clear().apply();
    }

    private void save(String text, long savedAt) {
        prefs.edit()
                .clear()
                .putInt(KEY_COUNT, 1)
                .putString(KEY_PREFIX + "0", text)
                .putLong(KEY_TIME_PREFIX + "0", savedAt)
                .apply();
    }
}
