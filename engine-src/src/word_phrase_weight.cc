#include "word_phrase_weight.h"

#include <algorithm>
#include <cmath>
#include <stdexcept>

namespace sime {

WordPhraseWeightModel::WordPhraseWeightModel(Config config)
    : config_(config) {
    if (!std::isfinite(config_.word_scale) || config_.word_scale < 0.0 ||
        !std::isfinite(config_.phrase_scale) || config_.phrase_scale < 0.0 ||
        !std::isfinite(config_.max_total_boost) ||
        config_.max_total_boost < 0.0 ||
        !std::isfinite(config_.evidence_prior) ||
        config_.evidence_prior <= 0.0 || config_.half_life_ms <= 0) {
        throw std::invalid_argument("invalid word/phrase weight configuration");
    }
}

double WordPhraseWeightModel::EffectiveEvidence(
    std::uint32_t uses, std::int64_t updated_at_ms,
    std::int64_t now_ms, std::int64_t half_life_ms) {
    if (uses == 0 || half_life_ms <= 0) return 0.0;
    if (updated_at_ms <= 0 || now_ms <= 0) return static_cast<double>(uses);

    const std::int64_t age_ms =
        now_ms > updated_at_ms ? now_ms - updated_at_ms : 0;
    constexpr double kLn2 = 0.693147180559945309417232121458176568;
    const double decay = std::exp(
        -kLn2 * static_cast<double>(age_ms) /
        static_cast<double>(half_life_ms));
    return static_cast<double>(uses) * decay;
}

double WordPhraseWeightModel::SaturatingEvidenceBoost(double evidence,
                                                       double prior) {
    if (!(evidence > 0.0)) return 0.0;
    return 0.18 * evidence / (evidence + prior);
}

double WordPhraseWeightModel::ScoreAdjustment(
    const std::vector<LearnedItemEvidence>& matches,
    std::int64_t now_ms) const {
    double word_evidence = 0.0;
    double phrase_evidence = 0.0;
    std::size_t word_count = 0;
    std::size_t phrase_count = 0;

    for (const auto& match : matches) {
        const double evidence = EffectiveEvidence(
            match.uses, match.updated_at_ms, now_ms, config_.half_life_ms);
        if (!(evidence > 0.0)) continue;

        if (match.kind == LearnedItemKind::Word) {
            word_evidence += evidence;
            ++word_count;
        } else if (match.kind == LearnedItemKind::Phrase) {
            phrase_evidence += evidence;
            ++phrase_count;
        }
    }

    if (word_count != 0) {
        word_evidence /= std::sqrt(static_cast<double>(word_count));
    }
    if (phrase_count != 0) {
        phrase_evidence /= std::sqrt(static_cast<double>(phrase_count));
    }

    const double word_gain = config_.word_scale *
        SaturatingEvidenceBoost(word_evidence, config_.evidence_prior);
    const double phrase_gain = config_.phrase_scale *
        SaturatingEvidenceBoost(phrase_evidence, config_.evidence_prior);
    return std::clamp(word_gain + phrase_gain, 0.0,
                      config_.max_total_boost);
}

double WordPhraseWeightModel::Apply(
    double base_score, const std::vector<LearnedItemEvidence>& matches,
    std::int64_t now_ms) const {
    return base_score + ScoreAdjustment(matches, now_ms);
}

} // namespace sime
