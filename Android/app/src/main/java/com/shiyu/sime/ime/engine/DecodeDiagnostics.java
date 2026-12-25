package com.shiyu.sime.ime.engine;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Per-decode diagnostic counters. This class records timings only; it never
 * participates in candidate generation or changes decoder decisions.
 */
public final class DecodeDiagnostics {
    private static final ThreadLocal<Stats> CURRENT = new ThreadLocal<>();

    private DecodeDiagnostics() {}

    public static final class Stats {
        public long jniDecodeNs;
        public long resultTransferNs;
        public long syllableLookupNs;
        public long fuzzyNumNs;
        public long tunedNumNs;
        public long kernelProbeNs;
        public long learnedLookupNs;
        public long learnedPrefixLookupNs;
        public long rawFilterNs;
        public long learnedInteriorNs;
        public long contextualNs;
        public long candidatePostNs;
        public long pinyinDisplayNs;
        public long tokenCountNs;
        public long bestUnitsNs;
        public long tunedProbeNs;
        public int jniDecodeCalls;
        public int resultTransferCalls;
        public int syllableLookupCalls;
        public int numDecodeCalls;
        public int fuzzyNumQueries;
        public int tunedProbeCalls;
        public int kernelProbeCalls;
        public int tokenCountCalls;
        public int bestUnitsCalls;
        public int bestUnitsCacheHits;
        public boolean cacheHit;
        /** Exact normalized query keys attempted by TunedDecoder's first-syllable probes. */
        public final Set<String> tunedProbeKeys = new HashSet<>();
        /** Raw first-layer probe results, scoped to this one synchronous decode. */
        public final Map<String, DecodeResult[]> tunedProbeResults = new HashMap<>();
        public int kernelProbeReuseCalls;
        public int kernelProbeOverlapCalls;
        public long kernelProbeOverlapNs;
    }

    /** In-memory query key only; never emitted to logcat. */
    public static String probeKey(String start, String digits, int limit) {
        return (start == null ? "" : start) + '\u0001'
                + (digits == null ? "" : digits) + '\u0001' + limit;
    }

    public static void begin() {
        CURRENT.set(new Stats());
    }

    public static Stats current() {
        return CURRENT.get();
    }

    public static void clear() {
        CURRENT.remove();
    }

    public static String summary(Stats s) {
        if (s == null) return "diag=none";
        return "cache_hit=" + s.cacheHit
                + " jni_decode_calls=" + s.jniDecodeCalls
                + " jni_decode_ms=" + ms(s.jniDecodeNs)
                + " result_transfer_calls=" + s.resultTransferCalls
                + " result_transfer_ms=" + ms(s.resultTransferNs)
                + " syllable_calls=" + s.syllableLookupCalls
                + " syllable_ms=" + ms(s.syllableLookupNs)
                + " num_decode_calls=" + s.numDecodeCalls
                + " fuzzy_num_queries=" + s.fuzzyNumQueries
                + " fuzzy_num_ms=" + ms(s.fuzzyNumNs)
                + " tuned_num_ms=" + ms(s.tunedNumNs)
                + " tuned_probe_calls=" + s.tunedProbeCalls
                + " tuned_probe_ms=" + ms(s.tunedProbeNs)
                + " tuned_probe_keys=" + s.tunedProbeKeys.size()
                + " kernel_probe_reuse_calls=" + s.kernelProbeReuseCalls
                + " kernel_probe_calls=" + s.kernelProbeCalls
                + " kernel_probe_ms=" + ms(s.kernelProbeNs)
                + " kernel_probe_overlap_calls=" + s.kernelProbeOverlapCalls
                + " kernel_probe_overlap_ms=" + ms(s.kernelProbeOverlapNs)
                + " token_count_calls=" + s.tokenCountCalls
                + " token_count_ms=" + ms(s.tokenCountNs)
                + " best_units_calls=" + s.bestUnitsCalls
                + " best_units_cache_hits=" + s.bestUnitsCacheHits
                + " best_units_ms=" + ms(s.bestUnitsNs)
                + " exact_learned_lookup_ms=" + ms(s.learnedLookupNs)
                + " prefix_learned_lookup_ms=" + ms(s.learnedPrefixLookupNs)
                + " raw_filter_ms=" + ms(s.rawFilterNs)
                + " learned_interior_ms=" + ms(s.learnedInteriorNs)
                + " contextual_ms=" + ms(s.contextualNs)
                + " candidate_post_ms=" + ms(s.candidatePostNs)
                + " pinyin_display_ms=" + ms(s.pinyinDisplayNs);
    }

    private static double ms(long ns) {
        return ns / 1_000_000.0;
    }
}
