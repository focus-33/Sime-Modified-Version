#pragma once

#include <cstdint>
#include <vector>

namespace sime {

// A single, already-matched learned item. The caller is responsible for
// supplying each distinct dictionary/user-learning record at most once.
enum class LearnedItemKind : std::uint8_t {
    Word,
    Phrase,
};

struct LearnedItemEvidence {
    LearnedItemKind kind = LearnedItemKind::Word;
    std::uint32_t uses = 0;
    // Unix epoch milliseconds. Zero/negative means a legacy record whose
    // evidence is retained without time decay.
    std::int64_t updated_at_ms = 0;
};

// Converts word- and phrase-level evidence into a bounded additive gain in
// the decoder's higher-is-better log-score domain. This module is deliberately
// independent of candidate generation and does not alter decoding by itself.
class WordPhraseWeightModel {
public:
    struct Config {
        double word_scale = 0.50;
        double phrase_scale = 1.00;
        double max_total_boost = 0.18;  // natural-log score units
        double evidence_prior = 5.0;
        std::int64_t half_life_ms = 180LL * 24LL * 60LL * 60LL * 1000LL;
    };

    WordPhraseWeightModel() = default;
    explicit WordPhraseWeightModel(Config config);

    // Returns a non-negative score gain. Empty or invalid evidence returns 0.
    // Multiple matches are normalized by sqrt(match_count), preventing the
    // score from growing linearly with sentence length. Phrase evidence has
    // twice the per-signal scale of word evidence; the total is hard-capped.
    double ScoreAdjustment(const std::vector<LearnedItemEvidence>& matches,
                           std::int64_t now_ms) const;

    double Apply(double base_score,
                 const std::vector<LearnedItemEvidence>& matches,
                 std::int64_t now_ms) const;

    static double EffectiveEvidence(std::uint32_t uses,
                                    std::int64_t updated_at_ms,
                                    std::int64_t now_ms,
                                    std::int64_t half_life_ms);

private:
    static double SaturatingEvidenceBoost(double evidence, double prior);
    Config config_;
};

} // namespace sime
