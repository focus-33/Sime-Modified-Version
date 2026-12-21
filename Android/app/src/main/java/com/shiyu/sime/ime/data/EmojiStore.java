package com.shiyu.sime.ime.data;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Loads the bundled emoji catalogue and keeps a small local recent-use list. */
public final class EmojiStore {
    private static final String PREFS = "sime_emoji_store";
    private static final String KEY_RECENT = "recent";
    private static final String KEY_USAGE_COUNTS = "usage_counts";
    public static final int MAX_RECENT = 48;
    private static volatile Map<String, List<String>> cachedRawGroups;
    private static final Map<String, List<String>> cachedRenderableGroups =
            new LinkedHashMap<>();

    private EmojiStore() {}

    /** Category names can be shown without checking every emoji glyph up front. */
    public static List<String> getGroupNames(Context context) {
        return new ArrayList<>(getRawGroups(context).keySet());
    }

    /** Filter and cache only the category the user actually opens. */
    public static List<String> getGroup(Context context, String groupName) {
        List<String> cached = cachedRenderableGroups.get(groupName);
        if (cached != null) return cached;
        synchronized (cachedRenderableGroups) {
            cached = cachedRenderableGroups.get(groupName);
            if (cached != null) return cached;
            List<String> raw = getRawGroups(context).get(groupName);
            if (raw == null || raw.isEmpty()) {
                cached = Collections.emptyList();
            } else {
                cached = Collections.unmodifiableList(keepRenderable(raw));
            }
            cachedRenderableGroups.put(groupName, cached);
            return cached;
        }
    }

    /** Compatibility accessor for callers that need the complete filtered catalogue. */
    public static Map<String, List<String>> getGroups(Context context) {
        LinkedHashMap<String, List<String>> result = new LinkedHashMap<>();
        for (String name : getGroupNames(context)) {
            List<String> items = getGroup(context, name);
            if (!items.isEmpty()) result.put(name, items);
        }
        return Collections.unmodifiableMap(result);
    }

    private static Map<String, List<String>> getRawGroups(Context context) {
        Map<String, List<String>> cached = cachedRawGroups;
        if (cached != null) return cached;
        synchronized (EmojiStore.class) {
            if (cachedRawGroups == null) cachedRawGroups = loadGroups(context);
            return cachedRawGroups;
        }
    }

    private static Map<String, List<String>> loadGroups(Context context) {
        try (InputStream in = context.getAssets().open("emoji.txt");
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(in, StandardCharsets.UTF_8))) {
            return parseGroups(reader); // Glyph checks are deferred until a category is opened.
        } catch (IOException ignored) {
            // Keep the panel usable with an empty catalogue if the asset is missing.
            return Collections.emptyMap();
        }
    }

    static Map<String, List<String>> parseGroups(BufferedReader reader) throws IOException {
        LinkedHashMap<String, List<String>> groups = new LinkedHashMap<>();
        String currentGroup = null;
        String line;
        while ((line = reader.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("# group:")) {
                currentGroup = line.substring("# group:".length()).trim();
                if (!currentGroup.isEmpty() && !groups.containsKey(currentGroup)) {
                    groups.put(currentGroup, new ArrayList<>());
                }
                continue;
            }
            if (line.startsWith("#") || currentGroup == null) continue;
            groups.get(currentGroup).add(line);
        }

        LinkedHashMap<String, List<String>> immutable = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : groups.entrySet()) {
            immutable.put(entry.getKey(), Collections.unmodifiableList(
                    new ArrayList<>(new LinkedHashSet<>(entry.getValue()))));
        }
        return Collections.unmodifiableMap(immutable);
    }

    // ----- [PD-V27] hide emoji this device's fonts cannot draw (they show as blanks/boxes) -----

    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> RENDERABLE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static android.graphics.Paint glyphPaint; // created lazily; never touched by unit tests

    /** True if the system fonts have a glyph for this emoji (or sequence). */
    public static boolean isRenderable(String emoji) {
        if (emoji == null || emoji.isEmpty()) return false;
        Boolean cached = RENDERABLE.get(emoji);
        if (cached != null) return cached;
        boolean ok;
        try {
            synchronized (RENDERABLE) {
                if (glyphPaint == null) glyphPaint = new android.graphics.Paint();
                ok = glyphPaint.hasGlyph(emoji);
            }
        } catch (RuntimeException e) {
            ok = true; // cannot tell: keep it rather than hide something that may work
        }
        RENDERABLE.put(emoji, ok);
        return ok;
    }

    private static List<String> keepRenderable(List<String> in) {
        ArrayList<String> out = new ArrayList<>(in.size());
        for (String e : in) if (isRenderable(e)) out.add(e);
        return out;
    }

    /**
     * Drop undrawable emoji and groups left empty. If the check removes almost everything the
     * detection itself is not trustworthy on this device, so the catalogue is kept as it is.
     */
    private static Map<String, List<String>> filterRenderable(Map<String, List<String>> groups) {
        int total = 0;
        int kept = 0;
        LinkedHashMap<String, List<String>> filtered = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : groups.entrySet()) {
            List<String> list = keepRenderable(entry.getValue());
            total += entry.getValue().size();
            kept += list.size();
            if (!list.isEmpty()) {
                filtered.put(entry.getKey(), Collections.unmodifiableList(list));
            }
        }
        if (total == 0 || kept * 10 < total) return groups;
        return Collections.unmodifiableMap(filtered);
    }

    public static List<String> getRecent(Context context) {
        String raw = prefs(context).getString(KEY_RECENT, "");
        ArrayList<String> result = new ArrayList<>();
        if (!raw.isEmpty()) {
            for (String value : raw.split("\\n")) {
                if (!value.isEmpty() && !result.contains(value)) result.add(value);
                if (result.size() >= MAX_RECENT) break;
            }
        }
        result = new ArrayList<>(keepRenderable(result)); // [PD-V27]
        if (result.isEmpty()) return getDefaultCommon();
        return result;
    }

    public static void recordUse(Context context, String emoji) {
        if (emoji == null || emoji.isEmpty()) return;
        SharedPreferences preferences = prefs(context);
        ArrayList<String> recent = new ArrayList<>();
        recent.add(emoji);
        for (String value : getRecent(context)) {
            if (!emoji.equals(value) && recent.size() < MAX_RECENT) recent.add(value);
        }
        StringBuilder recentEncoded = new StringBuilder();
        for (String value : recent) {
            if (recentEncoded.length() > 0) recentEncoded.append('\n');
            recentEncoded.append(value);
        }

        // Persist cumulative use counts independently from the full panel's
        // recency list. Quick access is sorted by actual selection frequency.
        java.util.HashMap<String, Integer> counts = readUsageCounts(preferences);
        counts.put(emoji, counts.containsKey(emoji) ? counts.get(emoji) + 1 : 1);
        StringBuilder countsEncoded = new StringBuilder();
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (countsEncoded.length() > 0) countsEncoded.append('\n');
            countsEncoded.append(entry.getKey()).append('\t').append(entry.getValue());
        }
        preferences.edit()
                .putString(KEY_RECENT, recentEncoded.toString())
                .putString(KEY_USAGE_COUNTS, countsEncoded.toString())
                .apply();
    }

    /** Seven-item quick strip ordered by cumulative use frequency. */
    public static List<String> getQuickAccess(Context context) {
        // Seed the strip with the first seven entries of the built-in
        // common set. Thereafter, include every emoji with a recorded use
        // count and rank by frequency; defaults break ties in stable order.
        List<String> defaults = getDefaultCommon();
        java.util.HashMap<String, Integer> counts = readUsageCounts(prefs(context));
        ArrayList<String> ordered = new ArrayList<>(defaults);
        for (String used : counts.keySet()) {
            if (!ordered.contains(used) && isRenderable(used)) ordered.add(used); // [PD-V27]
        }
        final java.util.HashMap<String, Integer> defaultOrder = new java.util.HashMap<>();
        for (int i = 0; i < defaults.size(); i++) defaultOrder.put(defaults.get(i), i);
        Collections.sort(ordered, (a, b) -> {
            int ca = counts.containsKey(a) ? counts.get(a) : 0;
            int cb = counts.containsKey(b) ? counts.get(b) : 0;
            if (ca != cb) return Integer.compare(cb, ca);
            int da = defaultOrder.containsKey(a) ? defaultOrder.get(a) : Integer.MAX_VALUE;
            int db = defaultOrder.containsKey(b) ? defaultOrder.get(b) : Integer.MAX_VALUE;
            if (da != db) return Integer.compare(da, db);
            return a.compareTo(b);
        });
        return new ArrayList<>(ordered.subList(0, Math.min(7, ordered.size())));
    }

    private static java.util.HashMap<String, Integer> readUsageCounts(
            SharedPreferences preferences) {
        java.util.HashMap<String, Integer> counts = new java.util.HashMap<>();
        String raw = preferences.getString(KEY_USAGE_COUNTS, "");
        if (raw.isEmpty()) return counts;
        for (String line : raw.split("\n")) {
            int separator = line.lastIndexOf('\t');
            if (separator <= 0) continue;
            try {
                counts.put(line.substring(0, separator),
                        Math.max(0, Integer.parseInt(line.substring(separator + 1))));
            } catch (NumberFormatException ignored) { }
        }
        return counts;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static List<String> getDefaultCommon() {
        String[] values = {
                "😀", "😂", "🥰", "😍", "😊", "😭", "😅", "🤔",
                "👍", "❤️", "🙏", "🎉", "😎", "🥳", "😘", "🤗",
                "🤣", "😁", "🥺", "😡", "😴", "🙄", "😱", "💪",
                "👏", "💕", "🔥", "💯", "🤩", "😇", "😋", "😉"
        };
        ArrayList<String> result = new ArrayList<>();
        Collections.addAll(result, values);
        List<String> drawable = keepRenderable(result); // [PD-V27]
        return drawable.isEmpty() ? result : new ArrayList<>(drawable);
    }
}
