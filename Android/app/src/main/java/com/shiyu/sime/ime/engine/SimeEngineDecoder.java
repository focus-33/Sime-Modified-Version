package com.shiyu.sime.ime.engine;

import com.shiyu.sime.SimeEngine;

/**
 * Adapts {@link SimeEngine} (which returns {@link DecodeResult} arrays
 * directly from JNI) to the {@link Decoder} interface consumed by
 * {@link com.shiyu.sime.ime.InputKernel}.
 */
public final class SimeEngineDecoder implements Decoder {

    private final SimeEngine engine;

    public SimeEngineDecoder(SimeEngine engine) {
        this.engine = engine;
    }

    @Override
    public DecodeResult[] decodeSentence(String pinyin, int limit) {
        if (!engine.isReady()) return new DecodeResult[0];
        return engine.decodeSentence(pinyin, limit);
    }

    @Override
    public DecodeResult[] decodeNumSentence(String startLetters, String digits, int limit) {
        if (!engine.isReady()) return new DecodeResult[0];
        return engine.decodeNumSentence(startLetters, digits, limit);
    }

    @Override
    public DecodeResult[] decodeStrokeCandidates(String code, int[] contextIds) {
        if (!engine.isReady()) return new DecodeResult[0];
        return engine.scoreStrokeCandidates(code, contextIds);
    }

    @Override
    public DecodeResult[] decodeStrokeCandidates(String code, int[] selectedIds, int[] contextIds) {
        if (!engine.isReady()) return new DecodeResult[0];
        return engine.scoreStrokeCandidates(code, selectedIds, contextIds);
    }

    @Override
    public java.util.List<StrokeIndex.StrokeOption> strokeOptionsForKey(
            char key, String prefix, int[] selectedIds) {
        return engine.isReady() ? engine.strokeOptionsForKey(key, prefix, selectedIds)
                : java.util.Collections.emptyList();
    }

    @Override
    public String strokeNamesForKey(char key) {
        return engine.isReady() ? engine.strokeNamesForKey(key) : "";
    }

    @Override
    public String strokeNamesForKey(char key, String prefix) {
        return engine.isReady() ? engine.strokeNamesForKey(key, prefix) : "";
    }

    @Override
    public DecodeResult[] decodeManualRunFromCache(String joinedRun) {
        if (!engine.isReady()) return null;
        return engine.decodeManualRunFromCache(joinedRun);
    }

    @Override
    public DecodeResult[] nextTokens(int[] contextIds, int limit) {
        if (!engine.isReady()) return new DecodeResult[0];
        return engine.nextTokens(contextIds, limit);
    }

    @Override
    public DecodeResult[] getTokens(String prefix, int limit, boolean enOnly) {
        if (!engine.isReady()) return new DecodeResult[0];
        return engine.getTokens(prefix, limit, enOnly);
    }

    @Override
    public String[] t9PinyinSyllables(String digits, int limit) {
        if (!engine.isReady()) return new String[0];
        return engine.t9PinyinSyllables(digits, limit);
    }

    @Override
    public int contextSize() {
        return engine.contextSize();
    }

    @Override
    public void learnUserSentence(int[] context, int[] tokens) {
        engine.learnUserSentence(context, tokens);
    }

    @Override
    public void flushUserSentence() {
        engine.flushUserSentence();
    }

    @Override
    public int[] tokenCharCounts(int[] tokenIds) {
        return engine.tokenCharCounts(tokenIds);
    }

    @Override
    public String[] tokenTexts(int[] tokenIds) {
        return engine.tokenTexts(tokenIds);
    }

    @Override
    public void clearTransientResults() {
        engine.clearNativeResults();
    }

    @Override
    public void setBlockedTexts(String[] texts) {
        engine.setBlockedTexts(texts);
    }
}
