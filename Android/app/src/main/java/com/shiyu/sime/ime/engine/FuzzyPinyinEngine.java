package com.shiyu.sime.ime.engine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java fuzzy-pinyin variant generator. It does not access the dictionary,
 * rank candidates, or depend on Android classes, so it can be unit tested alone.
 */
public final class FuzzyPinyinEngine {
    public static final int MAX_VARIANTS = 24;
    private static final int MAX_SINGLE_VARIANTS = 12;
    private static volatile boolean enabled = true;
    private static volatile int categoryMask = FuzzyPinyinRules.ALL_CATEGORIES_MASK;

    public static void setEnabled(boolean value) {
        enabled = value;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setCategoryMask(int mask) {
        categoryMask = mask & FuzzyPinyinRules.ALL_CATEGORIES_MASK;
    }

    public static int getCategoryMask() {
        return categoryMask;
    }

    private static final List<String> SYLLABLES;
    private static final Set<String> PINYIN_SYLLABLE_KEYS;
    private static final Set<String> T9_SYLLABLE_KEYS;
    private static final Map<String, String> T9_KEYS_BY_SYLLABLE;

    static {
        SYLLABLES = Collections.unmodifiableList(
                new ArrayList<>(PinyinSyllables.allSyllables()));
        Set<String> pinyinKeys = new HashSet<>(SYLLABLES);
        Set<String> t9Keys = new HashSet<>();
        Map<String, String> t9BySyllable = new java.util.HashMap<>();
        for (String syllable : SYLLABLES) {
            String digits = encodeT9(syllable);
            if (!digits.isEmpty()) {
                t9Keys.add(digits);
                t9BySyllable.put(syllable, digits);
            }
        }
        PINYIN_SYLLABLE_KEYS = Collections.unmodifiableSet(pinyinKeys);
        T9_SYLLABLE_KEYS = Collections.unmodifiableSet(t9Keys);
        T9_KEYS_BY_SYLLABLE = Collections.unmodifiableMap(t9BySyllable);
    }

    private FuzzyPinyinEngine() {}

    /** Generate single-rule and composite variants for a full-pinyin string. */
    public static List<FuzzyVariant> expandPinyin(String input) {
        return expand(input, false);
    }

    /** Generate single-rule and composite variants for a T9 digit string. */
    public static List<FuzzyVariant> expandT9(String digits) {
        return expand(digits, true);
    }

    /**
     * Return enabled fuzzy source syllables whose T9 codes match the beginning
     * of the current digit group. This supplements the left syllable strip
     * independently of whether native decoding returned a Hanzi candidate.
     */
    public static List<String> matchingT9SourceSyllables(String digits) {
        if (!enabled || digits == null || digits.isEmpty()) {
            return Collections.emptyList();
        }
        LinkedHashSet<String> matches = new LinkedHashSet<>();
        int mask = categoryMask;
        for (FuzzyPinyinRules.Rule rule : FuzzyPinyinRules.all()) {
            if ((mask & (1 << rule.category)) == 0) continue;
            if (!PINYIN_SYLLABLE_KEYS.contains(rule.to)) continue;
            String sourceCode = encodeT9(rule.from);
            if (!sourceCode.isEmpty() && sourceCode.length() <= digits.length()
                    && digits.startsWith(sourceCode)) {
                matches.add(rule.from);
            }
        }
        return new ArrayList<>(matches);
    }

    private static List<FuzzyVariant> expand(String input, boolean t9) {
        if (!enabled || input == null || input.isEmpty()) return Collections.emptyList();
        LinkedHashMap<String, FuzzyVariant> unique = new LinkedHashMap<>();
        int chunkStart = 0;
        for (int i = 0; i <= input.length(); i++) {
            if (i != input.length() && input.charAt(i) != '\'') continue;
            if (i > chunkStart) {
                String chunk = input.substring(chunkStart, i);
                addChunkVariants(input, chunk, chunkStart, t9, unique);
            }
            chunkStart = i + 1;
        }
        List<FuzzyVariant> singles = new ArrayList<>(unique.values());
        addCombinations(input, singles, 0, new ArrayList<FuzzyVariant>(), unique);
        return new ArrayList<>(unique.values());
    }

    private static void addChunkVariants(String original, String chunk, int offset,
                                         boolean t9,
                                         LinkedHashMap<String, FuzzyVariant> out) {
        Set<String> syllableKeys = t9 ? T9_SYLLABLE_KEYS : PINYIN_SYLLABLE_KEYS;
        int n = chunk.length();
        boolean[] prefix = new boolean[n + 1];
        boolean[] suffix = new boolean[n + 1];
        prefix[0] = true;
        for (int i = 0; i < n; i++) {
            if (!prefix[i]) continue;
            for (String k : syllableKeys) {
                if (chunk.startsWith(k, i)) prefix[i + k.length()] = true;
            }
        }
        // The final syllable may still be in progress while the user types.
        // Earlier syllables must be complete; only the suffix may be a prefix.
        suffix[n] = true;
        for (int i = n - 1; i >= 0; i--) {
            String remainder = chunk.substring(i);
            for (String k : syllableKeys) {
                if (k.startsWith(remainder)) {
                    suffix[i] = true;
                    break;
                }
                if (chunk.startsWith(k, i) && suffix[i + k.length()]) {
                    suffix[i] = true;
                }
            }
        }

        // Collect variants separately for each fuzzy rule first. The previous
        // rule-first traversal could let en/eng consume all eight slots before
        // in/ing was considered, making results depend on rule declaration
        // order rather than giving each enabled fuzzy pair a fair chance.
        List<List<Map.Entry<String, FuzzyVariant>>> byRule = new ArrayList<>();
        for (FuzzyPinyinRules.Rule rule : FuzzyPinyinRules.all()) {
            if ((categoryMask & (1 << rule.category)) == 0) continue;
            LinkedHashMap<String, FuzzyVariant> ruleVariants = new LinkedHashMap<>();
            // Each setting is an explicit source-to-target mapping. Do not
            // infer additional spellings from matching finals (for example,
            // cheng->chen is not enabled by the explicit geng->gen rule).
            String sourceSyllable = rule.from;
            String targetSyllable = rule.to;
            if (!PINYIN_SYLLABLE_KEYS.contains(targetSyllable)) continue;
            String from = key(sourceSyllable, t9);
            String to = key(targetSyllable, t9);
            if (from.isEmpty() || to.isEmpty()) continue;
                for (int i = 0; i + from.length() <= n; i++) {
                    int end = i + from.length();
                    if (!prefix[i] || !suffix[end] || !chunk.startsWith(from, i)) continue;
                    FuzzyVariant variant = new FuzzyVariant(original,
                            offset + i, offset + end, to, sourceSyllable,
                            targetSyllable, rule.id);
                    if (!variant.value.equals(original)) {
                        // T9 digit strings can represent different pinyin
                        // syllables (e.g. xing and ying). Keep distinct
                        // source/target mappings even when their query digits
                        // are identical; the decoded units identify the right one.
                        String variantKey = variant.value + "\u0001" + (offset + i)
                                + "\u0001" + sourceSyllable + "\u0001" + targetSyllable;
                        ruleVariants.putIfAbsent(variantKey, variant);
                    }
                }
            }
            byRule.add(new ArrayList<>(ruleVariants.entrySet()));
        }

        // Round-robin across rule families, but cap distinct query strings,
        // not mapping variants. In T9, different pinyin syllables can share
        // exactly the same digit query (for example xing->xin and ying->yin).
        // Keep every source/target mapping for an admitted query so the decoder
        // can validate the returned pinyin units and select the correct one.
        // The decoder caches by variant.value, so these extra mappings do not
        // cause extra native queries.
        Set<String> selectedQueries = new HashSet<>();
        for (FuzzyVariant existing : out.values()) {
            selectedQueries.add(existing.value);
        }

        int maxRounds = 0;
        for (List<Map.Entry<String, FuzzyVariant>> ruleVariants : byRule) {
            maxRounds = Math.max(maxRounds, ruleVariants.size());
        }
        for (int round = 0; round < maxRounds; round++) {
            for (List<Map.Entry<String, FuzzyVariant>> ruleVariants : byRule) {
                if (round >= ruleVariants.size()) continue;
                Map.Entry<String, FuzzyVariant> entry = ruleVariants.get(round);
                String query = entry.getValue().value;
                if (!selectedQueries.contains(query)
                        && selectedQueries.size() >= MAX_SINGLE_VARIANTS) {
                    continue;
                }
                if (!out.containsKey(entry.getKey())) {
                    out.put(entry.getKey(), entry.getValue());
                    selectedQueries.add(query);
                }
            }
        }
    }

 
    /** Add composite queries so separate fuzzy syllables can match in one decode. */
    private static void addCombinations(String original, List<FuzzyVariant> singles,
                                        int start, List<FuzzyVariant> chosen,
                                        LinkedHashMap<String, FuzzyVariant> out) {
        if (out.size() >= MAX_VARIANTS) return;
        for (int i = start; i < singles.size() && out.size() < MAX_VARIANTS; i++) {
            FuzzyVariant next = singles.get(i);
            List<FuzzyVariant> combinedParts = new ArrayList<>(chosen);
            combinedParts.add(next);
            if (combinedParts.size() >= 2) {
                FuzzyVariant combined = FuzzyVariant.combine(original, combinedParts);
                if (combined != null && !combined.value.equals(original)) {
                    String key = combined.value + "\\u0001" + combined.ruleId;
                    out.putIfAbsent(key, combined);
                }
            }
            if (i + 1 < singles.size() && out.size() < MAX_VARIANTS) {
                chosen.add(next);
                addCombinations(original, singles, i + 1, chosen, out);
                chosen.remove(chosen.size() - 1);
            }
        }
    }

    private static String key(String syllable, boolean t9) {
        if (!t9) return syllable;
        return encodeT9(syllable);
    }

    private static String encodeT9(String syllable) {
        StringBuilder out = new StringBuilder(syllable.length());
        for (int i = 0; i < syllable.length(); i++) {
            char c = syllable.charAt(i);
            if (c >= 'a' && c <= 'c') out.append('2');
            else if (c >= 'd' && c <= 'f') out.append('3');
            else if (c >= 'g' && c <= 'i') out.append('4');
            else if (c >= 'j' && c <= 'l') out.append('5');
            else if (c >= 'm' && c <= 'o') out.append('6');
            else if (c >= 'p' && c <= 's') out.append('7');
            else if (c >= 't' && c <= 'v') out.append('8');
            else if (c >= 'w' && c <= 'z') out.append('9');
            else return "";
        }
        return out.toString();
    }
}
