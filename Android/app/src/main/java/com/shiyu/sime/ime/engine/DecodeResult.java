package com.shiyu.sime.ime.engine;

/**
 * Strongly-typed decode result returned by the native engine.
 */
public final class DecodeResult {
    public final String text;
    public final String units;
    public final int consumed;
    public final int[] tokenIds;
    /** Engine score, larger is better (log-probability scale). */
    public final float score;
    /** Number of fuzzy-pinyin substitutions used to retrieve this candidate. */
    public final int fuzzyMatchCount;
    /** Total score penalty applied by the fuzzy-pinyin layer. */
    public final float fuzzyPenalty;

    public DecodeResult(String text, String units, int consumed) {
        this(text, units, consumed, EMPTY_IDS);
    }

    public DecodeResult(String text, String units, int consumed, int[] tokenIds) {
        this(text, units, consumed, tokenIds, 0f, 0, 0f);
    }

    public DecodeResult(String text, String units, int consumed, int[] tokenIds,
                        float score) {
        this(text, units, consumed, tokenIds, score, 0, 0f);
    }

    /** True only for long-T9 experiment candidates appended after normal Java ranking. */
    public final boolean experimentalExtra;

    public DecodeResult(String text, String units, int consumed, int[] tokenIds,
                        float score, int fuzzyMatchCount, float fuzzyPenalty) {
        this(text, units, consumed, tokenIds, score, fuzzyMatchCount, fuzzyPenalty, false);
    }

    public DecodeResult(String text, String units, int consumed, int[] tokenIds,
                        float score, int fuzzyMatchCount, float fuzzyPenalty,
                        boolean experimentalExtra) {
        this.score = score;
        this.text = text;
        this.units = units;
        this.consumed = consumed;
        this.tokenIds = tokenIds == null ? EMPTY_IDS : tokenIds;
        this.fuzzyMatchCount = fuzzyMatchCount;
        this.fuzzyPenalty = fuzzyPenalty;
        this.experimentalExtra = experimentalExtra;
    }

    private static final int[] EMPTY_IDS = new int[0];
}
