package com.shiyu.sime.ime.engine;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Learns words/phrases that the user explicitly selects and their context.
 *
 * <p>This is deliberately separate from {@link LearnedSentenceStore}: it does
 * not replay a previously committed sentence. It only adjusts the ranking of
 * candidates already returned by the decoder when their pronunciation and
 * selected text match a learned choice. Only unindexed selections are stored;
 * native word IDs are left to the decoder's own learning model. Left-context
 * matches receive a small evidence-scaled boost, with gradual time decay.
 */
public final class ContextualSelectionMemory {
    private static final int MAX_ENTRIES = 3000;
    private static final int MAX_CONTEXT = 4;
    // [PD-V31] a contextual preference needs a repeat confirmation, like the exact-code recall.
    private static final int MIN_CONTEXT_USES = 2;

    public static final class Entry {
        public final String pinyin;
        public final String text;
        public final int[] leftContext;
        public final int[] targetTokenIds;
        public final int[] rightContext;
        public final int uses;
        public final float evidence;
        public final long updatedAt;

        Entry(String pinyin, String text, int[] leftContext, int[] targetTokenIds,
              int[] rightContext, int uses, float evidence, long updatedAt) {
            this.pinyin = pinyin;
            this.text = text;
            this.leftContext = leftContext.clone();
            this.targetTokenIds = targetTokenIds.clone();
            this.rightContext = rightContext.clone();
            this.uses = uses;
            this.evidence = evidence;
            this.updatedAt = updatedAt;
        }
    }

    private final File file;
    /** Keyed by pronunciation, surrounding token context, and selected text. */
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    /** Narrow the per-keystroke ranking scan to records with the candidate's exact reading. */
    private final Map<String, List<Entry>> entriesByPinyin = new HashMap<>();

    public ContextualSelectionMemory(File file) {
        this.file = file;
        load();
    }

    /** Convenience overload for callers/tests without token-sequence context. */
    public synchronized void learn(String pinyin, String text, int[] precedingContext) {
        learn(pinyin, text, precedingContext, new int[0], new int[0]);
    }

    /**
     * Record one explicit candidate selection. Only the last four preceding
     * token IDs are used as context. Different selected texts for the same
     * pronunciation and context are retained as independent records.
     */
    public synchronized void learn(String pinyin, String text, int[] precedingContext,
                                   int[] targetTokenIds, int[] followingContext) {
        learnAt(pinyin, text, precedingContext, targetTokenIds, followingContext, System.currentTimeMillis());
    }

    synchronized void learnAt(String pinyin, String text, int[] precedingContext,
                              int[] targetTokenIds, int[] followingContext, long now) {
        String normalized = normalizePinyin(pinyin);
        if (normalized.isEmpty() || empty(text)) return;
        int[] left = tail(precedingContext, MAX_CONTEXT);
        int[] target = targetTokenIds == null ? new int[0] : targetTokenIds.clone();
        // Indexed words already receive native user-model learning. Keeping them here
        // would apply the same selection a second time through contextual ranking.
        if (target.length > 0) return;
        // Right context previously amplified a single selection and is deliberately
        // no longer part of the ranking key or confidence calculation.
        int[] right = new int[0];
        String key = key(normalized, left, right, text);
        Entry old = entries.get(key);
        boolean same = old != null && old.targetTokenIds.length == 0 && old.text.equals(text);
        int uses = !same ? 1 : (old.uses == Integer.MAX_VALUE ? Integer.MAX_VALUE : old.uses + 1);
        float evidence = (same ? LearningWeight.effectiveEvidence(old.evidence, old.updatedAt, now) : 0f) + 1f;
        entries.put(key, new Entry(normalized, text, left, target, right, uses, evidence, now));
        trim();
        rebuildPinyinIndex();
        save();
    }

    /**
     * Apply a conservative, context-sensitive score adjustment. Candidates
     * remain decoder-generated; no learned text is injected into the list.
     * Candidate order is stable when adjusted scores are equal.
     */
    public synchronized List<DecodeResult> apply(List<DecodeResult> candidates,
                                                  int[] currentContext) {
        if (candidates == null || candidates.isEmpty() || entries.isEmpty()) {
            return candidates == null ? Collections.emptyList() : candidates;
        }
        int[] left = tail(currentContext, MAX_CONTEXT);
        List<DecodeResult> adjusted = new ArrayList<>(candidates.size());
        final long now = System.currentTimeMillis();
        for (DecodeResult candidate : candidates) {
            if (candidate == null) continue;
            // Defensive check: callers should pass only unindexed candidates, but
            // never let this independent model alter a native-indexed candidate.
            if (candidate.tokenIds != null && candidate.tokenIds.length > 0) {
                adjusted.add(candidate);
                continue;
            }
            String pinyin = normalizePinyin(candidate.units);
            if (pinyin.isEmpty() || empty(candidate.text)) {
                adjusted.add(candidate);
                continue;
            }
            float globalEvidence = 0f;
            float contextualBoost = 0f;
            List<Entry> matchingEntries = entriesByPinyin.get(pinyin);
            if (matchingEntries == null || matchingEntries.isEmpty()) {
                adjusted.add(candidate);
                continue;
            }
            for (Entry entry : matchingEntries) {
                // Ignore legacy indexed records loaded from older versions. Native
                // word IDs are learned by the decoder and must not receive a second boost.
                if (entry.targetTokenIds.length > 0 || !pinyin.equals(entry.pinyin)
                        || !candidate.text.equals(entry.text)) continue;
                float evidence = effectiveEvidence(entry, now);
                globalEvidence += evidence;
                if (entry.uses >= MIN_CONTEXT_USES) {
                    contextualBoost = Math.max(contextualBoost,
                            contextBoost(entry.leftContext, left, evidence));
                }
            }
            if (globalEvidence <= 0f && contextualBoost == 0f) {
                adjusted.add(candidate);
                continue;
            }
            // Do not generalize a one-off contextual choice to unrelated
            // sentences. A weak cross-context preference appears only after
            // repeated confirmations of the same pronunciation/text pair.
            float globalBoost = globalEvidence < 3f ? 0f
                    : LearningWeight.boost(globalEvidence) * 0.35f;
            float boost = Math.min(LearningWeight.MAX_BOOST,
                    Math.max(globalBoost, contextualBoost));
            adjusted.add(new DecodeResult(candidate.text, candidate.units,
                    candidate.consumed, candidate.tokenIds, candidate.score + boost,
                    candidate.fuzzyMatchCount, candidate.fuzzyPenalty));
        }
        Collections.sort(adjusted, (a, b) -> Float.compare(b.score, a.score));
        return adjusted;
    }

    public synchronized List<Entry> entries() {
        return new ArrayList<>(entries.values());
    }

    private static float contextBoost(int[] learned, int[] current, float evidence) {
        int overlap = suffixOverlap(learned, current);
        if (overlap <= 0 || evidence <= 0f) return 0f;
        float contextStrength;
        if (overlap == 1) contextStrength = 0.55f;
        else contextStrength = 1.0f;
        return LearningWeight.boost(evidence) * contextStrength;
    }

    /** Evidence decays gradually; a stale one-off selection cannot remain influential forever. */
    private static float effectiveEvidence(Entry entry, long now) {
        return LearningWeight.effectiveEvidence(entry.evidence, entry.updatedAt, now);
    }

    private static int suffixOverlap(int[] learned, int[] current) {
        int max = Math.min(learned.length, current.length);
        int best = 0;
        for (int n = 1; n <= max; n++) {
            boolean same = true;
            for (int i = 1; i <= n; i++) {
                if (learned[learned.length - i] != current[current.length - i]) {
                    same = false;
                    break;
                }
            }
            if (same) best = n;
        }
        return best;
    }

    private static int[] tail(int[] values, int max) {
        if (values == null || values.length == 0) return new int[0];
        int n = Math.min(max, values.length);
        int[] result = new int[n];
        System.arraycopy(values, values.length - n, result, 0, n);
        return result;
    }

    private static String normalizePinyin(String pinyin) {
        if (pinyin == null) return "";
        String value = pinyin.toLowerCase().trim();
        while (value.startsWith("'")) value = value.substring(1);
        while (value.endsWith("'")) value = value.substring(0, value.length() - 1);
        while (value.contains("''")) value = value.replace("''", "'");
        return value;
    }

    private static String key(String pinyin, int[] left, int[] right, String text) {
        return pinyin + '\u0000' + contextString(left) + '\u0000'
                + contextString(right) + '\u0000' + text;
    }

    private static String contextString(int[] context) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < context.length; i++) {
            if (i > 0) out.append(',');
            out.append(context[i]);
        }
        return out.toString();
    }

    private static int[] parseContext(String value) {
        return parseIntArray(value, MAX_CONTEXT);
    }

    private static int[] parseIntArray(String value, int max) {
        if (value == null || value.isEmpty()) return new int[0];
        String[] parts = value.split(",");
        int n = Math.min(max, parts.length);
        int[] result = new int[n];
        for (int i = 0; i < n; i++) result[i] = Integer.parseInt(parts[i]);
        return result;
    }

    private static boolean empty(String value) {
        return value == null || value.trim().isEmpty();
    }

    private void trim() {
        if (entries.size() <= MAX_ENTRIES) return;
        final long now = System.currentTimeMillis();
        List<Entry> all = new ArrayList<>(entries.values());
        // Keep capacity management consistent with the time-decayed ranking model.
        // Raw counters alone let stale high-frequency contexts crowd out fresh ones.
        all.sort(Comparator
                .comparingDouble((Entry e) -> LearningWeight.effectiveEvidence(
                        e.evidence, e.updatedAt, now))
                .thenComparingLong(e -> e.updatedAt));
        int remove = entries.size() - MAX_ENTRIES;
        for (int i = 0; i < remove; i++) {
            Entry e = all.get(i);
            entries.remove(key(e.pinyin, e.leftContext, e.rightContext, e.text));
        }
    }

    private void load() {
        if (file == null) return;
        LearningFileIO.recover(file);
        if (!file.isFile()) return;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] fields = line.split("\\t", -1);
                if ((fields.length != 8 && fields.length != 9) || !fields[0].equals("C")) continue;
                try {
                    String pinyin = dec(fields[1]);
                    String text = dec(fields[2]);
                    int[] left = parseContext(fields[3]);
                    int[] target = parseIntArray(fields[4], 64);
                    // Parse the old right-context field for format validation, then migrate
                    // to left-context-only memory. Indexed records are now owned by the native LM.
                    parseIntArray(fields[5], 4);
                    if (target.length > 0) continue;
                    int uses = Math.max(1, Integer.parseInt(fields[6]));
                    long updated = Long.parseLong(fields[7]);
                    float evidence = fields.length >= 9 ? Math.max(0f, Float.parseFloat(fields[8])) : (float) uses;
                    int[] noRightContext = new int[0];
                    String migratedKey = key(pinyin, left, noRightContext, text);
                    Entry old = entries.get(migratedKey);
                    if (old == null) {
                        entries.put(migratedKey, new Entry(pinyin, text, left,
                                new int[0], noRightContext, uses, evidence, updated));
                    } else if (old.text.equals(text)) {
                        entries.put(migratedKey, new Entry(pinyin, text, left,
                                new int[0], noRightContext,
                                old.uses > Integer.MAX_VALUE - uses ? Integer.MAX_VALUE : old.uses + uses,
                                LearningWeight.effectiveEvidence(old.evidence, old.updatedAt, Math.max(old.updatedAt, updated))
                                        + LearningWeight.effectiveEvidence(evidence, updated, Math.max(old.updatedAt, updated)),
                                Math.max(old.updatedAt, updated)));
                    } else if (updated >= old.updatedAt) {
                        entries.put(migratedKey, new Entry(pinyin, text, left,
                                new int[0], noRightContext, uses, evidence, updated));
                    }
                } catch (RuntimeException ignored) {
                    // Skip a damaged record and keep the remaining history.
                }
            }
        } catch (IOException ignored) {
            // An unreadable learning file starts as an empty model.
        }
        trim();
        rebuildPinyinIndex();
    }

    /** Rebuild only when the learning snapshot changes, never during keystroke ranking. */
    private void rebuildPinyinIndex() {
        entriesByPinyin.clear();
        for (Entry entry : entries.values()) {
            if (entry.targetTokenIds.length > 0 || empty(entry.pinyin)) continue;
            List<Entry> matching = entriesByPinyin.get(entry.pinyin);
            if (matching == null) {
                matching = new ArrayList<>();
                entriesByPinyin.put(entry.pinyin, matching);
            }
            matching.add(entry);
        }
    }

    private void save() {
        if (file == null) {
            return;
        }
        StringBuilder data = new StringBuilder();
        for (Entry entry : entries.values()) {
            data.append("C\t").append(enc(entry.pinyin)).append("\t").append(enc(entry.text))
                    .append("\t").append(contextString(entry.leftContext))
                    .append("\t").append(contextString(entry.targetTokenIds))
                    .append("\t").append(contextString(entry.rightContext))
                    .append("\t").append(entry.uses).append("\t").append(entry.updatedAt)
                    .append("\t").append(entry.evidence).append('\n');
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
