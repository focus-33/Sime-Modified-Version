package com.shiyu.sime.ime.engine;

/**
 * Decoder abstraction consumed by {@link com.shiyu.sime.ime.InputKernel}.
 *
 * <p>This interface keeps the kernel decoupled from the Android-specific
 * {@link com.shiyu.sime.SimeEngine} so that kernel logic can be unit tested
 * on a plain JVM with a stub implementation.
 *
 * <p>Both decode methods return at most {@code limit} extra full-sentence
 * candidates beyond the top one. An implementation that is not yet ready
 * (engine still loading, resources missing) should return an empty array
 * rather than {@code null}.
 */
public interface Decoder {

    /**
     * QWERTY path: decode a pinyin letter string (optionally containing
     * {@code '} separators) to a list of hanzi candidates.
     */
    DecodeResult[] decodeSentence(String pinyin, int limit);

    /**
     * Num-key (T9 / nine-key) path: decode a digit string whose first
     * portion may already have been committed to letters via pinyin /
     * fallback picks.
     */
    DecodeResult[] decodeNumSentence(String startLetters, String digits, int limit);

    /** Independent stroke-code lookup scored by the native language model. */
    default DecodeResult[] decodeStrokeCandidates(String code, int[] contextIds) {
        return new DecodeResult[0];
    }

    /** Selected positions use exact IDs; remaining digit positions stay fuzzy. */
    default DecodeResult[] decodeStrokeCandidates(String code, int[] selectedIds, int[] contextIds) {
        return decodeStrokeCandidates(code, contextIds);
    }

    default java.util.List<StrokeIndex.StrokeOption> strokeOptionsForKey(
            char key, String prefix, int[] selectedIds) {
        return java.util.Collections.emptyList();
    }

    /** All stroke names represented by a key, ordered by corpus frequency. */
    default String strokeNamesForKey(char key) {
        return "";
    }

    /** Prefix-aware stroke ranking; test decoders retain the global fallback. */
    default String strokeNamesForKey(char key, String prefix) {
        return strokeNamesForKey(key);
    }

    /** Contextual next-token predictions used by stroke-mode associations. */
    default DecodeResult[] nextTokens(int[] contextIds, int limit) {
        return new DecodeResult[0];
    }

    /** Cached full-input lattice candidates for a confirmed pinyin run; null on cache miss. */
    default DecodeResult[] decodeManualRunFromCache(String joinedRun) { return null; }

    /**
     * Prefix completion: return tokens starting with {@code prefix},
     * sorted by unigram score.
     *
     * @param prefix  the prefix to search for
     * @param limit   max number of results
     * @param enOnly  when true, only the English DAT is searched
     */
    DecodeResult[] getTokens(String prefix, int limit, boolean enOnly);

    /**
     * Return legal pinyin syllables whose T9 spelling consumes a prefix of
     * {@code digits}. Results are used only for the T9 pinyin-alt strip.
     */
    String[] t9PinyinSyllables(String digits, int limit);

    /** Max context tokens accepted by the language model (n-gram order minus 1). */
    int contextSize();

    /**
     * Records a single user pick into the user-history LM. Implementations
     * may throttle disk writes; pair with {@link #flushUserSentence()}
     * at session boundaries. Default no-op so test stubs don't have to
     * implement learning.
     */
    default void learnUserSentence(int[] context, int[] tokens) {}

    /** Persist any pending user-history learns to disk. Default no-op. */
    default void flushUserSentence() {}

    /**
     * Character count of each dictionary token id, so the word boundaries of a decoded
     * sentence can be found from its {@code tokenIds}. Null when unknown.
     */
    default int[] tokenCharCounts(int[] tokenIds) { return null; }

    /** UTF-8 dictionary text for each token id, or null when unavailable. */
    default String[] tokenTexts(int[] tokenIds) { return null; }

    /** Release transient native decode results at an input-session boundary. */
    default void clearTransientResults() {}

    /**
     * Called with every string the IME commits to the host. Used to lift
     * the block on a word the user has typed out by hand. Default no-op.
     */
    default void onUserCommit(String text) {}

    /**
     * Best-guess pinyin (apostrophe separated) for a run of nine-key
     * digits, used only to show letters instead of digits in the preedit.
     * Default: the top full decode; empty when nothing matches.
     */
    default String bestNumUnits(String digits) {
        DecodeResult[] r = decodeNumSentence("", digits, 0);
        return (r.length > 0 && r[0].units != null) ? r[0].units : "";
    }

    /** Replace the text blocklist used by candidate tuning. */
    default void setBlockedTexts(String[] texts) {
    }
}
