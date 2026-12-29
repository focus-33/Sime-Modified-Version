package com.shiyu.sime.ime.data;

import android.content.Context;
import android.content.SharedPreferences;

import com.shiyu.sime.ime.prefs.SimePrefs;

import java.util.ArrayList;
import java.util.List;

/**
 * Persistent clipboard history store, backed by SharedPreferences.
 * Keeps the most recent {@link #MAX_ITEMS} clipboard entries for one hour.
 */
public class ClipboardStore {

    public static final int MAX_ITEMS = 20;
    private static final long MAX_AGE_MS = 60L * 60L * 1000L;

    private static final String PREFS_NAME = "sime_clipboard";
    private static final String KEY_COUNT = "count";
    private static final String KEY_PREFIX = "clip_";
    private static final String KEY_TIME_PREFIX = "clip_time_";

    private final SharedPreferences prefs;
    private final SimePrefs settings;

    private static class Entry {
        final String text;
        final long savedAt;

        Entry(String text, long savedAt) {
            this.text = text;
            this.savedAt = savedAt;
        }
    }

    public ClipboardStore(Context context) {
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        settings = new SimePrefs(context);
    }

    public List<String> getAll() {
        return getValidEntries();
    }

    /** Add a new entry at the front, refreshing its one-hour lifetime. */
    public void add(String text) {
        if (text == null || text.isEmpty()) return;

        List<Entry> all = readValidEntries();
        // A newly copied duplicate becomes the newest entry and gets a fresh lifetime.
        for (int i = all.size() - 1; i >= 0; i--) {
            if (text.equals(all.get(i).text)) all.remove(i);
        }
        all.add(0, new Entry(text, System.currentTimeMillis()));
        while (all.size() > getMaxItems()) {
            all.remove(all.size() - 1);
        }
        save(all);
    }

    /** Maximum number of entries allowed by the current clipboard setting. */
    public int getMaxItems() {
        return settings.getClipboardEnabled() ? MAX_ITEMS : 1;
    }

    public void removeAt(int index) {
        List<Entry> all = readValidEntries();
        if (index >= 0 && index < all.size()) {
            all.remove(index);
            save(all);
        }
    }

    public void clearAll() {
        prefs.edit().clear().apply();
    }

    private List<String> getValidEntries() {
        List<Entry> entries = readValidEntries();
        List<String> result = new ArrayList<>(entries.size());
        for (Entry entry : entries) result.add(entry.text);
        return result;
    }

    private List<Entry> readValidEntries() {
        int count = prefs.getInt(KEY_COUNT, 0);
        long now = System.currentTimeMillis();
        List<Entry> valid = new ArrayList<>(count);
        boolean changed = false;

        for (int i = 0; i < count; i++) {
            String text = prefs.getString(KEY_PREFIX + i, null);
            if (text == null) {
                changed = true;
                continue;
            }

            // Older versions did not store timestamps. Start their one-hour
            // lifetime when first encountered after this update.
            long savedAt = prefs.getLong(KEY_TIME_PREFIX + i, now);
            if (savedAt > now || now - savedAt >= MAX_AGE_MS) {
                changed = true;
                continue;
            }
            if (!prefs.contains(KEY_TIME_PREFIX + i)) changed = true;
            valid.add(new Entry(text, savedAt));
        }

        int maxItems = getMaxItems();
        while (valid.size() > maxItems) {
            valid.remove(valid.size() - 1);
            changed = true;
        }
        if (changed || valid.size() != count) save(valid);
        return valid;
    }

    private void save(List<Entry> list) {
        SharedPreferences.Editor ed = prefs.edit();
        ed.clear();
        ed.putInt(KEY_COUNT, list.size());
        for (int i = 0; i < list.size(); i++) {
            Entry entry = list.get(i);
            ed.putString(KEY_PREFIX + i, entry.text);
            ed.putLong(KEY_TIME_PREFIX + i, entry.savedAt);
        }
        ed.apply();
    }
}
