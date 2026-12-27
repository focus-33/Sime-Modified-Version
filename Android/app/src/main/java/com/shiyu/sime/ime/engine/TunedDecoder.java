package com.shiyu.sime.ime.engine;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;

/**
 * Decorates the native decoder with: frequency-based candidates for a lone
 * first T9 key, cleaner candidate lists (no abbreviations, no stitched
 * nonsense sentences, fewer long sentences), the lue / nue spelling fix and
 * the user's own ordering / blocking rules.
 */
public final class TunedDecoder implements Decoder {
    private static final String[] KEY_LETTERS = {
            "", "", "abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz"};
    /** a / e / o are whole syllables; keep them below real initials. */
    private static final float SYLLABLE_KEY_PENALTY = 4.0f;
    /** Longest input for which first-syllable probing is done. */
    private static final int PROBE_MIN_DIGITS = 7;
    private static final int PROBE_MAX_DIGITS = 14;
    private static final int PROBE_MAX = 2;
    /** Extra Native full-sentence results requested only by the long-T9 experiment. */
    private static final int LONG_T9_EXTRA_SENTENCES = 2;
    /** Relaxed for all long unseparated T9 candidates, baseline and expanded passes. */
    private static final float LONG_T9_NONSENSE_PER_SYLLABLE = -7.5f;
    /**
     * Composed (multi-word) sentences below this average score per syllable
     * are almost always nonsense stitched from unrelated words
     * (e.g. 嗯将筹办); real phrases measured at -5.1 or better.
     */
    static final float WEAK_SENTENCE_PER_SYLLABLE = -5.3f;
    private static final int WEAK_MIN_SYLLABLES = 3;
    private static final int WEAK_MAX_SYLLABLES = 6;
    /** How many other candidates are shown before a demoted sentence. */
    private static final int WEAK_KEEP_AHEAD = 6;

    private final Decoder base;
    private final CandidateTuning tuning;
    private final PronunciationWeightStore pronunciationWeights;

    public TunedDecoder(Decoder base, CandidateTuning tuning) {
        this(base, tuning, new PronunciationWeightStore());
    }

    public TunedDecoder(Decoder base, CandidateTuning tuning,
                        PronunciationWeightStore pronunciationWeights) {
        this.base = base;
        this.tuning = tuning;
        this.pronunciationWeights = pronunciationWeights != null
                ? pronunciationWeights : new PronunciationWeightStore();
    }

    public CandidateTuning tuning() { return tuning; }

    // ===== Full-keyboard pinyin =====

    @Override
    public DecodeResult[] decodeSentence(String pinyin, int limit) {
        try {
            return decodeSentenceTuned(pinyin, limit);
        } catch (RuntimeException e) {
            return engSentence(pinyin, limit); // never lose candidates
        }
    }

    private DecodeResult[] decodeSentenceTuned(String pinyin, int limit) {
        DecodeResult[] orig = engSentence(pinyin, limit);
        List<DecodeResult> extras = new ArrayList<>();
        return finish(limitLongSentences(restrictToTopSegmentation(
                dropNonsenseSentences(dropAbbreviations(dropBannedReadings(
                        merge(orig, extras)))))));
    }

    // ===== Nine-key =====

    @Override
    public DecodeResult[] decodeNumSentence(String startLetters, String digits, int limit) {
        try {
            return decodeNumTuned(startLetters, digits, limit);
        } catch (RuntimeException e) {
            return engNum(startLetters, digits, limit);
        }
    }

    @Override
    public DecodeResult[] decodeManualRunFromCache(String joinedRun) {
        try {
            DecodeResult[] cached = base.decodeManualRunFromCache(aliasIn(joinedRun));
            if (cached == null) return null;
            DecodeResult[] orig = aliasResultsOut(cached);
            return finish(limitLongSentences(restrictToTopSegmentation(
                    demoteWeakSentences(dropNonsenseSentences(dropAbbreviations(
                            dropBannedReadings(Arrays.asList(orig))))))));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private DecodeResult[] decodeNumTuned(String startLetters, String digits, int limit) {
        String start = startLetters == null ? "" : startLetters;
        if (start.isEmpty() && digits != null && digits.length() == 1
                && digits.charAt(0) >= '2' && digits.charAt(0) <= '9') {
            DecodeResult[] lone = loneKey(digits.charAt(0), limit);
            if (lone.length > 0) return finish(Arrays.asList(lone));
        }
        DecodeResult[] orig = engNum(start, digits, limit);
        List<DecodeResult> extras = new ArrayList<>();
        if (start.isEmpty() && digits != null) {
            addFirstSyllableProbes(extras, orig, digits, limit);
        }
        boolean longUnseparatedT9 = isLongUnseparatedT9(start, digits);
        List<DecodeResult> filtered = dropBannedReadings(merge(orig, extras));
        filtered = dropAbbreviations(filtered);
        filtered = dropNonsenseSentences(filtered, longUnseparatedT9
                ? LONG_T9_NONSENSE_PER_SYLLABLE : NONSENSE_PER_SYLLABLE);
        filtered = demoteWeakSentences(filtered);
        filtered = restrictToTopSegmentation(filtered);
        DecodeResult[] baseline = finish(limitLongSentences(filtered));
        if (!longUnseparatedT9) return baseline;

        // Experimental: decode two additional full-input sentences separately.
        // They go through the same Java filters, pronunciation weights and user
        // tuning, but can only be appended; the baseline list remains untouched.
        DecodeResult[] expandedRaw = engNum(start, digits,
                Math.max(limit, LONG_T9_EXTRA_SENTENCES));
        android.util.Log.d("SIME_LONG_T9_DIAG", "input=" + digits
                + " nativeRaw=" + describeLongT9ResultsWithTokens(
                        Arrays.asList(expandedRaw), digits.length()));
        List<DecodeResult> stage = dropBannedReadings(Arrays.asList(expandedRaw));
        android.util.Log.d("SIME_LONG_T9_DIAG", "afterBanned=" + describeLongT9Results(stage));
        stage = dropAbbreviations(stage);
        android.util.Log.d("SIME_LONG_T9_DIAG", "afterAbbrev=" + describeLongT9Results(stage));

        // Diagnostic control only: skip exactly dropNonsenseSentences(), then run
        // every remaining stage in the same order. This list is never returned.
        List<DecodeResult> withoutNonsenseFilter = new ArrayList<>(stage);

        stage = dropNonsenseSentences(stage, LONG_T9_NONSENSE_PER_SYLLABLE);
        android.util.Log.d("SIME_LONG_T9_DIAG", "afterNonsense=" + describeLongT9Results(stage));
        stage = demoteWeakSentences(stage);
        android.util.Log.d("SIME_LONG_T9_DIAG", "afterWeak=" + describeLongT9Results(stage));
        List<DecodeResult> expandedFiltered = restrictToTopSegmentation(stage);
        android.util.Log.d("SIME_LONG_T9_DIAG", "afterTopSeg="
                + describeLongT9ResultsWithTokens(expandedFiltered, digits.length()));
        DecodeResult[] expanded = finish(expandedFiltered);

        List<DecodeResult> controlAfterWeak = demoteWeakSentences(withoutNonsenseFilter);
        android.util.Log.d("SIME_LONG_T9_DIAG", "controlAfterWeak="
                + describeLongT9Results(controlAfterWeak));
        List<DecodeResult> controlAfterTopSeg = restrictToTopSegmentation(controlAfterWeak);
        android.util.Log.d("SIME_LONG_T9_DIAG", "controlAfterTopSeg="
                + describeLongT9ResultsWithTokens(controlAfterTopSeg, digits.length()));
        DecodeResult[] controlFinal = finish(controlAfterTopSeg);
        android.util.Log.d("SIME_LONG_T9_DIAG", "controlFinal="
                + describeLongT9ResultsWithTokens(Arrays.asList(controlFinal), digits.length()));
        DecodeResult[] appended = appendAdditionalFullSentences(
                baseline, expanded, digits.length());
        android.util.Log.d("SIME_LONG_T9_DIAG", "baseline="
                + describeLongT9Results(Arrays.asList(baseline))
                + " expandedFinal=" + describeLongT9Results(Arrays.asList(expanded))
                + " appended=" + describeLongT9Results(Arrays.asList(appended)));
        return appended;
    }

    private String describeLongT9ResultsWithTokens(List<DecodeResult> results, int fullLength) {
        int totalTokens = 0;
        if (results != null) {
            for (DecodeResult r : results) {
                if (r != null && r.tokenIds != null) totalTokens += r.tokenIds.length;
            }
        }
        int[] ids = new int[totalTokens];
        int write = 0;
        if (results != null) {
            for (DecodeResult r : results) {
                if (r == null || r.tokenIds == null) continue;
                System.arraycopy(r.tokenIds, 0, ids, write, r.tokenIds.length);
                write += r.tokenIds.length;
            }
        }
        // Batch both dictionary lookups so diagnostics use only two JNI crossings.
        String[] tokenTexts = totalTokens == 0 ? new String[0] : base.tokenTexts(ids);
        int[] charCounts = totalTokens == 0 ? new int[0] : base.tokenCharCounts(ids);

        StringBuilder out = new StringBuilder("[");
        int tokenOffset = 0;
        if (results != null) {
            for (int i = 0; i < results.size(); i++) {
                DecodeResult r = results.get(i);
                if (i > 0) out.append("; ");
                if (r == null) {
                    out.append("null");
                    continue;
                }
                String[] syllables = r.units == null
                        ? new String[0] : r.units.split("'", -1);
                int syllableCount = 0;
                boolean syllablesValid = true;
                StringBuilder syllableStatus = new StringBuilder("[");
                for (String syllable : syllables) {
                    if (syllable.isEmpty()) continue;
                    if (syllableCount > 0) syllableStatus.append(',');
                    syllableCount++;
                    boolean exact = PinyinSyllables.isSyllable(syllable);
                    boolean fuzzy = !exact && isCompleteSyllableOrFuzzyVariant(syllable);
                    if (!exact && !fuzzy) syllablesValid = false;
                    syllableStatus.append(syllable).append(':')
                            .append(exact ? "exact" : fuzzy ? "fuzzy" : "invalid");
                }
                syllableStatus.append(']');
                out.append(i).append(':').append(r.text)
                        .append("|py=").append(r.units)
                        .append("|consumed=").append(r.consumed)
                        .append("|full=").append(r.consumed == fullLength)
                        .append("|score=").append(r.score)
                        .append("|syllables=").append(syllableCount)
                        .append("|syllablesValid=").append(syllablesValid)
                        .append("|syllableParts=").append(syllableStatus)
                        .append("|avgPerSyllable=")
                        .append(syllableCount == 0 ? "n/a"
                                : Float.toString(r.score / syllableCount))
                        .append("|tokens=[");
                int count = r.tokenIds == null ? 0 : r.tokenIds.length;
                for (int j = 0; j < count; j++) {
                    if (j > 0) out.append(',');
                    int index = tokenOffset++;
                    out.append("{id=").append(ids[index])
                            .append(",text=")
                            .append(tokenTexts != null && index < tokenTexts.length
                                    ? tokenTexts[index] : "?")
                            .append(",chars=")
                            .append(charCounts != null && index < charCounts.length
                                    ? charCounts[index] : -1)
                            .append('}');
                }
                out.append(']');
            }
        }
        return out.append(']').toString();
    }

    private static String describeLongT9Results(List<DecodeResult> results) {
        StringBuilder out = new StringBuilder("[");
        if (results != null) {
            for (int i = 0; i < results.size(); i++) {
                DecodeResult r = results.get(i);
                if (i > 0) out.append("; ");
                if (r == null) {
                    out.append("null");
                    continue;
                }
                out.append(i).append(':').append(r.text)
                        .append("|py=").append(r.units)
                        .append("|consumed=").append(r.consumed)
                        .append("|score=").append(r.score)
                        .append("|tokens=").append(r.tokenIds == null ? -1 : r.tokenIds.length);
            }
        }
        return out.append(']').toString();
    }

    /**
     * This experiment is limited to uninterrupted numeric T9 input of at least
     * 15 digits. Short input and manually separated syllable runs keep the
     * original single-pass decoder path.
     */
    private static boolean isLongUnseparatedT9(String start, String digits) {
        if (start == null || !start.isEmpty() || digits == null
                || digits.length() < 15) return false;
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            if (c < '2' || c > '9') return false;
        }
        return true;
    }

    /**
     * Keep the fully processed baseline list byte-for-byte in its original
     * order. Only genuinely new Chinese full-input candidates from the
     * expanded pass may be appended. Candidate identity matches the user's
     * ordering store: pronunciation plus displayed text.
     */
    private static DecodeResult[] appendAdditionalFullSentences(
            DecodeResult[] baseline, DecodeResult[] expanded, int fullLength) {
        List<DecodeResult> out = new ArrayList<>(Arrays.asList(baseline));
        Set<String> seen = new HashSet<>();
        for (DecodeResult r : baseline) seen.add(CandidateTuning.idOf(r));
        for (DecodeResult r : expanded) {
            if (!isChinese(r) || r.consumed != fullLength) continue;
            String id = CandidateTuning.idOf(r);
            if (seen.add(id)) {
                out.add(new DecodeResult(r.text, r.units, r.consumed, r.tokenIds,
                        r.score, r.fuzzyMatchCount, r.fuzzyPenalty, true));
            }
        }
        return out.toArray(new DecodeResult[0]);
    }

    /**
     * The nine-key engine searches ambiguous digits with a limited beam, so
     * a rarer four-character word can be missed (e.g. 7487449838 finds
     * 舒适祖父 but not 熟视无睹), yet it is found at once when the first
     * syllable is fixed, as if the user had tapped it in the syllable list.
     * Do that automatically for the most likely first syllable(s).
     */
    private void addFirstSyllableProbes(List<DecodeResult> extras, DecodeResult[] orig,
                                        String digits, int limit) {
        if (digits.length() < PROBE_MIN_DIGITS || digits.length() > PROBE_MAX_DIGITS
                || digits.indexOf('\'') >= 0) return;
        List<String> firsts = new ArrayList<>();
        for (DecodeResult r : orig) {
            if (firsts.size() >= PROBE_MAX) break;
            if (!isChinese(r)) continue;
            String first = r.units.split("'")[0];
            if (first.length() >= digits.length() || !PinyinSyllables.isSyllable(first)) continue;
            if (!firsts.contains(first)) firsts.add(first);
        }
        for (String first : firsts) {
            for (DecodeResult r : engNum(first,
                    digits.substring(first.length()), limit)) {
                if (r.consumed <= 0) continue;
                extras.add(r);
            }
        }
    }

    /** First keystroke on a T9 key: most frequent characters of all its letters. */
    private DecodeResult[] loneKey(char digit, int limit) {
        Map<String, DecodeResult> best = new HashMap<>();
        String letters = KEY_LETTERS[digit - '0'];
        for (int i = 0; i < letters.length(); i++) {
            char ch = letters.charAt(i);
            if (ch == 'i' || ch == 'u' || ch == 'v') continue;
            float penalty = (ch == 'a' || ch == 'e' || ch == 'o')
                    ? SYLLABLE_KEY_PENALTY : 0f;
            for (DecodeResult r : engSentence(String.valueOf(ch), limit)) {
                if (r.text == null || r.text.isEmpty() || isAscii(r.text)) continue;
                float score = r.score - penalty;
                DecodeResult old = best.get(r.text);
                if (old == null || old.score < score) {
                    best.put(r.text, new DecodeResult(r.text, String.valueOf(ch),
                            1, r.tokenIds, score, r.fuzzyMatchCount, r.fuzzyPenalty));
                }
            }
        }
        List<DecodeResult> list = new ArrayList<>(best.values());
        Collections.sort(list, (a, b) -> Float.compare(b.score, a.score));
        return list.toArray(new DecodeResult[0]);
    }

    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) > 0x7f) return false;
        return true;
    }

    // ===== English prefix completion: only hide blocked words =====

    @Override
    public DecodeResult[] getTokens(String prefix, int limit, boolean enOnly) {
        return dropBlocked(base.getTokens(prefix, limit, enOnly));
    }

    private DecodeResult[] dropBlocked(DecodeResult[] in) {
        if (!tuning.hasRules()) return in;
        List<DecodeResult> out = new ArrayList<>(in.length);
        for (DecodeResult r : in) if (!tuning.isBlocked(r.text)) out.add(r);
        return out.toArray(new DecodeResult[0]);
    }

    private final java.util.LinkedHashMap<String, String> unitsCache =
            new java.util.LinkedHashMap<String, String>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> e) {
                    return size() > 128;
                }
            };

    @Override
    public String bestNumUnits(String digits) {
        if (digits == null || digits.isEmpty()) return "";
        String cached = unitsCache.get(digits);
        if (cached != null) return cached;
        String units;
        if (digits.length() == 1 && digits.charAt(0) >= '2' && digits.charAt(0) <= '9') {
            DecodeResult[] lone = loneKey(digits.charAt(0), 0);
            units = lone.length > 0 ? lone[0].units : "";
        } else {
            DecodeResult[] r = engNum("", digits, 0);
            units = (r.length > 0 && r[0].units != null) ? r[0].units : "";
        }
        unitsCache.put(digits, units);
        return units;
    }

    // ===== Pass-through =====

    @Override
    public String[] t9PinyinSyllables(String digits, int limit) {
        return aliasSyllablesOut(base.t9PinyinSyllables(digits, limit));
    }

    @Override public int contextSize() { return base.contextSize(); }
    @Override public int[] tokenCharCounts(int[] tokenIds) { return base.tokenCharCounts(tokenIds); }

    @Override
    public void learnUserSentence(int[] context, int[] tokens) {
        base.learnUserSentence(context, tokens);
    }

    @Override public void flushUserSentence() { base.flushUserSentence(); }
    @Override public void clearTransientResults() { base.clearTransientResults(); }

    @Override public void onUserCommit(String text) { tuning.onCommit(text); }

    /**
     * Nine-key input is ambiguous, so when no real word fits, the engine
     * stitches several unrelated words into a "sentence" and puts it first.
     * Such weak full-length sentences are moved behind the first few
     * other candidates (still available, no longer the default).
     */
    static List<DecodeResult> demoteWeakSentences(List<DecodeResult> in) {
        int full = 0;
        for (DecodeResult r : in) full = Math.max(full, r.consumed);
        List<DecodeResult> keep = new ArrayList<>(in.size());
        List<DecodeResult> weak = new ArrayList<>();
        for (DecodeResult r : in) {
            if (isWeakSentence(r, full)) weak.add(r); else keep.add(r);
        }
        if (weak.isEmpty() || keep.isEmpty()) return in;
        keep.addAll(Math.min(WEAK_KEEP_AHEAD, keep.size()), weak);
        return keep;
    }

    private static boolean isWeakSentence(DecodeResult r, int full) {
        if (r.consumed != full || r.tokenIds == null || r.tokenIds.length < 2) return false;
        if (r.text == null || isAscii(r.text) || r.units == null) return false;
        int syl = r.units.split("'").length;
        if (syl < WEAK_MIN_SYLLABLES || syl > WEAK_MAX_SYLLABLES) return false;
        return r.score / syl < WEAK_SENTENCE_PER_SYLLABLE;
    }

    // ===== Nonsense whole-input sentences: do not show them at all =====

    /**
     * Composed sentences below this average score per syllable are never
     * real phrases (measured: real sentences score -3.4 or better, stitched
     * nonsense such as 嗯两次模板 scores -6.5; the limit was raised from
     * -6.0 to -5.5 to also catch borderline cases such as 佛教还目标 at -5.75). They are removed, not just
     * moved back.
     */
    // [PD-V13] Stricter on purpose: when no legal sentence exists the engine must not invent
    // one; the user picks the words instead. Was -5.5 for 3..8 syllables. Real sentences
    // measured at -3.4 or better. Raise toward -3.4 to hide more, lower toward -5.5 to hide less.
    static final float NONSENSE_PER_SYLLABLE = -4.5f;
    private static final int NONSENSE_MIN_SYLLABLES = 3;
    private static final int NONSENSE_MAX_SYLLABLES = 12;

    /**
     * Removes, among the candidates that cover the whole input:
     * <ol>
     *   <li>composed (2+ word) sentences that score far too low;</li>
     *   <li>"stretched" sentences that contain single-letter abbreviation
     *       pieces (e.g. ming'm'g'g'mi'shi -> 名美国公民是) when the best
     *       sentence is made of complete syllables only. When the user is
     *       really typing initials, the best sentence has such pieces itself
     *       and nothing is removed.</li>
     * </ol>
     * Words and single characters for part of the input are untouched, so
     * something sensible is always left to pick.
     */
    static List<DecodeResult> dropNonsenseSentences(List<DecodeResult> in) {
        return dropNonsenseSentences(in, NONSENSE_PER_SYLLABLE);
    }

    /**
     * Threshold overload for long unseparated T9 baseline and expanded passes.
     * Other input modes retain NONSENSE_PER_SYLLABLE.
     */
    private static List<DecodeResult> dropNonsenseSentences(
            List<DecodeResult> in, float perSyllableThreshold) {
        int full = 0;
        for (DecodeResult r : in) if (isChinese(r)) full = Math.max(full, r.consumed);
        if (full <= 0) return in;
        List<DecodeResult> kept = new ArrayList<>(in.size());
        for (DecodeResult r : in) {
            if (isChinese(r) && r.consumed == full
                    && isNonsenseSentence(r, perSyllableThreshold)) continue;
            kept.add(r);
        }
        if (kept.isEmpty()) return in;
        DecodeResult top = null;
        for (DecodeResult r : kept) {
            if (isChinese(r) && r.consumed == full) { top = r; break; }
        }
        if (top != null && !hasAbbreviationPiece(top)) {
            List<DecodeResult> kept2 = new ArrayList<>(kept.size());
            for (DecodeResult r : kept) {
                if (r != top && isChinese(r) && r.consumed == full
                        && isMultiTokenComposition(r)
                        && hasAbbreviationPiece(r)) continue;
                kept2.add(r);
            }
            kept = kept2;
        }
        return kept;
    }

    private static boolean isNonsenseSentence(DecodeResult r) {
        return isNonsenseSentence(r, NONSENSE_PER_SYLLABLE);
    }

    private static boolean isNonsenseSentence(
            DecodeResult r, float perSyllableThreshold) {
        if (r.tokenIds == null || r.tokenIds.length < 2) return false;
        int syl = r.units.split("'").length;
        if (syl < NONSENSE_MIN_SYLLABLES || syl > NONSENSE_MAX_SYLLABLES) return false;
        return r.score / syl < perSyllableThreshold;
    }

    /** True if any pinyin piece is not a complete syllable (an initial only). */
    private static boolean hasAbbreviationPiece(DecodeResult r) {
        for (String piece : r.units.split("'")) {
            if (!piece.isEmpty() && !PinyinSyllables.isSyllable(piece)) return true;
        }
        return false;
    }

    // ===== Long phrases / sentences: show fewer, more useful candidates =====

    /**
     * Beyond the very first candidate, extra whole-input sentences are
     * almost never picked, so they only get in the way. Rules, applied to
     * the candidates that cover the whole input:
     * <ul>
     *   <li>up to 3 syllables: unchanged;</li>
     *   <li>4 syllables (a four-character word): keep 2;</li>
     *   <li>5 or more syllables: keep 1.</li>
     * </ul>
     * [PD-V31] The candidates that follow keep the mainstream order: the sentence stays
     * first and does not move; words follow longest first (engine score order within the
     * same length), then single characters. After the user picks a word, the next word's
     * candidates appear the same way.
     */
    static List<DecodeResult> limitLongSentences(List<DecodeResult> in) {
        int full = 0;
        for (DecodeResult r : in) if (isChinese(r)) full = Math.max(full, r.consumed);
        if (full <= 0) return in;
        // Whole-input candidates, real ones before stitched-together ones.
        List<DecodeResult> solid = new ArrayList<>();
        List<DecodeResult> weak = new ArrayList<>();
        for (DecodeResult r : in) {
            if (!isChinese(r) || r.consumed != full) continue;
            if (isWeakSentence(r, full)) weak.add(r); else solid.add(r);
        }
        DecodeResult top = !solid.isEmpty() ? solid.get(0)
                : (!weak.isEmpty() ? weak.get(0) : null);
        if (top == null) return in;
        int syllables = top.units.split("'").length;
        if (syllables <= 3) return in;
        final int keepFull = (syllables == 4) ? 2 : 1;

        Set<DecodeResult> keep = java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<DecodeResult, Boolean>());
        for (DecodeResult r : solid) { if (keep.size() < keepFull) keep.add(r); }
        for (DecodeResult r : weak) { if (keep.size() < keepFull) keep.add(r); }

        List<DecodeResult> lead = new ArrayList<>();   // kept real sentences, first
        List<DecodeResult> rest = new ArrayList<>(in.size());
        for (DecodeResult r : in) {
            boolean wholeInput = isChinese(r) && r.consumed == full;
            if (wholeInput && !keep.contains(r)) continue;       // dropped
            if (wholeInput && !isWeakSentence(r, full)) lead.add(r);
            else rest.add(r);
        }
        List<DecodeResult> out = new ArrayList<>(lead);
        out.addAll(rest);

        // [PD-V32] After the whole sentence come the prefixes of THAT sentence that end on one
        // of its own word boundaries, longest first: for 山外青山楼外楼 (山外 | 青山 | 楼外楼)
        // that is 山外青山, then 山外. Multi-word candidates that cut a word of the sentence
        // in half (山外青山楼外, 山外青山楼) are dropped: they are arbitrary stitched
        // prefixes that nobody wants and that mainstream input methods do not show.
        // Whether a candidate ends on a word boundary is decided by its word (token) ids:
        // its ids must be the first k ids of the sentence's ids.
        final int[] ref = !lead.isEmpty() ? lead.get(0).tokenIds : top.tokenIds;
        final boolean haveRef = ref != null && ref.length >= 2;
        final int leadCount = lead.size();
        List<DecodeResult> kept = new ArrayList<>(out.size());
        for (int i = 0; i < leadCount; i++) kept.add(out.get(i));
        List<Integer> slots = new ArrayList<>();
        List<DecodeResult> aligned = new ArrayList<>();
        List<DecodeResult> others = new ArrayList<>();
        for (int i = leadCount; i < out.size(); i++) {
            DecodeResult r = out.get(i);
            if (!isChinese(r)) { kept.add(r); continue; }          // keeps its slot
            boolean prefixOfSentence = haveRef && r.consumed < full
                    && r.tokenIds != null && r.tokenIds.length > 0
                    && isTokenPrefix(r.tokenIds, ref);
            // TEMPORARY EXPERIMENT: disable TokenID-prefix rejection.
            // Keep non-aligned multi-token candidates so their effect can be tested.
            // if (haveRef && r.tokenIds != null && r.tokenIds.length >= 2
            //         && !prefixOfSentence) continue;
            slots.add(kept.size());
            kept.add(r);
            if (prefixOfSentence) aligned.add(r); else others.add(r);
        }
        // Stable sorts (List.sort is a stable merge sort): longest first, engine order
        // among equals.
        aligned.sort((a, b) -> Integer.compare(b.consumed, a.consumed));
        others.sort((a, b) -> Integer.compare(b.consumed, a.consumed));
        int k = 0;
        for (DecodeResult r : aligned) kept.set(slots.get(k++), r);
        for (DecodeResult r : others) kept.set(slots.get(k++), r);
        return kept;
    }

    /** True when {@code ids} is the beginning of {@code ref} (at most as long). */
    private static boolean isTokenPrefix(int[] ids, int[] ref) {
        if (ids.length > ref.length) return false;
        for (int i = 0; i < ids.length; i++) if (ids[i] != ref[i]) return false;
        return true;
    }

    private static boolean isChinese(DecodeResult r) {
        return r.text != null && !r.text.isEmpty() && !isAscii(r.text)
                && r.units != null && !r.units.isEmpty();
    }

    // ===== ü spellings =====
    // The dictionary spells the ü syllables with v (lve, nve), the standard
    // spelling is lue / nue. Typed lue / nue is therefore handed to the engine
    // as lve / nve (and shown back as lue / nue); without this the engine
    // can only split "lue" into lu'e (so 掠过 / 略过 never appear).

    private static boolean isPinyinLike(List<String> tokens) {
        for (int i = 0; i < tokens.size(); i++) {
            String t = tokens.get(i);
            boolean last = (i == tokens.size() - 1);
            if (PinyinSyllables.isSyllable(t)) continue;
            if (last && PinyinSyllables.isSyllablePrefix(t)) continue;
            return false;
        }
        return !tokens.isEmpty();
    }

    /** Typed lue / nue -> dictionary lve / nve, only when the text is real pinyin. */
    static String aliasIn(String typed) {
        if (typed == null || (typed.indexOf("lue") < 0 && typed.indexOf("nue") < 0)) return typed;
        List<String> tokens = new ArrayList<>();
        List<String> seps = new ArrayList<>();
        PinyinSyllables.tokenize(typed, tokens, seps);
        if (!isPinyinLike(tokens)) return typed;      // e.g. the English word "blue"
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            String t = tokens.get(i);
            sb.append(t.equals("lue") ? "lve" : t.equals("nue") ? "nve" : t).append(seps.get(i));
        }
        return sb.toString();
    }

    /** Dictionary lve / nve -> standard lue / nue for display and further input. */
    static String unitsOut(String units) {
        if (units == null || (units.indexOf("lve") < 0 && units.indexOf("nve") < 0)) return units;
        String[] pieces = units.split("'", -1);
        for (int i = 0; i < pieces.length; i++) {
            if (pieces[i].equals("lve")) pieces[i] = "lue";
            else if (pieces[i].equals("nve")) pieces[i] = "nue";
        }
        return String.join("'", pieces);
    }

    private static DecodeResult[] aliasResultsOut(DecodeResult[] in) {
        DecodeResult[] out = null;
        for (int i = 0; i < in.length; i++) {
            String u = unitsOut(in[i].units);
            if (u != in[i].units) {
                if (out == null) out = in.clone();
                DecodeResult r = in[i];
                out[i] = new DecodeResult(r.text, u, r.consumed, r.tokenIds, r.score,
                        r.fuzzyMatchCount, r.fuzzyPenalty);
            }
        }
        return out == null ? in : out;
    }

    private static String[] aliasSyllablesOut(String[] in) {
        if (in == null) return null;
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        for (String s : in) seen.add(s.equals("lve") ? "lue" : s.equals("nve") ? "nue" : s);
        return seen.toArray(new String[0]);
    }

    private DecodeResult[] engSentence(String pinyin, int limit) {
        return aliasResultsOut(base.decodeSentence(aliasIn(pinyin), limit));
    }

    private DecodeResult[] engNum(String start, String digits, int limit) {
        return aliasResultsOut(base.decodeNumSentence(aliasIn(start), digits, limit));
    }

    // ===== Cleaner candidate lists =====

    /** Readings that must never be offered (text|pinyin). */
    private static final java.util.Set<String> BANNED_READINGS = new java.util.HashSet<>(
            java.util.Arrays.asList("便宜|bian'yi"));

    /** Drops banned (word, reading) pairs, e.g. 便宜 read as bian'yi. */
    static List<DecodeResult> dropBannedReadings(List<DecodeResult> in) {
        List<DecodeResult> out = null;
        for (int i = 0; i < in.size(); i++) {
            DecodeResult r = in.get(i);
            boolean banned = r.units != null
                    && BANNED_READINGS.contains(r.text + "|" + r.units.toLowerCase());
            if (banned && out == null) out = new ArrayList<>(in.subList(0, i));
            if (!banned && out != null) out.add(r);
        }
        return out == null ? in : out;
    }

    /**
     * Keep abbreviated readings for a single dictionary entry (a character
     * or word), but reject them when the candidate is stitched from multiple
     * dictionary entries. This preserves useful word-level initials while
     * preventing initials from generating phrases and sentences.
     */
    static List<DecodeResult> dropAbbreviations(List<DecodeResult> in) {
        List<DecodeResult> out = new ArrayList<>(in.size());
        for (DecodeResult r : in) {
            if (isChinese(r) && isMultiTokenComposition(r)
                    && usesAbbreviation(r.units)) continue;
            out.add(r);
        }
        return out;
    }

    /**
     * Native decoding records one TokenID per dictionary entry. A single
     * multi-syllable word therefore remains eligible for abbreviation;
     * only paths composed from two or more entries are phrase/sentence paths.
     */
    private static boolean isMultiTokenComposition(DecodeResult r) {
        return r.tokenIds != null && r.tokenIds.length > 1;
    }

    private static boolean usesAbbreviation(String units) {
        String[] pieces = units.split("'");
        for (int i = 0; i < pieces.length; i++) {
            boolean last = (i == pieces.length - 1);
            if (isCompleteSyllableOrFuzzyVariant(pieces[i])) continue;
            if (last && PinyinSyllables.isSyllablePrefix(pieces[i])) continue;
            return true;
        }
        return false;
    }

    /**
     * A manually selected T9 spelling can be non-standard while still resolving
     * to a complete dictionary syllable through fuzzy pinyin (for example,
     * len -> leng). FuzzyPinyinDecoder restores the user's spelling in
     * DecodeResult.units, so abbreviation filtering must accept that spelling.
     */
    private static boolean isCompleteSyllableOrFuzzyVariant(String piece) {
        if (PinyinSyllables.isSyllable(piece)) return true;
        for (FuzzyVariant variant : FuzzyPinyinEngine.expandPinyin(piece)) {
            if (PinyinSyllables.isSyllable(variant.value)) return true;
        }
        return false;
    }
    /**
     * With a clean best sentence of four or more syllables, the words offered
     * for its first part must follow its syllable boundaries; words that cut
     * the same keys differently (e.g. 余泱漪 for wu'wang'zhi'zai) are noise.
     */
    /**
     * [PD-V31] Mainstream input methods keep words from every segmentation in the candidate
     * list (xi'an / xian, ...). Hiding them is off by default; set to true to restore the
     * old "follow the best sentence's syllable boundaries" behaviour.
     */
    static final boolean RESTRICT_TO_TOP_SEGMENTATION = false;

    static List<DecodeResult> restrictToTopSegmentation(List<DecodeResult> in) {
        if (!RESTRICT_TO_TOP_SEGMENTATION) return in;
        int full = 0;
        for (DecodeResult r : in) if (isChinese(r)) full = Math.max(full, r.consumed);
        if (full <= 0) return in;
        DecodeResult top = null;
        for (DecodeResult r : in) {
            if (isChinese(r) && r.consumed == full && !isWeakSentence(r, full)) { top = r; break; }
        }
        if (top == null) return in;
        String[] pieces = top.units.split("'");
        if (pieces.length < 4) return in;
        for (String p : pieces) {
            if (!PinyinSyllables.isSyllable(p)) return in;
        }
        java.util.Set<Integer> boundaries = new java.util.HashSet<>();
        int sum = 0;
        for (String p : pieces) { sum += p.length(); boundaries.add(sum); }
        if (sum != full) return in; // typed separators etc.: leave it alone
        List<DecodeResult> out = new ArrayList<>(in.size());
        for (DecodeResult r : in) {
            if (isChinese(r) && r.consumed < full && !boundaries.contains(r.consumed)) continue;
            out.add(r);
        }
        return out;
    }

    // ===== Merge =====

    private DecodeResult[] finish(List<DecodeResult> merged) {
        List<DecodeResult> weighted = pronunciationWeights.apply(merged);
        return tuning.apply(weighted).toArray(new DecodeResult[0]);
    }

    /**
     * The best-scoring head (full-sentence result) of any source leads;
     * everything else follows ordered by engine score, de-duplicated.
     */
    static List<DecodeResult> merge(DecodeResult[] orig, List<DecodeResult> extras) {
        List<DecodeResult> origList = new ArrayList<>(Arrays.asList(orig));
        if (extras.isEmpty()) return origList;
        Map<String, DecodeResult> best = new HashMap<>();
        List<String> order = new ArrayList<>();
        List<DecodeResult> all = new ArrayList<>(origList);
        all.addAll(extras);
        DecodeResult head = null;
        for (DecodeResult r : all) {
            if (r.text == null || r.text.isEmpty()) continue;
            String key = r.text + "\u0001" + r.consumed;
            DecodeResult old = best.get(key);
            if (old == null) { best.put(key, r); order.add(key); }
            else if (r.score > old.score) best.put(key, r);
        }
        // Heads: first result of each source (orig first, then extras).
        List<DecodeResult> heads = new ArrayList<>();
        if (!origList.isEmpty()) heads.add(origList.get(0));
        for (DecodeResult e : extras) {
            if (e.consumed == fullLength(extras, e)) heads.add(e);
        }
        for (DecodeResult h : heads) {
            if (head == null || h.score > head.score) head = h;
        }
        List<DecodeResult> rest = new ArrayList<>();
        for (String k : order) rest.add(best.get(k));
        final DecodeResult lead = head;
        List<DecodeResult> out = new ArrayList<>(rest.size());
        if (lead != null) {
            DecodeResult chosen = best.get(lead.text + "\u0001" + lead.consumed);
            out.add(chosen != null ? chosen : lead);
            rest.remove(chosen != null ? chosen : lead);
        }
        // Stable sort keeps the engine's own order for equal scores.
        Collections.sort(rest, (a, b) -> Float.compare(b.score, a.score));
        out.addAll(rest);
        return out;
    }

    /** Longest consumed length among results (the full-input sentence). */
    private static int fullLength(List<DecodeResult> list, DecodeResult any) {
        int max = 0;
        for (DecodeResult r : list) max = Math.max(max, r.consumed);
        return max;
    }

    @Override
    public void setBlockedTexts(String[] texts) {
        base.setBlockedTexts(texts);
    }
}
