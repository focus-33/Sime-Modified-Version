package com.shiyu.sime.ime.engine;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Conservative pronunciation-priority adjustments generated from rime-ice.
 *
 * <p>The table is keyed by the exact Hanzi token and complete syllable
 * sequence. It changes candidate ordering only; it never changes dictionary
 * entries, pinyin parsing, or T9 retrieval.
 */
public final class PronunciationWeightStore {
    /** Must match MAX_READING_PENALTY in tools/augment_readings.py. */
    static final float MAX_PENALTY = 6.0f;
    private static final char KEY_SEPARATOR = '\u0001';
    private volatile Map<String, Float> penalties = Collections.emptyMap();
    private final CountDownLatch loadComplete = new CountDownLatch(1);

    /** Loads rows in the form: Hanzi<TAB>pinyin<TAB>score-penalty. */
    public void load(InputStream input) throws IOException {
        if (input == null) {
            loadComplete.countDown();
            return;
        }
        Map<String, Float> loaded = new HashMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty() || line.charAt(0) == '#') continue;
                String[] fields = line.split("\\t", -1);
                if (fields.length != 3 || fields[0].isEmpty()
                        || fields[1].isEmpty()) continue;
                try {
                    float penalty = Float.parseFloat(fields[2]);
                    if (Float.isNaN(penalty) || Float.isInfinite(penalty)
                            || penalty <= 0f || penalty > MAX_PENALTY) continue;
                    loaded.put(fields[0] + KEY_SEPARATOR + fields[1], penalty);
                } catch (NumberFormatException ignored) {
                    // Ignore malformed rows; a partial table is still usable.
                }
            }
        }
        penalties = Collections.unmodifiableMap(loaded);
        loadComplete.countDown();
    }

    /** Completes loading when the optional asset is unavailable. */
    public void markUnavailable() {
        loadComplete.countDown();
    }

    /**
     * Returns a new, stably re-ranked list. Candidates without dictionary
     * token IDs are deliberately left untouched.
     */
    public List<DecodeResult> apply(List<DecodeResult> candidates) {
        try {
            loadComplete.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        Map<String, Float> table = penalties;
        if (table.isEmpty() || candidates == null || candidates.isEmpty()) {
            return candidates;
        }

        List<DecodeResult> adjusted = new ArrayList<>(candidates.size());
        List<Boolean> penalized = new ArrayList<>(candidates.size());
        boolean changed = false;
        for (DecodeResult candidate : candidates) {
            if (candidate == null || candidate.text == null || candidate.units == null
                    || candidate.tokenIds == null
                    || candidate.tokenIds.length == 0) {
                adjusted.add(candidate);
                penalized.add(Boolean.FALSE);
                continue;
            }
            Float penalty = table.get(candidate.text + KEY_SEPARATOR + candidate.units);
            if (penalty == null || penalty <= 0f) {
                adjusted.add(candidate);
                penalized.add(Boolean.FALSE);
                continue;
            }
            adjusted.add(new DecodeResult(candidate.text, candidate.units,
                    candidate.consumed, candidate.tokenIds,
                    candidate.score - penalty, candidate.fuzzyMatchCount,
                    candidate.fuzzyPenalty));
            penalized.add(Boolean.TRUE);
            changed = true;
        }
        if (!changed) return candidates;

        // [PD-V31] Re-rank only among candidates that cover the same span of input, and only
        // in spans where a rare reading was penalised. The old global sort by score also
        // undid the sentence-first / longest-word-first order built before this step.
        Map<Integer, List<Integer>> slotsBySpan = new HashMap<>();
        for (int i = 0; i < adjusted.size(); i++) {
            DecodeResult r = adjusted.get(i);
            if (r == null) continue;
            List<Integer> slots = slotsBySpan.get(r.consumed);
            if (slots == null) {
                slots = new ArrayList<>();
                slotsBySpan.put(r.consumed, slots);
            }
            slots.add(i);
        }
        for (List<Integer> slots : slotsBySpan.values()) {
            boolean hasPenalty = false;
            for (int slot : slots) {
                if (penalized.get(slot)) { hasPenalty = true; break; }
            }
            if (!hasPenalty) continue;
            List<DecodeResult> group = new ArrayList<>(slots.size());
            for (int slot : slots) group.add(adjusted.get(slot));
            Collections.sort(group,
                    (left, right) -> Float.compare(right.score, left.score)); // stable
            for (int k = 0; k < slots.size(); k++) adjusted.set(slots.get(k), group.get(k));
        }
        return adjusted;
    }
}
