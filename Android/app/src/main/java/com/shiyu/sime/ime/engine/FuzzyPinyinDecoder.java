package com.shiyu.sime.ime.engine;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Adds fuzzy-pinyin retrieval around an existing Decoder. Composite variants
 * may replace several syllables; exact and fuzzy results share one score order.
 */
public final class FuzzyPinyinDecoder implements Decoder {
    
    private static final int MAX_T9_QUERIES = 24;
    /** Native T9 lattice handles all enabled fuzzy categories in one decode. */
    static volatile boolean nativeT9Fuzzy = true;
    private final Decoder base;

    public FuzzyPinyinDecoder(Decoder base) {
        if (base == null) throw new IllegalArgumentException("base decoder is required");
        this.base = base;
    }

    @Override
    public DecodeResult[] decodeSentence(String pinyin, int limit) {
        DecodeResult[] exact = safe(base.decodeSentence(pinyin, limit));
        if (pinyin == null || pinyin.isEmpty()) return exact;
        List<FuzzyVariant> variants = FuzzyPinyinEngine.expandPinyin(pinyin);
        return appendFuzzy(exact, variants,
                variant -> base.decodeSentence(variant.value, limit),
                r -> r.consumed);
    }

    @Override
    public DecodeResult[] decodeStrokeCandidates(String code, int[] contextIds) {
        return base.decodeStrokeCandidates(code, contextIds);
    }

    @Override
    public String strokeNamesForKey(char key) {
        return base.strokeNamesForKey(key);
    }

    @Override
    public DecodeResult[] decodeManualRunFromCache(String joinedRun) {
        if (joinedRun == null || joinedRun.isEmpty()) return new DecodeResult[0];

        DecodeResult[] exactRaw = base.decodeManualRunFromCache(joinedRun);
        // A cache miss is not an empty dictionary result. Resolve the confirmed
        // pinyin run through the normal full-pinyin path instead of routing it
        // through the T9 prefix/digit API (which may return no result when the
        // digit suffix is empty).
        DecodeResult[] exact = exactRaw == null
                ? safe(base.decodeSentence(joinedRun, 0))
                : safe(exactRaw);

        List<DecodeResult> fuzzy = new ArrayList<>();
        Set<String> exactKeys = keys(exact);
        Map<String, DecodeResult> best = new LinkedHashMap<>();
        Map<String, FuzzyOrigin> origins = new HashMap<>();
        for (FuzzyVariant variant : FuzzyPinyinEngine.expandPinyin(joinedRun)) {
            DecodeResult[] cached = base.decodeManualRunFromCache(variant.value);
            DecodeResult[] found = cached == null ? new DecodeResult[0] : safe(cached);
            // A cache miss or cached empty result is not proof that the
            // transformed reading has no candidates. Query its pinyin directly.
            if (found.length == 0) {
                found = safe(base.decodeSentence(variant.value, 0));
            }
            collectMappedStart(found, variant, exactKeys, best, origins);
        }
        fuzzy.addAll(best.values());
        fuzzy.sort((a, b) -> Float.compare(b.score, a.score));
        return mergeExactAndFuzzy(exact, fuzzy, origins);
    }

    @Override
    public DecodeResult[] decodeNumSentence(String startLetters, String digits, int limit) {
        String start = startLetters == null ? "" : startLetters;
        String nums = digits == null ? "" : digits;
        DecodeResult[] exact = safe(base.decodeNumSentence(start, nums, limit));
        if (start.isEmpty() && nums.isEmpty()) return exact;

        List<DecodeResult> fuzzy = new ArrayList<>();
        Set<String> exactKeys = keys(exact);
        Map<String, DecodeResult> best = new HashMap<>();
        Map<String, FuzzyOrigin> origins = new HashMap<>();

        // T9 syllables already selected in the letter strip: transform only
        // that explicit prefix, leaving the still-ambiguous digit suffix intact.
        int queries = 0;
        int startUnitsLength = start.replace("'", "").length();
        List<FuzzyVariant> startVariants = FuzzyPinyinEngine.expandPinyin(start);
        for (FuzzyVariant v : startVariants) {
            if (queries++ >= MAX_T9_QUERIES) {
                break;
            }
            DecodeResult[] found = safe(base.decodeNumSentence(v.value, nums, limit));
            collectMappedStart(found, v, exactKeys, best, origins);
        }

        // Unselected T9 digits: syllable boundaries are inferred only when the
        // complete digit chunk can be segmented into legal pinyin syllables.
        Map<String, DecodeResult[]> t9QueryCache = new HashMap<>();
        int prefixUnitsLength = startUnitsLength;
        List<FuzzyVariant> t9Variants = nativeT9Fuzzy
                ? java.util.Collections.<FuzzyVariant>emptyList()
                : FuzzyPinyinEngine.expandT9(nums);
        for (FuzzyVariant v : t9Variants) {
            DecodeResult[] found = t9QueryCache.get(v.value);
            if (found == null) {
                if (queries >= MAX_T9_QUERIES) {
                    break;
                }
                found = safe(base.decodeNumSentence(start, v.value, limit));
                t9QueryCache.put(v.value, found);
                queries++;
            }
            collectMappedDigits(found, v, start.length(), prefixUnitsLength,
                    exactKeys, best, origins);
        }

        fuzzy.addAll(best.values());
        fuzzy.sort((a, b) -> Float.compare(b.score, a.score));
        DecodeResult[] merged = mergeExactAndFuzzy(exact, fuzzy, origins);
        return merged;
    }

    private interface VariantQuery {
        DecodeResult[] decode(FuzzyVariant variant);
    }

    private interface ConsumedReader {
        int get(DecodeResult result);
    }

    private DecodeResult[] appendFuzzy(DecodeResult[] exact, List<FuzzyVariant> variants,
                                       VariantQuery query, ConsumedReader consumedReader) {
        if (variants.isEmpty()) return exact;
        Set<String> exactKeys = keys(exact);
        Map<String, DecodeResult> best = new HashMap<>();
        Map<String, FuzzyOrigin> origins = new HashMap<>();
        for (FuzzyVariant variant : variants) {
            DecodeResult[] found = safe(query.decode(variant));
            for (DecodeResult r : found) {
                int mapped = variant.mapConsumed(consumedReader.get(r));
                addFuzzy(r, mapped, variant, 0, 0, true, exactKeys, best, origins);
            }
        }
        List<DecodeResult> fuzzy = new ArrayList<>(best.values());
        fuzzy.sort((a, b) -> Float.compare(b.score, a.score));
        return mergeExactAndFuzzy(exact, fuzzy, origins);
    }

    private static void collectMappedStart(DecodeResult[] found, FuzzyVariant variant,
                                           Set<String> exactKeys,
                                           Map<String, DecodeResult> best,
                                           Map<String, FuzzyOrigin> origins) {
        for (DecodeResult r : found) {
            addFuzzy(r, variant.mapConsumed(r.consumed), variant, 0, 0, true, exactKeys, best, origins);
        }
    }

    private static void collectMappedDigits(DecodeResult[] found, FuzzyVariant variant,
                                            int prefixLength, int prefixUnitsLength,
                                            Set<String> exactKeys,
                                            Map<String, DecodeResult> best,
                                            Map<String, FuzzyOrigin> origins) {
        for (DecodeResult r : found) {
            int mapped;
            if (r.consumed <= prefixLength) {
                mapped = r.consumed;
            } else {
                int mappedDigits = variant.mapConsumed(r.consumed - prefixLength);
                mapped = mappedDigits < 0 ? -1 : prefixLength + mappedDigits;
            }
            // T9 variants change digit lengths, but the native decoder
            // returns pinyin-letter units. Restore the original syllable
            // spelling there as well, offset past any fixed letter prefix.
            addFuzzy(r, mapped, variant, prefixUnitsLength, prefixLength,
                    true, exactKeys, best, origins);
        }
    }

    private static void addFuzzy(DecodeResult r, int mappedConsumed,
                                 FuzzyVariant variant, int unitsOffset, int consumedOffset,
                                 boolean restoreUnits,
                                 Set<String> exactKeys, Map<String, DecodeResult> best,
                                 Map<String, FuzzyOrigin> origins) {
        if (r == null || r.text == null || r.text.isEmpty() || mappedConsumed <= 0) return;
        String key = r.text + "\u0001" + mappedConsumed;
        if (exactKeys.contains(key)) return;
        if (restoreUnits && variant.coversChangedSyllable(mappedConsumed, consumedOffset)
                && !variant.matchesTargetUnits(r.units, unitsOffset)) {
            // A T9 query can be shared by distinct pinyin readings. Do not
            // attach a result to the wrong fuzzy mapping merely because its
            // digit query is identical.
            return;
        }
        String candidateUnits = restoreUnits
                ? variant.restoreUnits(r.units, unitsOffset) : r.units;
        DecodeResult candidate = new DecodeResult(r.text, candidateUnits, mappedConsumed,
                r.tokenIds, r.score, variant.matchCount(), 0f);
        DecodeResult old = best.get(key);
        if (old == null || candidate.score > old.score) {
            best.put(key, candidate);
            origins.put(key, new FuzzyOrigin(variant, consumedOffset));
        }
    }

    private static final class FuzzyOrigin {
        final FuzzyVariant variant;
        final int consumedOffset;
        FuzzyOrigin(FuzzyVariant variant, int consumedOffset) {
            this.variant = variant;
            this.consumedOffset = consumedOffset;
        }
    }

    /** Merge exact and fuzzy results into one score-ordered candidate pool. */
    private static DecodeResult[] mergeExactAndFuzzy(DecodeResult[] exact,
                                                       List<DecodeResult> fuzzy,
                                                       Map<String, FuzzyOrigin> origins) {
        Map<String, DecodeResult> unique = new LinkedHashMap<>();
        for (DecodeResult result : exact) {
            if (result == null || result.text == null) continue;
            unique.put(result.text + "\u0001" + result.consumed, result);
        }
        for (DecodeResult result : fuzzy) {
            if (result == null || result.text == null) continue;
            String key = result.text + "\u0001" + result.consumed;
            DecodeResult old = unique.get(key);
            if (old == null || result.score > old.score) unique.put(key, result);
        }
        List<DecodeResult> merged = new ArrayList<>(unique.values());
        merged.sort((a, b) -> Float.compare(b.score, a.score));
        return merged.toArray(new DecodeResult[0]);
    }

    private static Set<String> keys(DecodeResult[] results) {
        Set<String> out = new HashSet<>();
        for (DecodeResult r : results) {
            if (r != null && r.text != null) out.add(r.text + "\u0001" + r.consumed);
        }
        return out;
    }

    private static DecodeResult[] safe(DecodeResult[] results) {
        return results == null ? new DecodeResult[0] : results;
    }

    @Override public DecodeResult[] nextTokens(int[] contextIds, int limit) {
        return safe(base.nextTokens(contextIds, limit));
    }

    @Override public DecodeResult[] getTokens(String prefix, int limit, boolean enOnly) {
        return safe(base.getTokens(prefix, limit, enOnly));
    }
    @Override public String[] t9PinyinSyllables(String digits, int limit) {
        String[] r = base.t9PinyinSyllables(digits, limit);
        return r == null ? new String[0] : r;
    }
    @Override public int contextSize() { return base.contextSize(); }
    @Override public void learnUserSentence(int[] context, int[] tokens) {
        base.learnUserSentence(context, tokens);
    }
    @Override public void flushUserSentence() { base.flushUserSentence(); }
    @Override public int[] tokenCharCounts(int[] tokenIds) {
        return base.tokenCharCounts(tokenIds);
    }
    @Override public String[] tokenTexts(int[] tokenIds) {
        return base.tokenTexts(tokenIds);
    }
    @Override public void clearTransientResults() { base.clearTransientResults(); }
    @Override public void onUserCommit(String text) { base.onUserCommit(text); }
    @Override public String bestNumUnits(String digits) { return base.bestNumUnits(digits); }

    @Override
    public void setBlockedTexts(String[] texts) {
        base.setBlockedTexts(texts);
    }
}
