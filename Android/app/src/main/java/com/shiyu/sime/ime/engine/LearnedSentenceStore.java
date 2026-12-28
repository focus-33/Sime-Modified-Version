package com.shiyu.sime.ime.engine;

import com.shiyu.sime.ime.InputAction;
import com.shiyu.sime.ime.InputState;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.io.UnsupportedEncodingException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persistent memory for complete sentences explicitly selected by the user.
 *
 * <p>Each entry is identified by keyboard layout, the exact original input
 * code, the selected pinyin segmentation, and the committed text. Keeping
 * pinyin in the identity is important for T9: different pronunciations can
 * share the same digit sequence and must remain separate learned entries.
 */
public final class LearnedSentenceStore {
    private static final int MAX_ENTRIES = 2000;
    private static final int MAX_MATCHES = 12;
    /** One explicit confirmation is sufficient to recall an exact learned input. */
    private static final int MIN_EXACT_USES = 1;

    public static final class Entry {
        public final String layout;
        public final String code;
        public final String pinyin;
        public final String text;
        public final int uses;
        public final float evidence;
        public final long updatedAt;
        public final boolean topPriority;
        public final long topPriorityAt;

        Entry(String layout, String code, String pinyin, String text,
              int uses, float evidence, long updatedAt, boolean topPriority, long topPriorityAt) {
            this.layout = layout;
            this.code = code;
            this.pinyin = pinyin;
            this.text = text;
            this.uses = uses;
            this.evidence = evidence;
            this.updatedAt = updatedAt;
            this.topPriority = topPriority;
            this.topPriorityAt = topPriorityAt;
        }
    }

    private final File file;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    /** Secondary lookup tables used by the per-keystroke learned-candidate queries. */
    private final Map<String, List<Entry>> entriesByLayoutCode = new HashMap<>();
    private final Map<String, List<Entry>> entriesByLayoutPinyin = new HashMap<>();
    /** Original LinkedHashMap order, retained when an indexed query joins several codes. */
    private final Map<Entry, Integer> entryOrder = new IdentityHashMap<>();

    public LearnedSentenceStore(File file) {
        this.file = file;
        load();
    }

    /** Return whether any learned sentence is stored, without copying the full snapshot. */
    public synchronized boolean hasEntries() {
        return !entries.isEmpty();
    }

    /** Return a stable snapshot of all learned sentences. */
    public synchronized List<Entry> entries() {
        return new ArrayList<>(entries.values());
    }

    /**
     * Return learned words whose key code occurs inside a longer typed code.
     * Used by interior-word composition so the decoder does not repeatedly
     * scan the entire learning database once for every native sentence result.
     */
    public synchronized List<Entry> findContainedCodes(String layout, String typedCode) {
        List<Entry> found = new ArrayList<>();
        if (empty(layout) || empty(typedCode)) return found;
        java.util.Set<Entry> matched = java.util.Collections.newSetFromMap(
                new IdentityHashMap<Entry, Boolean>());
        // Every proper substring is a possible learned word code. The typed input
        // is short, so indexed lookups avoid walking the entire learning database.
        for (int start = 0; start < typedCode.length(); start++) {
            for (int end = start + 1; end <= typedCode.length(); end++) {
                // Exclude only the complete input itself; proper suffixes are valid matches.
                if (start == 0 && end == typedCode.length()) continue;
                List<Entry> indexed = entriesByLayoutCode.get(
                        indexKey(layout, typedCode.substring(start, end)));
                if (indexed != null) matched.addAll(indexed);
            }
        }
        found.addAll(matched);
        // Preserve the previous LinkedHashMap iteration order exactly; downstream
        // composition uses this order when multiple learned words can replace a span.
        found.sort((a, b) -> Integer.compare(
                entryOrder.get(a), entryOrder.get(b)));
        return found;
    }

    /** Return exact-code matches, ranked by accumulated confirmed-use frequency. */
    public synchronized List<Entry> find(String layout, String code) {
        List<Entry> found = new ArrayList<>();
        if (empty(layout) || empty(code)) return found;
        String normalizedCode = code.replace("'", "").toLowerCase();
        List<Entry> indexed = entriesByLayoutCode.get(indexKey(layout, normalizedCode));
        if (indexed != null) {
            for (Entry e : indexed) {
                if (e.uses >= MIN_EXACT_USES) found.add(e);
            }
        }
        // Exact-input memories do not decay merely because time passes. A different
        // selection for this same complete code lowers the previous entry's use count.
        found.sort((a, b) -> {
            int byUses = Integer.compare(b.uses, a.uses);
            return byUses != 0 ? byUses : Long.compare(b.updatedAt, a.updatedAt);
        });
        if (found.size() > MAX_MATCHES) {
            return new ArrayList<>(found.subList(0, MAX_MATCHES));
        }
        return found;
    }

    /** Legacy persisted priority flags are retained for file compatibility, but no longer pin candidates. */
    public boolean isTopPriorityActive(Entry entry, long now) {
        return false;
    }

    /**
     * [PD-V12] Learned entries whose input code is a proper prefix of {@code typedCode} and which
     * the user has confirmed at least {@code minUses} times. Longest code first, then shared confidence.
     */
    public synchronized List<Entry> findPrefixes(String layout, String typedCode,
                                                 int minUses, int limit) {
        List<Entry> found = new ArrayList<>();
        if (empty(layout) || empty(typedCode)) return found;
        for (int end = 1; end < typedCode.length(); end++) {
            List<Entry> indexed = entriesByLayoutCode.get(
                    indexKey(layout, typedCode.substring(0, end)));
            if (indexed == null) continue;
            for (Entry e : indexed) if (e.uses >= minUses) found.add(e);
        }
        final long now = System.currentTimeMillis();
        found.sort((a, b) -> {
            int byLength = Integer.compare(b.code.length(), a.code.length());
            return byLength != 0 ? byLength : LearningWeight.compareDescending(
                    a.evidence, a.updatedAt, b.evidence, b.updatedAt, now);
        });
        if (found.size() > limit) return new ArrayList<>(found.subList(0, limit));
        return found;
    }

    /**
     * [PD-V30] Learned entries whose input code is a proper SUFFIX of {@code typedCode} and which
     * the user has confirmed at least {@code minUses} times. Shared confidence first.
     */
    public synchronized List<Entry> findSuffixes(String layout, String typedCode,
                                                 int minUses, int limit) {
        List<Entry> found = new ArrayList<>();
        if (empty(layout) || empty(typedCode)) return found;
        for (int start = 1; start < typedCode.length(); start++) {
            List<Entry> indexed = entriesByLayoutCode.get(
                    indexKey(layout, typedCode.substring(start)));
            if (indexed == null) continue;
            for (Entry e : indexed) if (e.uses >= minUses) found.add(e);
        }
        final long now = System.currentTimeMillis();
        found.sort((a, b) -> {
            int byWeight = LearningWeight.compareDescending(
                    a.evidence, a.updatedAt, b.evidence, b.updatedAt, now);
            if (byWeight != 0) return byWeight;
            return Integer.compare(b.code.length(), a.code.length());
        });
        if (found.size() > limit) return new ArrayList<>(found.subList(0, limit));
        return found;
    }

    /** [PD-V11] Learned entries whose reading (apostrophes ignored) is exactly {@code compact}, ranked by shared confidence. */
    public synchronized List<Entry> findByPinyin(String layout, String compact) {
        List<Entry> found = new ArrayList<>();
        if (empty(layout) || empty(compact)) return found;
        String wanted = compact.replace("'", "").toLowerCase();
        List<Entry> indexed = entriesByLayoutPinyin.get(indexKey(layout, wanted));
        if (indexed != null) {
            for (Entry e : indexed) if (e.uses >= MIN_EXACT_USES) found.add(e);
        }
        final long now = System.currentTimeMillis();
        found.sort((a, b) -> LearningWeight.compareDescending(
                a.evidence, a.updatedAt, b.evidence, b.updatedAt, now));
        if (found.size() > MAX_MATCHES) return new ArrayList<>(found.subList(0, MAX_MATCHES));
        return found;
    }

    /**
     * Recover the exact code originally typed, reversing T9 syllable/fallback
     * substitutions from the newest action to the oldest without mutating state.
     */
    public static String originalInputCode(InputState state) {
        if (state == null || state.buffer == null) return "";
        StringBuilder restored = new StringBuilder(state.buffer);
        for (InputAction action : state.undoStack) {
            if (action.type != InputAction.Type.PINYIN_PICK
                    && action.type != InputAction.Type.MANUAL_PINYIN_PICK
                    && action.type != InputAction.Type.FALLBACK_PICK) continue;
            int start = action.start;
            int end = start + (action.leadingSeparator ? 1 : 0)
                    + action.pickedLetters.length();
            if (start < 0 || end > restored.length() || action.replacedDigits == null) continue;
            restored.replace(start, end, action.replacedDigits);
        }
        return restored.toString().replace("'", "").toLowerCase();
    }

    /** Join the pinyin attached to each selected segment into one sentence reading. */
    public static String selectedPinyin(InputState state) {
        if (state == null) return "";
        StringBuilder pinyin = new StringBuilder();
        for (InputState.Selection selection : state.selections) {
            if (selection.pinyin == null || selection.pinyin.isEmpty()) continue;
            String part = selection.pinyin;
            while (part.startsWith("'")) part = part.substring(1);
            while (part.endsWith("'")) part = part.substring(0, part.length() - 1);
            if (part.isEmpty()) continue;
            if (pinyin.length() > 0) pinyin.append('\'');
            pinyin.append(part);
        }
        return normalizePinyin(pinyin.toString());
    }

    /** Record one completed, explicitly selected sentence. */
    public synchronized void learn(String layout, String code,
                                   String pinyin, String text) {
        learn(layout, code, pinyin, text, false, System.currentTimeMillis(), false);
    }

    public synchronized void learnCompletedSentence(String layout, String code,
                                                     String pinyin, String text) {
        // A completed exact-input choice is positive evidence for this result and
        // negative evidence for other learned results stored under the same full code.
        learn(layout, code, pinyin, text, false, System.currentTimeMillis(), true);
    }

    /** Remove obsolete entries that the final decoder candidate list can already provide. */
    public synchronized void removeEntries(List<Entry> obsolete) {
        if (obsolete == null || obsolete.isEmpty()) return;
        boolean changed = false;
        for (Entry entry : obsolete) {
            if (entry == null) continue;
            String entryKey = key(entry.layout, entry.code, entry.pinyin, entry.text);
            // Do not remove a newer replacement written after this decode snapshot.
            if (entries.get(entryKey) == entry) {
                entries.remove(entryKey);
                changed = true;
            }
        }
        if (changed) {
            rebuildIndexes();
            save();
        }
    }

    synchronized void learnAt(String layout, String code, String pinyin,
                               String text, boolean topPriority, long now) {
        learn(layout, code, pinyin, text, false, now, false);
    }

    private synchronized void learn(String layout, String code, String pinyin,
                                    String text, boolean topPriority, long now,
                                    boolean exactInput) {
        if (empty(layout) || empty(code) || empty(pinyin) || empty(text)) return;
        String normalizedCode = code.replace("'", "").toLowerCase();
        String normalizedPinyin = normalizePinyin(pinyin);
        if (normalizedCode.isEmpty() || normalizedPinyin.isEmpty()) return;

        String key = key(layout, normalizedCode, normalizedPinyin, text);
        if (exactInput) lowerOtherExactMatches(layout, normalizedCode, text, now);
        Entry old = entries.get(key);
        int uses = old == null ? 1 : (old.uses == Integer.MAX_VALUE ? Integer.MAX_VALUE : old.uses + 1);
        float evidence = (old == null ? 0f : LearningWeight.effectiveEvidence(old.evidence, old.updatedAt, now)) + 1f;
        entries.put(key, new Entry(layout, normalizedCode, normalizedPinyin,
                text, uses, evidence, now, false, 0L));
        trim();
        rebuildIndexes();
        save();
    }

    /**
     * A complete, exactly matching input followed by a different selection is
     * explicit negative feedback for the previously learned result. Time alone
     * never reduces this exact-input frequency.
     */
    private void lowerOtherExactMatches(String layout, String code, String selectedText, long now) {
        List<Map.Entry<String, Entry>> snapshot = new ArrayList<>(entries.entrySet());
        for (Map.Entry<String, Entry> item : snapshot) {
            Entry entry = item.getValue();
            if (!entry.layout.equals(layout) || !entry.code.equals(code)
                    || entry.text.equals(selectedText) || entry.uses <= 0) continue;
            int uses = entry.uses - 1;
            float evidence = Math.max(0f,
                    LearningWeight.effectiveEvidence(entry.evidence, entry.updatedAt, now) - 1f);
            entries.put(item.getKey(), new Entry(entry.layout, entry.code, entry.pinyin,
                    entry.text, uses, evidence, now, false, 0L));
        }
    }

    private static String normalizePinyin(String pinyin) {
        String value = pinyin.toLowerCase().trim();
        while (value.startsWith("'")) value = value.substring(1);
        while (value.endsWith("'")) value = value.substring(0, value.length() - 1);
        while (value.contains("''")) value = value.replace("''", "'");
        return value;
    }

    private static String key(String layout, String code, String pinyin, String text) {
        return layout + '\u0000' + code + '\u0000' + pinyin + '\u0000' + text;
    }

    private static boolean empty(String s) {
        return s == null || s.trim().isEmpty();
    }

    private void trim() {
        if (entries.size() <= MAX_ENTRIES) return;
        List<Entry> all = new ArrayList<>(entries.values());
        // Keep frequently confirmed entries when the bounded store reaches capacity.
        // Exact-input frequency is intentionally independent of elapsed time.
        all.sort(Comparator.comparingInt((Entry e) -> e.uses)
                .thenComparingLong(e -> e.updatedAt));
        int remove = entries.size() - MAX_ENTRIES;
        for (int i = 0; i < remove; i++) {
            Entry e = all.get(i);
            entries.remove(key(e.layout, e.code, e.pinyin, e.text));
        }
    }

    private void load() {
        if (file == null) return;
        boolean migratedLegacyTimestamp = false;
        LearningFileIO.recover(file);
        if (!file.isFile()) return;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split("\\t", -1);
                if ((p.length < 6 || p.length > 9) || !p[0].equals("S")) continue;
                try {
                    String layout = dec(p[1]);
                    String code = dec(p[2]);
                    String pinyin = dec(p[3]);
                    String text = dec(p[4]);
                    int uses = Math.max(0, Integer.parseInt(p[5].split(",", -1)[0]));
                    long updated = p[5].contains(",")
                            ? Long.parseLong(p[5].substring(p[5].indexOf(',') + 1)) : 0L;
                    boolean topPriority = p.length >= 7 && "1".equals(p[6]);
                    if (updated <= 0L) {
                        updated = System.currentTimeMillis();
                        migratedLegacyTimestamp = true;
                    }
                    if (topPriority && p.length < 8) migratedLegacyTimestamp = true;
                    long topPriorityAt = p.length >= 8
                            ? Long.parseLong(p[7]) : (topPriority ? updated : 0L);
                    if (topPriority && topPriorityAt <= 0L) topPriorityAt = updated;
                    float evidence = p.length >= 9 ? Math.max(0f, Float.parseFloat(p[8])) : (float) uses;
                    Entry e = new Entry(layout, code, pinyin, text, uses, evidence, updated,
                            topPriority, topPriorityAt);
                    entries.put(key(layout, code, pinyin, text), e);
                } catch (RuntimeException ignored) {
                    // Skip a malformed record without losing the remaining file.
                }
            }
        } catch (IOException ignored) {
            // Start empty if the learning file cannot be read.
        }
        trim();
        rebuildIndexes();
        if (migratedLegacyTimestamp) save();
    }

    private static String indexKey(String layout, String value) {
        return layout + '\u0000' + value;
    }

    /** Rebuilt only after mutations; key processing uses direct indexed lookups. */
    private void rebuildIndexes() {
        entriesByLayoutCode.clear();
        entriesByLayoutPinyin.clear();
        entryOrder.clear();
        int order = 0;
        for (Entry entry : entries.values()) {
            entryOrder.put(entry, order++);
            addToIndex(entriesByLayoutCode, indexKey(entry.layout, entry.code), entry);
            addToIndex(entriesByLayoutPinyin,
                    indexKey(entry.layout, entry.pinyin.replace("'", "").toLowerCase()), entry);
        }
    }

    private static void addToIndex(Map<String, List<Entry>> index, String key, Entry entry) {
        List<Entry> list = index.get(key);
        if (list == null) {
            list = new ArrayList<>();
            index.put(key, list);
        }
        list.add(entry);
    }

    private void save() {
        if (file == null) {
            return;
        }
        StringBuilder data = new StringBuilder();
        for (Entry e : entries.values()) {
            data.append("S\t").append(enc(e.layout)).append("\t").append(enc(e.code))
                    .append("\t").append(enc(e.pinyin)).append("\t").append(enc(e.text))
                    .append("\t").append(e.uses).append(",").append(e.updatedAt)
                    .append("\t").append(e.topPriority ? "1" : "0")
                    .append("\t").append(e.topPriorityAt)
                    .append("\t").append(e.evidence).append('\n');
        }
        if (LearningFileIO.writeAtomically(file, data.toString())) {
        } else {
        }
    }

    private static String enc(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String dec(String value) {
        try {
            return URLDecoder.decode(value, "UTF-8");
        } catch (UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
