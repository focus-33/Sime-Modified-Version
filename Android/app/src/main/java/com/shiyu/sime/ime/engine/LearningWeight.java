package com.shiyu.sime.ime.engine;

/** Shared confidence curve for all Java-side learned ranking signals. */
public final class LearningWeight {
    public static final float MAX_BOOST = 0.18f;
    public static final float EVIDENCE_PRIOR = 5.0f;
    public static final long HALF_LIFE_MS = 180L * 24L * 60L * 60L * 1000L;

    private LearningWeight() {}

    /** Evidence after time decay. A zero/unknown timestamp keeps legacy evidence usable. */
    public static float effectiveEvidence(int uses, long updatedAt, long now) {
        return effectiveEvidence((float) uses, updatedAt, now);
    }

    /** Time-decay fractional evidence without rounding away small positive/negative signals. */
    public static float effectiveEvidence(float evidence, long updatedAt, long now) {
        if (evidence <= 0f || Float.isNaN(evidence) || Float.isInfinite(evidence)) return 0f;
        if (updatedAt <= 0L) return evidence;
        long age = Math.max(0L, now - updatedAt);
        double decay = Math.exp(-0.6931471805599453d * age / HALF_LIFE_MS);
        return (float) (evidence * decay);
    }

    /** Bounded score gain shared with the native user model. */
    public static float boost(float evidence) {
        if (evidence <= 0f) return 0f;
        return MAX_BOOST * evidence / (evidence + EVIDENCE_PRIOR);
    }

    public static float boost(int uses, long updatedAt, long now) {
        return boost(effectiveEvidence(uses, updatedAt, now));
    }

    /** Comparator result for descending confidence, with recency as the tie-breaker. */
    public static int compareDescending(int usesA, long updatedAtA,
                                        int usesB, long updatedAtB, long now) {
        return compareDescending((float) usesA, updatedAtA, (float) usesB, updatedAtB, now);
    }

    public static int compareDescending(float evidenceA, long updatedAtA,
                                        float evidenceB, long updatedAtB, long now) {
        int byWeight = Float.compare(
                boost(effectiveEvidence(evidenceB, updatedAtB, now)),
                boost(effectiveEvidence(evidenceA, updatedAtA, now)));
        return byWeight != 0 ? byWeight : Long.compare(updatedAtB, updatedAtA);
    }
}
