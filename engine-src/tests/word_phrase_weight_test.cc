#include <algorithm>
#include <stdexcept>
#include "word_phrase_weight.h"

#include <cstdlib>
#include <cmath>
#include <cstdint>
#include <iostream>
#include <iomanip>
#include <limits>
#include <vector>

using sime::LearnedItemEvidence;
using sime::LearnedItemKind;
using sime::WordPhraseWeightModel;

namespace {
void Check(bool condition, const char* expression, int line) {
    if (!condition) {
        std::cerr << "CHECK failed at line " << line << ": " << expression << "\n";
        std::abort();
    }
}
#define CHECK(expression) Check((expression), #expression, __LINE__)

constexpr std::int64_t kNow = 1'800'000'000'000LL;

void Near(double actual, double expected, double tolerance = 1e-9) {
    if (std::abs(actual - expected) > tolerance) {
        std::cerr << std::setprecision(17) << "Near failed: actual=" << actual
                  << " expected=" << expected << " tolerance=" << tolerance << "\n";
        std::abort();
    }
}

void TestEmptyAndZeroEvidenceAreNeutral() {
    WordPhraseWeightModel model;
    Near(model.ScoreAdjustment({}, kNow), 0.0);
    Near(model.ScoreAdjustment({{LearnedItemKind::Word, 0, kNow}}, kNow), 0.0);
}

void TestPhraseHasStrongerSignalThanSingleWord() {
    WordPhraseWeightModel model;
    const auto word = model.ScoreAdjustment(
        {{LearnedItemKind::Word, 1, kNow}}, kNow);
    const auto phrase = model.ScoreAdjustment(
        {{LearnedItemKind::Phrase, 1, kNow}}, kNow);
    Near(word, 0.015, 1e-12);
    Near(phrase, 0.03, 1e-12);
    CHECK(phrase > word);
}

void TestRepeatedEvidenceGrowsGradually() {
    WordPhraseWeightModel model;
    const auto one = model.ScoreAdjustment(
        {{LearnedItemKind::Phrase, 1, kNow}}, kNow);
    const auto two = model.ScoreAdjustment(
        {{LearnedItemKind::Phrase, 2, kNow}}, kNow);
    const auto ten = model.ScoreAdjustment(
        {{LearnedItemKind::Phrase, 10, kNow}}, kNow);
    CHECK(two > one);
    CHECK(ten > two);
    CHECK(ten < 0.18);
}

void TestHalfLifeDecayAndLegacyTimestamp() {
    WordPhraseWeightModel model;
    const auto fresh = model.ScoreAdjustment(
        {{LearnedItemKind::Phrase, 2, kNow}}, kNow);
    const auto stale = model.ScoreAdjustment(
        {{LearnedItemKind::Phrase, 2,
          kNow - 180LL * 24LL * 60LL * 60LL * 1000LL}}, kNow);
    CHECK(fresh > stale);
    Near(model.ScoreAdjustment(
             {{LearnedItemKind::Phrase, 2, 0}}, kNow), fresh);
}

void TestSentenceLengthNormalization() {
    WordPhraseWeightModel model;
    const auto one = model.ScoreAdjustment(
        {{LearnedItemKind::Word, 4, kNow}}, kNow);
    const auto four = model.ScoreAdjustment(
        {{LearnedItemKind::Word, 4, kNow},
         {LearnedItemKind::Word, 4, kNow},
         {LearnedItemKind::Word, 4, kNow},
         {LearnedItemKind::Word, 4, kNow}}, kNow);
    // Normalization plus saturation keeps four matches below a linear 4x gain.
    CHECK(four > one);
    CHECK(four < 4.0 * one);
    CHECK(four <= 2.0 * one);
}

void TestTotalBoostIsHardCapped() {
    WordPhraseWeightModel model;
    std::vector<LearnedItemEvidence> matches;
    for (int i = 0; i < 1000; ++i) {
        matches.push_back({LearnedItemKind::Word, 1000000U, kNow});
        matches.push_back({LearnedItemKind::Phrase, 1000000U, kNow});
    }
    Near(model.ScoreAdjustment(matches, kNow), 0.18);
}

void TestApplyOnlyAddsBoundedGain() {
    WordPhraseWeightModel model;
    const std::vector<LearnedItemEvidence> matches = {
        {LearnedItemKind::Phrase, 3, kNow}
    };
    const double adjustment = model.ScoreAdjustment(matches, kNow);
    Near(model.Apply(-12.5, matches, kNow), -12.5 + adjustment);
    CHECK(adjustment >= 0.0 && adjustment <= 0.18);
}

void TestInvalidConfigurationIsRejected() {
    WordPhraseWeightModel::Config config;
    config.evidence_prior = 0.0;
    bool threw = false;
    try {
        WordPhraseWeightModel invalid(config);
    } catch (const std::invalid_argument&) {
        threw = true;
    }
    CHECK(threw);
}
} // namespace

int main() {
    TestEmptyAndZeroEvidenceAreNeutral();
    TestPhraseHasStrongerSignalThanSingleWord();
    TestRepeatedEvidenceGrowsGradually();
    TestHalfLifeDecayAndLegacyTimestamp();
    TestSentenceLengthNormalization();
    TestTotalBoostIsHardCapped();
    TestApplyOnlyAddsBoundedGain();
    TestInvalidConfigurationIsRejected();
    std::cout << "WordPhraseWeightModel: 8/8 tests passed\n";
    return 0;
}
