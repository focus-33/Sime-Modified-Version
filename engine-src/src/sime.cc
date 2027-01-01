#include <string>
#include <string_view>
#include <vector>
#include "sime.h"

#include "cut.h"
#include "gru_reranker.h"
#include "ustr.h"

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <functional>
#include <limits>
#include <sstream>
#include <system_error>
#include <unordered_map>
#include <unordered_set>
#include <utility>
#include <tuple>

namespace sime {

namespace {

constexpr std::size_t kGruPinyinCandidates = 10;
constexpr std::size_t kGruT9Candidates = 10;
constexpr float_t kGruPinyinScale = 0.60;
constexpr float_t kGruT9Scale = 0.72;

// ---- Strict readings for expansion (completion) edges ----
// An expansion edge may only finish the syllable that is still being typed
// at the very end of the input. A word's real pieces (e.g. "ming'xian")
// must equal what was typed for every piece but the last ("mi'xi" does not
// match: "mi" is not "ming"), and the last piece may be an unfinished
// prefix of the word's piece.
std::vector<std::string_view> SplitPieces(const char* pieces) {
    std::vector<std::string_view> out;
    std::string_view sv(pieces != nullptr ? pieces : "");
    std::size_t begin = 0;
    for (std::size_t i = 0; i <= sv.size(); ++i) {
        if (i == sv.size() || sv[i] == '\'' || sv[i] == '/') {
            if (i > begin) out.push_back(sv.substr(begin, i - begin));
            begin = i + 1;
        }
    }
    return out;
}

std::string LettersToKeys(std::string_view letters) {
    static const char kKeys[] = "22233344455566677778889999";
    std::string out;
    out.reserve(letters.size());
    for (char c : letters) {
        out.push_back(c >= 'a' && c <= 'z' ? kKeys[c - 'a'] : c);
    }
    return out;
}

// typed: letters (or nine-key digits when as_keys) without apostrophes.
bool TailOnlyPrefix(const char* pieces, std::string_view typed, bool as_keys) {
    auto ps = SplitPieces(pieces);
    if (ps.empty()) return false;
    auto form = [&](std::string_view p) {
        return as_keys ? LettersToKeys(p) : std::string(p);
    };
    std::string head;
    for (std::size_t i = 0; i + 1 < ps.size(); ++i) head += form(ps[i]);
    const std::string last = form(ps.back());
    if (typed.size() <= head.size()) return false;
    if (typed.substr(0, head.size()) != head) return false;
    std::string_view rest = typed.substr(head.size());
    return last.size() >= rest.size() && last.compare(0, rest.size(), rest) == 0;
}

std::string StripApostrophes(std::string_view s) {
    std::string out;
    out.reserve(s.size());
    for (char c : s) if (c != '\'') out.push_back(c);
    return out;
}

void RerankWithGru(std::vector<DecodeResult>& candidates,
                   const GruReranker* reranker,
                   bool t9) {
    // Chinese input modes never retain English-DAT candidates. Filter them
    // before checking GRU availability so they cannot leak into the result
    // list when the reranker is unavailable.
    candidates.erase(
        std::remove_if(candidates.begin(), candidates.end(),
            [](const DecodeResult& candidate) { return candidate.english; }),
        candidates.end());
    const bool ready = reranker && reranker->Ready();
    if (!ready) return;

    const std::size_t candidate_limit =
        t9 ? kGruT9Candidates : kGruPinyinCandidates;
    const float_t scale = t9 ? kGruT9Scale : kGruPinyinScale;
    const std::size_t reranked_count =
        std::min(candidate_limit, candidates.size());
    for (std::size_t i = 0; i < reranked_count; ++i) {
        candidates[i].score += scale * reranker->Score(candidates[i].tokens, t9);
    }
    std::stable_sort(candidates.begin(), candidates.end(),
        [](const DecodeResult& lhs, const DecodeResult& rhs) {
            return lhs.score > rhs.score;
        });
}

// Apply learned word and adjacent-phrase evidence after the native LM/GRU
// score has been calculated. UserSentence counts are already maintained
// incrementally, so this adds no dictionary scan to the decode hot path.
void ApplyWordPhraseWeights(std::vector<DecodeResult>& candidates,
                            const UserSentence& learned,
                            const WordPhraseWeightModel& model,
                            bool enabled) {
    if (!enabled) return;
    for (auto& candidate : candidates) {
        if (candidate.tokens.empty()) continue;
        std::vector<LearnedItemEvidence> evidence;
        evidence.reserve(candidate.tokens.size() * 2);
        for (std::size_t i = 0; i < candidate.tokens.size(); ++i) {
            const TokenID token = candidate.tokens[i];
            const std::uint32_t word_uses = learned.UnigramCount(token);
            if (word_uses != 0) {
                evidence.push_back({LearnedItemKind::Word, word_uses, 0});
            }
            if (i + 1 < candidate.tokens.size()) {
                const std::uint32_t phrase_uses =
                    learned.BigramCount(token, candidate.tokens[i + 1]);
                if (phrase_uses != 0) {
                    evidence.push_back({LearnedItemKind::Phrase,
                                         phrase_uses, 0});
                }
            }
        }
        candidate.score = static_cast<float_t>(
            model.Apply(candidate.score, evidence, 0));
    }
}

bool BetterLayer2Entry(const DecodeResult& lhs, const DecodeResult& rhs) {
    // Dedup tie-break: pure score comparison. Penalty is already in score
    // so the cleaner-provenance entry (exact emit, no expansion penalty)
    // naturally wins.
    if (lhs.score != rhs.score) return lhs.score > rhs.score;
    if (lhs.cnt != rhs.cnt) return lhs.cnt > rhs.cnt;
    return lhs.units.size() > rhs.units.size();
}

void PushBestLayer2Entry(std::vector<DecodeResult>& best_entries,
                         std::unordered_map<std::string, std::size_t>& index_by_text,
                         DecodeResult candidate) {
    auto it = index_by_text.find(candidate.text);
    if (it == index_by_text.end()) {
        index_by_text.emplace(candidate.text, best_entries.size());
        best_entries.push_back(std::move(candidate));
        return;
    }
    auto& current = best_entries[it->second];
    if (BetterLayer2Entry(candidate, current)) {
        current = std::move(candidate);
    }
}

// Vocabulary signature used to detect stale user-sentence files when the
// LM is regenerated (new TokenIDs). LM file size + mtime is a cheap proxy
// for "was the LM regenerated"; when it changes we drop the old file.
std::string MakeVocabSignature(const std::filesystem::path& dict_path,
                               const std::filesystem::path& lm_path) {
    std::error_code ec;
    auto dict_size = std::filesystem::file_size(dict_path, ec);
    if (ec) return {};
    auto lm_size = std::filesystem::file_size(lm_path, ec);
    if (ec) return {};
    auto lm_mtime = std::filesystem::last_write_time(lm_path, ec);
    if (ec) return {};
    auto lm_mtime_secs =
        std::chrono::duration_cast<std::chrono::seconds>(
            lm_mtime.time_since_epoch())
            .count();
    std::ostringstream ss;
    ss << dict_size << ':' << lm_size << ':' << lm_mtime_secs;
    return ss.str();
}

// Restore several fuzzy syllables in a dictionary reading, using T9-key
// offsets in the transformed query. Edits are applied right-to-left so an
// earlier replacement cannot shift the position of a later one.
struct FuzzyRestoreEdit {
    std::size_t target_key_pos = 0;
    std::string source;
    std::string target;
};

bool RestoreDirectedFuzzyPieces(const char* pieces,
                                std::vector<FuzzyRestoreEdit> edits,
                                std::string* restored) {
    if (pieces == nullptr || edits.empty() || restored == nullptr) return false;
    std::vector<std::string> syllables;
    for (const char* q = pieces; *q;) {
        const char* begin = q;
        while (*q && *q != '\'') ++q;
        if (q > begin) syllables.emplace_back(begin, q - begin);
        if (*q == '\'') ++q;
    }
    std::sort(edits.begin(), edits.end(),
        [](const FuzzyRestoreEdit& a, const FuzzyRestoreEdit& b) {
            return a.target_key_pos > b.target_key_pos;
        });
    for (const auto& edit : edits) {
        std::size_t key_offset = 0;
        bool found = false;
        for (auto& syllable : syllables) {
            if (key_offset == edit.target_key_pos) {
                if (syllable != edit.target) return false;
                syllable = edit.source;
                found = true;
                break;
            }
            key_offset += LettersToKeys(syllable).size();
        }
        if (!found) return false;
    }
    restored->clear();
    for (std::size_t i = 0; i < syllables.size(); ++i) {
        if (i) restored->push_back('\'');
        restored->append(syllables[i]);
    }
    return true;
}

} // namespace

void Sime::MaybeTrimCaches() const {
    if (++decode_count_ % kSepCacheTrimInterval == 0) {
        dict_.ClearSepCaches();
    }
}

void Sime::ReleaseMemory() const {
    std::lock_guard<std::mutex> lock(decode_mutex_);
    manual_edge_cache_.clear();
    dict_.ResetSepCaches();
    dict_.ReleasePages();
    scorer_.ReleasePages();
    // Keep GRU embedding mmap pages resident; avoid idle-time MADV_DONTNEED.
}

void Sime::ResetCaches() const {
    std::lock_guard<std::mutex> lock(decode_mutex_);
    manual_edge_cache_.clear();
    dict_.ResetSepCaches();
}

std::size_t Sime::TokenCharCount(TokenID id) const {
    const char32_t* text = dict_.TokenAt(id);
    if (text == nullptr) return 0;
    std::size_t count = 0;
    for (; *text != 0; ++text) {
        if (*text != 0x2581) ++count;   // skip the word-start marker
    }
    return count;
}

Sime::Sime(const std::filesystem::path& dict_path,
                         const std::filesystem::path& model_path) {
    if (!dict_.Load(dict_path)) {
        return;
    }

    if (!scorer_.Load(model_path)) {
        dict_.Clear();
        return;
    }

    vocab_sig_ = MakeVocabSignature(dict_path, model_path);
    gru_ = std::make_unique<GruReranker>();
    const bool gru_loaded = gru_->Load(model_path.parent_path());
    ready_ = true;
}

Sime::~Sime() = default;

bool Sime::GruReady() const {
    return gru_ && gru_->Ready();
}

void Sime::SetUserSentenceEnabled(bool enabled) {
    user_sentence_enabled_ = enabled;
}

bool Sime::LoadUserSentence(const std::filesystem::path& path) {
    if (user_sentence_.Load(path, vocab_sig_)) {
        return true;  // fast path: vocab unchanged
    }

    // Vocab mismatch (LM regenerated, token IDs shifted). Try to
    // migrate: re-tokenize each paragraph's text under the new
    // vocabulary via Cutter, then persist immediately so the file is
    // consistent and next load takes the fast path.
    if (!ready_) return false;
    Cutter cutter(dict_, scorer_);
    auto tokenize = [&cutter](std::string_view text) {
        std::vector<std::pair<TokenID, std::string>> out;
        auto cuts = cutter.Cut(text);
        out.reserve(cuts.size());
        for (auto& ct : cuts) {
            TokenID id = ct.is_unk ? NotToken : ct.id;
            out.emplace_back(id, std::move(ct.text));
        }
        return out;
    };
    if (!user_sentence_.LoadAndMigrate(path, tokenize)) {
        return false;
    }
    // Re-write the file with the new vocab_sig and re-tokenized IDs so
    // subsequent loads skip migration.
    SaveUserSentence(path);
    return true;
}

bool Sime::SaveUserSentence(const std::filesystem::path& path) const {
    return user_sentence_.Save(path, vocab_sig_,
        [this](TokenID id) { return TokenText(id); });
}

void Sime::SetFuzzyPinyinEnabled(bool enabled) {
    std::lock_guard<std::mutex> lock(decode_mutex_);
    if (fuzzy_pinyin_enabled_ == enabled) return;
    fuzzy_pinyin_enabled_ = enabled;
    // Cached manual lattices contain fuzzy edges; rebuild them under the new setting.
    manual_edge_cache_.clear();
}

void Sime::SetFuzzyPinyinCategoryMask(uint32_t mask) {
    std::lock_guard<std::mutex> lock(decode_mutex_);
    mask &= 0x0f;
    if (fuzzy_pinyin_category_mask_ == mask) return;
    fuzzy_pinyin_category_mask_ = mask;
    // Cached manual lattices contain category-specific fuzzy edges.
    manual_edge_cache_.clear();
}

void Sime::SetBlockedTexts(const std::vector<std::string>& texts) {
    std::lock_guard<std::mutex> lock(decode_mutex_);
    blocked_texts_.clear();
    for (const auto& text : texts) if (!text.empty()) blocked_texts_.insert(text);
}

void Sime::LearnUserSentence(const std::vector<TokenID>& context,
                             const std::vector<TokenID>& sentence) {
    if (!user_sentence_enabled_) {
        return;
    }
    user_sentence_.Add(context, sentence);
}

std::string Sime::TokenText(TokenID id) const {
    if (id == NotToken || !ready_) {
        return {};
    }
    const char32_t* p = dict_.TokenAt(id);
    if (!p) {
        return {};
    }
    std::u32string u32;
    while (*p) {
        u32.push_back(*p);
        ++p;
    }
    return TextFromU32(u32);
}

std::vector<TokenID> Sime::TokenIdsForTexts(
    const std::vector<std::string>& texts) const {
    std::lock_guard<std::mutex> lock(decode_mutex_);
    std::vector<TokenID> result(texts.size(), NotToken);
    if (!ready_ || texts.empty()) return result;

    std::unordered_map<char32_t, std::size_t> wanted;
    wanted.reserve(texts.size());
    for (std::size_t i = 0; i < texts.size(); ++i) {
        const std::string& text = texts[i];
        if (text.empty()) continue;
        const auto* bytes = reinterpret_cast<const unsigned char*>(text.data());
        char32_t cp = 0;
        std::size_t length = 0;
        if (bytes[0] < 0x80) {
            cp = bytes[0];
            length = 1;
        } else if ((bytes[0] & 0xE0) == 0xC0) {
            cp = bytes[0] & 0x1F;
            length = 2;
        } else if ((bytes[0] & 0xF0) == 0xE0) {
            cp = bytes[0] & 0x0F;
            length = 3;
        } else if ((bytes[0] & 0xF8) == 0xF0) {
            cp = bytes[0] & 0x07;
            length = 4;
        } else {
            continue;
        }
        if (text.size() != length) continue;
        bool valid = true;
        for (std::size_t j = 1; j < length; ++j) {
            if ((bytes[j] & 0xC0) != 0x80) { valid = false; break; }
            cp = (cp << 6) | (bytes[j] & 0x3F);
        }
        if (valid) wanted.emplace(cp, i);
    }

    std::vector<bool> has_sentence_initial(result.size(), false);
    for (TokenID id = 1; id < dict_.TokenCount(); ++id) {
        const char32_t* token = dict_.TokenAt(id);
        if (!token) continue;
        const bool sentence_initial = *token == U'▁';
        if (sentence_initial) ++token;
        if (*token == 0 || token[1] != 0) continue;
        auto found = wanted.find(*token);
        if (found == wanted.end()) continue;
        const std::size_t index = found->second;
        if (result[index] == NotToken
                || (sentence_initial && !has_sentence_initial[index])) {
            result[index] = id;
            has_sentence_initial[index] = sentence_initial;
        }
    }
    return result;
}

std::vector<DecodeResult> Sime::ScoreStrokeCandidates(
    const std::vector<TokenID>& candidates,
    const std::vector<TokenID>& context) const {
    std::lock_guard<std::mutex> lock(decode_mutex_);
    std::vector<DecodeResult> results;
    if (!ready_ || candidates.empty()) return results;

    // Reconstruct the LM state from the most recent context tokens, matching
    // the context handling used by NextTokens().
    Scorer::Pos pos{};
    const auto tail = static_cast<std::size_t>(
        std::max(scorer_.Num() - 1, 1));
    const std::size_t start =
        context.size() > tail ? context.size() - tail : 0;
    for (std::size_t i = start; i < context.size(); ++i) {
        if (context[i] == NotToken) continue;
        Scorer::Pos next{};
        scorer_.ScoreMove(pos, context[i], next);
        pos = next;
    }

    std::unordered_set<TokenID> seen;
    results.reserve(candidates.size());
    for (TokenID id : candidates) {
        if (id == NotToken || !seen.insert(id).second) continue;

        std::string text = TokenText(id);
        constexpr std::string_view kWordStart = "\xE2\x96\x81";
        if (text.compare(0, kWordStart.size(), kWordStart) == 0) {
            text.erase(0, kWordStart.size());
        }
        if (text.empty() || blocked_texts_.contains(text)) continue;

        Scorer::Pos next{};
        const float_t score = -scorer_.ScoreMove(pos, id, next);
        results.push_back(
            {std::move(text), {}, {id}, score, 0});
    }

    ApplyWordPhraseWeights(results, user_sentence_,
                           word_phrase_weight_model_, user_sentence_enabled_);
    std::stable_sort(results.begin(), results.end(),
        [](const DecodeResult& lhs, const DecodeResult& rhs) {
            return lhs.score > rhs.score;
        });
    return results;
}

std::vector<DecodeResult> Sime::NextTokens(
    const std::vector<TokenID>& context,
    std::size_t num,
    bool en) const {
    std::lock_guard<std::mutex> lock(decode_mutex_);
    std::vector<DecodeResult> results;
    if (!ready_ || num == 0) return results;
    MaybeTrimCaches();

    const auto tail = static_cast<std::size_t>(std::max(scorer_.Num() - 1, 1));
    const std::size_t start = context.size() > tail ? context.size() - tail : 0;
    Scorer::Pos pos{};
    for (std::size_t i = start; i < context.size(); ++i) {
        if (context[i] == NotToken) continue;
        Scorer::Pos next{};
        scorer_.ScoreMove(pos, context[i], next);
        pos = next;
    }

    const std::size_t pool = en ? num * 16 : num * 4;
    auto next_tokens = scorer_.NextTokens(pos, pool);
    auto is_english = [](const char32_t* chars) {
        char32_t c = chars[0];
        return c == 0x2581 || c == U'\'' ||
                (c >= U'a' && c <= U'z') || (c >= U'A' && c <= U'Z');
    };

    std::unordered_set<std::string> seen;
    for (const auto& [tid, probability] : next_tokens) {
        if (results.size() >= num) break;
        if (tid < StartToken) continue;
        const char32_t* chars = dict_.TokenAt(tid);
        if (!chars || chars[0] == 0 || (en && !is_english(chars))) continue;

        std::u32string text32;
        for (std::size_t i = 0; chars[i] != 0; ++i) text32.push_back(chars[i]);
        std::string text = TextFromU32(text32);
        if (!seen.insert(text).second) continue;
        results.push_back({std::move(text), {}, {tid}, -probability, 0});
    }
    return results;
}

void Sime::ComputeEdgePenalties(std::vector<Node>& net,
                                std::string_view input) {
    // English penalty: only "long input + full coverage" English gets
    // the lighter EnglishPenalty (e.g. google on 466453, hello on
    // input "hello"). Everything else (partial-coverage like zg in
    // zgkxjsdx, zgkxjs in zgkxjsdx, or short input full-cover like up
    // / nm / key) gets EnglishPenaltyShort — these are likely
    // coincidental English spellings of CN abbreviations.
    // Expansion penalty: short input gets ExpansionPenaltyShort (lets
    // 87→他说 beat short English exact); long input keeps stricter
    // ExpansionPenalty so abbrev edges don't crowd out the natural
    // full-pinyin path.
    const bool short_input = input.size() <= 4;
    const float_t expansion_penalty = short_input
        ? ExpansionPenaltyShort : ExpansionPenalty;
    for (auto& col : net) {
        for (auto& edge : col.es) {
            if (!edge.pieces || edge.id == NotToken) continue;
            float_t en_pen = 0.0f;
            if (edge.english) {
                bool full_cover =
                    edge.start == 0 && edge.end == input.size();
                en_pen = (full_cover && !short_input)
                    ? EnglishPenalty : EnglishPenaltyShort;
            }
            edge.penalty = en_pen
                + (edge.expansion ? expansion_penalty : 0.0f);
        }



    }
}

void Sime::CacheManualEdges(std::string_view input,
                            const std::vector<Node>& net) const {
    if (input.empty() || net.empty()) return;

    CachedManualLattice snapshot;
    snapshot.columns.resize(input.size() + 1);

    // Preserve every outgoing candidate edge from every input position.
    // Store end offsets relative to the edge's own start so a suffix lattice
    // can be rebuilt with column zero as its new origin.
    for (std::size_t s = 0; s <= input.size(); ++s) {
        if (s >= net.size()) break;
        for (const auto& edge : net[s].es) {
            if (edge.start != s || edge.end < s
                    || edge.end > input.size() + 1) continue;
            CachedManualEdge cached;
            cached.end = edge.end - s;
            cached.id = edge.id;
            cached.pieces = edge.pieces ? edge.pieces : "";
            cached.expansion = edge.expansion;
            cached.english = edge.english;
            cached.fuzzy = edge.fuzzy;
            snapshot.columns[s].push_back(std::move(cached));
        }
    }

    // Record every position reachable by a segmentation into complete legal
    // syllables, not only the single greedy segmentation used by InitNumNet.
    // Candidate selection can consume a valid alternate syllable split.
    std::size_t p = input.size();
    for (std::size_t i = 0; i < input.size(); ++i) {
        if (input[i] >= '2' && input[i] <= '9') {
            p = i;
            break;
        }
    }

    auto append_boundary = [&](std::size_t boundary) {
        if (snapshot.syllable_boundaries.empty()
                || snapshot.syllable_boundaries.back() != boundary) {
            snapshot.syllable_boundaries.push_back(boundary);
        }
    };

    auto fuzzy_rule_enabled = [&](uint32_t category) {
        if (!fuzzy_pinyin_enabled_) return false;
        return category >= 4
                || (fuzzy_pinyin_category_mask_ & (1u << category)) != 0;
    };
    struct ManualFuzzyRule {
        const char* source;
        uint32_t category;
    };
    static constexpr ManualFuzzyRule kManualFuzzyRules[] = {
        {"eng", 0},
        {"beng", 0}, {"ben", 0}, {"feng", 0}, {"fen", 0},
        {"geng", 0}, {"gen", 0}, {"heng", 0}, {"hen", 0},
        {"keng", 0}, {"ken", 0}, {"meng", 0}, {"men", 0},
        {"peng", 0}, {"pen", 0}, {"reng", 0}, {"ren", 0},
        {"seng", 0}, {"sen", 0}, {"weng", 0}, {"wen", 0},
        {"zeng", 0}, {"zen", 0}, {"zheng", 0}, {"cheng", 0}, {"sheng", 0},
        {"bing", 1}, {"bin", 1}, {"jing", 1}, {"jin", 1},
        {"ling", 1}, {"lin", 1}, {"ming", 1}, {"min", 1},
        {"ping", 1}, {"pin", 1}, {"qing", 1}, {"qin", 1},
        {"xing", 1}, {"xin", 1}, {"ying", 1}, {"yin", 1},
        {"xong", 2}, {"jong", 2}, {"qong", 2},
        {"cong", 3}, {"dong", 3}, {"gong", 3}, {"hong", 3},
        {"jong", 3}, {"kong", 3}, {"long", 3}, {"qong", 3},
        {"rong", 3}, {"song", 3}, {"tong", 3}, {"yong", 3},
        {"zong", 3}, {"xong", 3}, {"jiong", 3}, {"zhong", 3},
        {"chong", 3}, {"shong", 3}, {"xiong", 3},
        {"xuan", 6}, {"teng", 6}, {"xie", 6}, {"che", 6}
    };

    std::vector<bool> pinyin_reachable(p + 1, false);
    pinyin_reachable[0] = true;
    for (std::size_t pos = 0; pos < p; ++pos) {
        if (!pinyin_reachable[pos]) continue;
        if (input[pos] == '\'') {
            pinyin_reachable[pos + 1] = true;
            continue;
        }
        const std::size_t max_len = std::min(p - pos, std::size_t(6));
        for (std::size_t len = 1; len <= max_len; ++len) {
            const auto syllable = input.substr(pos, len);
            if (Dict::IsKnownPinyin(std::string(syllable))) {
                pinyin_reachable[pos + len] = true;
            }
        }
        if (fuzzy_pinyin_enabled_) {
            for (const auto& rule : kManualFuzzyRules) {
                const std::size_t len = std::char_traits<char>::length(rule.source);
                if (fuzzy_rule_enabled(rule.category) && len <= max_len
                        && input.substr(pos, len) == rule.source) {
                    pinyin_reachable[pos + len] = true;
                }
            }
        }
    }
    for (std::size_t pos = 0; pos <= p; ++pos) {
        if (pinyin_reachable[pos]) append_boundary(pos);
    }

    const std::size_t d = input.size() - p;
    std::vector<bool> digit_reachable(d + 1, false);
    digit_reachable[0] = true;
    for (std::size_t pos = 0; pos < d; ++pos) {
        if (!digit_reachable[pos]) continue;
        const std::size_t absolute = p + pos;
        if (input[absolute] == '\'') {
            digit_reachable[pos + 1] = true;
            continue;
        }
        const std::size_t max_len = std::min(d - pos, std::size_t(6));
        for (std::size_t len = 1; len <= max_len; ++len) {
            if (Dict::IsKnownT9Syllable(input.substr(absolute, len))) {
                digit_reachable[pos + len] = true;
            }
        }
        if (fuzzy_pinyin_enabled_) {
            for (const auto& rule : kManualFuzzyRules) {
                if (!fuzzy_rule_enabled(rule.category)) continue;
                const std::string keys = LettersToKeys(rule.source);
                if (!keys.empty() && keys.size() <= max_len
                        && input.substr(absolute, keys.size()) == keys) {
                    digit_reachable[pos + keys.size()] = true;
                }
            }
        }
    }
    for (std::size_t pos = 0; pos <= d; ++pos) {
        if (digit_reachable[pos]) append_boundary(p + pos);
    }

    manual_edge_cache_[std::string(input)] = std::move(snapshot);
    // Each entry now contains the whole lattice, so a smaller bound avoids
    // retaining many large sentence graphs on memory-constrained devices.
    while (manual_edge_cache_.size() > 8) {
        auto victim = manual_edge_cache_.begin();
        if (victim != manual_edge_cache_.end() && victim->first == input) ++victim;
        if (victim == manual_edge_cache_.end()) break;
        manual_edge_cache_.erase(victim);
    }
}

bool Sime::RestoreManualEdges(std::string_view input,
                              std::vector<Node>& net,
                              std::deque<std::string>* pieces_store) const {
    if (input.empty() || pieces_store == nullptr) return false;

    const CachedManualLattice* cached_lattice = nullptr;
    std::size_t source_offset = 0;
    std::size_t source_length = std::numeric_limits<std::size_t>::max();

    for (const auto& item : manual_edge_cache_) {
        const std::string& source = item.first;
        if (source.size() < input.size()) continue;
        const std::size_t offset = source.size() - input.size();
        if (source.compare(offset, input.size(), input.data(), input.size()) != 0) continue;
        const auto& candidate = item.second;
        if (std::find(candidate.syllable_boundaries.begin(),
                      candidate.syllable_boundaries.end(), offset)
                == candidate.syllable_boundaries.end()) continue;
        if (source.size() < source_length) {
            cached_lattice = &candidate;
            source_offset = offset;
            source_length = source.size();
        }
    }

    if (cached_lattice == nullptr
            || source_offset + input.size() >= cached_lattice->columns.size()) {
        return false;
    }

    net.clear();
    net.resize(input.size() + 2);
    for (std::size_t i = 0; i <= input.size(); ++i) {
        const auto& source_edges = cached_lattice->columns[source_offset + i];
        for (const auto& cached : source_edges) {
            const std::size_t max_relative_end =
                i == input.size() ? 1 : input.size() - i;
            if (cached.english || (cached.fuzzy && !fuzzy_pinyin_enabled_)
                    || cached.end > max_relative_end) continue;
            pieces_store->push_back(cached.pieces);
            Link edge;
            edge.start = i;
            edge.end = i + cached.end;
            edge.id = cached.id;
            edge.pieces = pieces_store->back().c_str();
            edge.expansion = cached.expansion;
            edge.english = cached.english;
            edge.fuzzy = cached.fuzzy;
            net[i].es.push_back(edge);
        }
    }
    return true;
}

void Sime::InitNumNet(std::string_view start,
                              std::string_view nums,
                              std::vector<Node>& net,
                              bool expansion,
                              std::deque<std::string>* fuzzy_store) const {
    const std::size_t p = start.size();
    const std::size_t d = nums.size();
    const std::size_t total = p + d;

    net.clear();
    net.resize(total + 2);

    auto emit = [&](std::size_t s, std::size_t new_col,
                    TokenID tid, const char* pieces,
                    bool en = false) {
        net[s].es.push_back({s, new_col, tid, pieces, 0, false, en});
    };

    auto emit_dat = [&](std::size_t s, Dict::DatType type,
                        std::string_view suffix, std::size_t max_end,
                        bool pinyin, bool en) {
        auto results = pinyin
            ? dict_.Dat(type).PrefixSearchPinyin(suffix, 512)
            : dict_.Dat(type).PrefixSearch(suffix, 512);
        for (const auto& r : results) {
            std::size_t new_col = s + r.length;
            if (new_col > max_end) continue;
            auto entry = dict_.GetEntry(type, r.value);
            for (uint32_t i = 0; i < entry.count; ++i) {
                emit(s, new_col, entry.items[i].id, entry.items[i].pieces, en);
            }
        }
    };

    auto expand_dat = [&](std::size_t s, Dict::DatType type,
                          std::string_view tail, std::size_t target_col,
                          std::size_t max_num, bool pinyin, bool en) {
        auto results = pinyin
            ? dict_.Dat(type).FindWordsWithPrefixPinyin(tail, max_num)
            : dict_.Dat(type).FindWordsWithPrefix(tail, max_num);
        for (const auto& r : results) {
            // For English exact-stem matches PrefixSearch already emits
            // them, so skip duplicates. CN fuzzy walks (q→qi etc.) can
            // hit eow at length == tail.size() — keep those, since
            // PrefixSearchPinyin drops fuzzy states and would miss them.
            if (!pinyin && r.length <= tail.size()) continue;
            auto entry = dict_.GetEntry(type, r.value);
            for (uint32_t i = 0; i < entry.count; ++i) {
                if (pinyin && !TailOnlyPrefix(entry.items[i].pieces,
                                              StripApostrophes(tail), false)) {
                    continue;
                }
                net[s].es.push_back({s, target_col, entry.items[i].id,
                                     entry.items[i].pieces, 0, true, en});
            }
        }
    };

    // letter_bounds = greedy syllable walk (mirrors InitNet).
    // letter_is_syllable[i] is true iff segment i is a *terminal*
    // (non-extendable) pinyin syllable.
    std::vector<std::size_t> letter_bounds;
    std::vector<bool> letter_is_syllable;
    if (p > 0) {
        letter_bounds.push_back(0);
        std::size_t pos = 0;
        while (pos < p) {
            if (start[pos] == '\'') {
                ++pos;
                letter_bounds.push_back(pos);
                letter_is_syllable.push_back(false);
                continue;
            }
            bool terminal = false;
            std::size_t best = 1;
            for (std::size_t len = std::min(p - pos, std::size_t(6));
                 len >= 2; --len) {
                std::string ps(start.substr(pos, len));
                if (Dict::IsKnownPinyin(ps)) {
                    best = len;
                    terminal = !Dict::IsExtendablePinyin(ps);
                    break;
                }
            }
            pos += best;
            letter_bounds.push_back(pos);
            letter_is_syllable.push_back(terminal);
        }
    }

    // digit_bounds = greedy T9-syllable walk (mirrors letter_bounds).
    // digit_is_syllable[i] is true iff segment i is a *terminal*
    // (non-extendable) T9 syllable.
    std::vector<std::size_t> digit_bounds;
    std::vector<bool> digit_is_syllable;
    if (d > 0) {
        digit_bounds.push_back(0);
        std::size_t pos = 0;
        while (pos < d) {
            if (nums[pos] == '\'') {
                ++pos;
                digit_bounds.push_back(pos);
                digit_is_syllable.push_back(false);
                continue;
            }            bool terminal = false;
            std::size_t best = 1;
            for (std::size_t len = std::min(d - pos, std::size_t(6));
                 len >= 2; --len) {
                std::string_view span = nums.substr(pos, len);
                if (Dict::IsKnownT9Syllable(span)) {
                    best = len;
                    terminal = !Dict::IsExtendableT9Syllable(span);
                    break;
                }
            }
            pos += best;
            digit_bounds.push_back(pos);
            digit_is_syllable.push_back(terminal);
        }
    }

    for (std::size_t s = 0; s < total; ++s) {
        // === Prefix letter columns ===
        if (s < p) {
            if (start[s] == '\'') {
                net[s].es.push_back({s, s + 1, NotToken});
                continue;
            }

            std::string_view suffix = start.substr(s);
            emit_dat(s, Dict::LetterPinyin, suffix, p, true, false);

            continue;
        }

        // === Digit columns ===
        const std::size_t dpos = s - p;

        if (nums[dpos] == '\'') {
            net[s].es.push_back({s, s + 1, NotToken});
            continue;
        }

        // T9: expand digits to letters and search letter DATs
        std::string_view num_suffix = nums.substr(dpos);
        auto t9_emit = [&](Dict::DatType type, trie::DoubleArray::CharExpander expander,
                           std::size_t max_num, bool en) {
            auto results = dict_.Dat(type).PrefixSearchT9(
                num_suffix, expander, max_num);
            for (const auto& r : results) {
                std::size_t new_col = s + r.length;
                if (new_col > total) continue;
                auto entry = dict_.GetEntry(type, r.value);
                for (uint32_t i = 0; i < entry.count; ++i) {
                    emit(s, new_col, entry.items[i].id, entry.items[i].pieces, en);
                }
            }
        };
        // Pinyin DAT: lowercase only (no uppercase in pinyin)
        t9_emit(Dict::LetterPinyin, Dict::NumToLettersLower, 512, false);

        // Build T9 fuzzy edges from all enabled directed rules. Separate fuzzy
        // syllables can be combined in one query, so a dictionary token may
        // contain more than one fuzzy reading and still compete on its LM score.
        if (fuzzy_store != nullptr) {
            constexpr std::size_t kFuzzyWindow = 24;
            constexpr std::size_t kMaxFuzzySingles = 24;
            constexpr std::size_t kMaxFuzzyCombinations = 24;
            const std::size_t limit = std::min(num_suffix.size(), kFuzzyWindow);
            std::unordered_set<std::string> fuzzy_seen;
            struct DirectedRule {
                const char* source;
                const char* target;
                uint32_t category;
            };
            static constexpr DirectedRule kDirectedRules[] = {
                {"eng", "en", 0},
                {"beng", "ben", 0}, {"ben", "beng", 0},
                {"feng", "fen", 0}, {"fen", "feng", 0},
                {"geng", "gen", 0}, {"gen", "geng", 0},
                {"heng", "hen", 0}, {"hen", "heng", 0},
                {"keng", "ken", 0}, {"ken", "keng", 0},
                {"meng", "men", 0}, {"men", "meng", 0},
                {"peng", "pen", 0}, {"pen", "peng", 0},
                {"reng", "ren", 0}, {"ren", "reng", 0},
                {"seng", "sen", 0}, {"sen", "seng", 0},
                {"weng", "wen", 0}, {"wen", "weng", 0},
                {"zeng", "zen", 0}, {"zen", "zeng", 0},
                {"zheng", "zhen", 0}, {"cheng", "chen", 0}, {"sheng", "shen", 0},
                {"bing", "bin", 1}, {"bin", "bing", 1},
                {"jing", "jin", 1}, {"jin", "jing", 1},
                {"ling", "lin", 1}, {"lin", "ling", 1},
                {"ming", "min", 1}, {"min", "ming", 1},
                {"ping", "pin", 1}, {"pin", "ping", 1},
                {"qing", "qin", 1}, {"qin", "qing", 1},
                {"xing", "xin", 1}, {"xin", "xing", 1},
                {"ying", "yin", 1}, {"yin", "ying", 1},
                {"xong", "xiong", 2}, {"jong", "jiong", 2}, {"qong", "qiong", 2},
                {"cong", "cun", 3}, {"dong", "dun", 3}, {"gong", "gun", 3},
                {"hong", "hun", 3}, {"jong", "jun", 3}, {"kong", "kun", 3},
                {"long", "lun", 3}, {"qong", "qun", 3}, {"rong", "run", 3},
                {"song", "sun", 3}, {"tong", "tun", 3}, {"yong", "yun", 3},
                {"zong", "zun", 3},
                {"xong", "xun", 3}, {"jiong", "jun", 3},
                {"zhong", "zhun", 3}, {"chong", "chun", 3},
                {"shong", "shun", 3},
                {"xiong", "xun", 3},
                {"xuan", "xian", 6}, {"teng", "tun", 6}, {"xie", "xue", 6}, {"che", "ce", 6}
            };
            struct FuzzyEdit {
                std::size_t source_pos;
                std::string source_keys;
                std::string target_keys;
                std::string source;
                std::string target;
            };
            std::vector<FuzzyEdit> edits;
            for (const auto& rule : kDirectedRules) {
                if (rule.category < 4
                        && (fuzzy_pinyin_category_mask_ & (1u << rule.category)) == 0) continue;
                const std::string source_keys = LettersToKeys(rule.source);
                const std::string target_keys = LettersToKeys(rule.target);
                if (source_keys.empty() || target_keys.empty()) continue;
                for (std::size_t i = 0; i + source_keys.size() <= limit; ++i) {
                    if (num_suffix.substr(i, source_keys.size()) != source_keys) continue;
                    edits.push_back({i, source_keys, target_keys, rule.source, rule.target});
                }
            }
            std::sort(edits.begin(), edits.end(),
                [](const FuzzyEdit& a, const FuzzyEdit& b) {
                    if (a.source_pos != b.source_pos) return a.source_pos < b.source_pos;
                    return a.target < b.target;
                });

            auto emit_fuzzy_variant = [&](const std::vector<std::size_t>& selected) {
                if (selected.empty()) return;
                std::string variant(num_suffix.substr(0, limit));
                std::vector<FuzzyRestoreEdit> restore_edits;
                long total_delta = 0;
                std::size_t max_target_end = 0;
                for (const auto index : selected) {
                    const auto& edit = edits[index];
                    const std::size_t target_start = static_cast<std::size_t>(
                        static_cast<long>(edit.source_pos) + total_delta);
                    const std::size_t target_end = target_start + edit.target_keys.size();
                    restore_edits.push_back({target_start, edit.source, edit.target});
                    max_target_end = std::max(max_target_end, target_end);
                    total_delta += static_cast<long>(edit.target_keys.size())
                            - static_cast<long>(edit.source_keys.size());
                }
                for (auto it = selected.rbegin(); it != selected.rend(); ++it) {
                    const auto& edit = edits[*it];
                    variant.replace(edit.source_pos, edit.source_keys.size(), edit.target_keys);
                }
                auto results = dict_.Dat(Dict::LetterPinyin).PrefixSearchT9(
                    variant, Dict::NumToLettersLower, 256);
                for (const auto& r : results) {
                    if (r.length < max_target_end) continue;
                    const long typed_len_signed = static_cast<long>(r.length) - total_delta;
                    if (typed_len_signed <= 0) continue;
                    const std::size_t new_col = s + static_cast<std::size_t>(typed_len_signed);
                    if (new_col > total) continue;
                    auto entry = dict_.GetEntry(Dict::LetterPinyin, r.value);
                    for (uint32_t k = 0; k < entry.count; ++k) {
                        std::string restored;
                        if (!RestoreDirectedFuzzyPieces(entry.items[k].pieces,
                                restore_edits, &restored)) continue;
                        std::string key = std::to_string(entry.items[k].id);
                        key += '@';
                        key += std::to_string(new_col);
                        key += '@';
                        key += restored;
                        if (!fuzzy_seen.insert(std::move(key)).second) continue;
                        fuzzy_store->push_back(std::move(restored));
                        net[s].es.push_back({s, new_col, entry.items[k].id,
                                             fuzzy_store->back().c_str(), 0, false,
                                             false, true});
                    }
                }
            };

            // Emit single-rule edges first, round-robin by source position so
            // one spelling with several alternatives cannot crowd out another.
            std::vector<std::vector<std::size_t>> by_position;
            for (std::size_t i = 0; i < edits.size(); ++i) {
                if (by_position.empty()
                        || edits[by_position.back().front()].source_pos != edits[i].source_pos) {
                    by_position.emplace_back();
                }
                by_position.back().push_back(i);
            }
            std::size_t singles_emitted = 0;
            for (std::size_t round = 0; singles_emitted < kMaxFuzzySingles; ++round) {
                bool any = false;
                for (const auto& group : by_position) {
                    if (round >= group.size()) continue;
                    emit_fuzzy_variant({group[round]});
                    ++singles_emitted;
                    any = true;
                    if (singles_emitted >= kMaxFuzzySingles) break;
                }
                if (!any) break;
            }

            // Add multi-syllable combinations. Only non-overlapping source
            // syllables may be combined; combinations are capped to bound the
            // number of trie queries for long numeric inputs.
            std::vector<std::size_t> selected;
            std::size_t combinations_emitted = 0;
            auto visit_combinations = [&](auto&& self, std::size_t begin) -> void {
                if (combinations_emitted >= kMaxFuzzyCombinations) return;
                for (std::size_t i = begin; i < edits.size()
                        && combinations_emitted < kMaxFuzzyCombinations; ++i) {
                    if (!selected.empty()) {
                        const auto& previous = edits[selected.back()];
                        if (edits[i].source_pos
                                < previous.source_pos + previous.source_keys.size()) continue;
                    }
                    selected.push_back(i);
                    if (selected.size() >= 2) {
                        emit_fuzzy_variant(selected);
                        ++combinations_emitted;
                    }
                    if (i + 1 < edits.size()
                            && combinations_emitted < kMaxFuzzyCombinations) {
                        self(self, i + 1);
                    }
                    selected.pop_back();
                }
            };
            visit_combinations(visit_combinations, 0);
        }

    }

    // Letter-side boundary expansion (mirrors InitNet): fire FWWPP at
    // every later boundary target whose adjacent left segment is not
    // terminal. This path emits Chinese pinyin candidates only.
    if (expansion && p > 0) {
        for (std::size_t s_idx = 0; s_idx + 1 < letter_bounds.size(); ++s_idx) {
            std::size_t s = letter_bounds[s_idx];
            if (s >= p || start[s] == '\'') continue;

            bool saw_incomplete = false;
            for (std::size_t bi = s_idx + 1; bi < letter_bounds.size(); ++bi) {
                if (!letter_is_syllable[bi - 1]) saw_incomplete = true;
                if (!saw_incomplete) continue;
                std::size_t target = letter_bounds[bi];
                // Completion is only for the syllable being typed, i.e. at
                // the very end of the whole input.
                if (target != total) continue;
                auto prefix = start.substr(s, target - s);
                expand_dat(s, Dict::LetterPinyin, prefix, target, 512, true, false);
            }
        }
    }

    // Digit-side boundary expansion (T9 mirror of letter-side). For each
    // digit boundary s, walk AdvanceT9States forward; latch on first
    // non-terminal segment; emit completions at every later boundary
    // target. Drops the old per-column outer loop and 8-char hard cap.
    if (expansion && d > 0) {
        for (std::size_t s_bi = 0; s_bi + 1 < digit_bounds.size(); ++s_bi) {
            std::size_t s_dpos = digit_bounds[s_bi];
            std::size_t s = p + s_dpos;
            if (s_dpos >= d || nums[s_dpos] == '\'') continue;

            auto py_states = dict_.Dat(Dict::LetterPinyin).StartPinyinStates();
            bool saw_incomplete = false;
            std::size_t next_bi = s_bi + 1;

            for (std::size_t pos = s_dpos; pos < d; ++pos) {
                auto ch = static_cast<uint8_t>(nums[pos]);
                if (!py_states.empty()) {
                    dict_.Dat(Dict::LetterPinyin).AdvanceT9States(
                        py_states, ch, Dict::NumToLettersLower);
                }
                if (py_states.empty()) break;

                std::size_t target_dpos = pos + 1;
                if (next_bi >= digit_bounds.size()
                    || digit_bounds[next_bi] != target_dpos) continue;

                std::size_t seg_idx = next_bi - 1;
                if (!digit_is_syllable[seg_idx]) saw_incomplete = true;
                ++next_bi;
                if (!saw_incomplete) continue;

                std::size_t k = target_dpos - s_dpos;
                // Completion is only for the syllable being typed, i.e. at
                // the very end of the whole input.
                if (p + target_dpos != total) continue;
                const std::string typed_keys =
                    StripApostrophes(nums.substr(s_dpos, k));
                auto emit_cn = [&](const std::vector<trie::DoubleArray::PinyinState>& sts) {
                    auto comps = dict_.Dat(Dict::LetterPinyin)
                        .CollectCompletionsPinyin(sts, k, 1024, /*stop_at_sep=*/true);
                    for (const auto& r : comps) {
                        auto entry = dict_.GetEntry(Dict::LetterPinyin, r.value);
                        for (uint32_t i = 0; i < entry.count; ++i) {
                            if (!TailOnlyPrefix(entry.items[i].pieces, typed_keys, true)) {
                                continue;
                            }
                            net[s].es.push_back({s, s + k, entry.items[i].id,
                                                 entry.items[i].pieces, 0, true,
                                                 false});
                        }
                    }
                };
                emit_cn(py_states);
            }
        }
    }

    // T9 lattice: only Chinese pinyin-DAT edges are generated. Retain the
    // existing exact-before-expansion preference for each destination and
    // defensively discard any English edge restored or introduced upstream.
    auto tier_of = [](const Link& e) -> uint8_t {
        if (e.id == NotToken) return 0;
        return e.expansion ? 1 : 0;
    };
    std::vector<uint8_t> best_py(total + 2, 0xFF);
    for (std::size_t i = 0; i < total; ++i) {
        auto& edges = net[i].es;
        if (edges.empty()) continue;
        edges.erase(std::remove_if(edges.begin(), edges.end(),
            [](const Link& e) { return e.id != NotToken && e.english; }),
            edges.end());
        for (const auto& e : edges) {
            const uint8_t tier = tier_of(e);
            if (tier < best_py[e.end]) best_py[e.end] = tier;
        }
        edges.erase(std::remove_if(edges.begin(), edges.end(),
            [&](const Link& e) {
                return e.id != NotToken && tier_of(e) > best_py[e.end];
            }), edges.end());
        for (const auto& e : edges) best_py[e.end] = 0xFF;
    }

    net[total].es.push_back({total, total + 1, NotToken});
}

std::string Sime::AbbreviatePieces(const char* full_pieces,
                                   std::string_view input) {
    // Parse syllables from full_pieces.
    struct Syl { const char* begin; std::size_t len; };
    std::vector<Syl> syls;
    for (const char* p = full_pieces; *p; ) {
        const char* s = p;
        while (*p && *p != '\'') ++p;
        if (p > s) syls.push_back({s, static_cast<std::size_t>(p - s)});
        if (*p == '\'') ++p;
    }
    if (syls.empty()) return full_pieces;

    // Check if input char matches a syllable letter.
    auto charMatch = [](char ic, char sc) -> bool {
        if (ic == sc) return true;
        if (ic >= '2' && ic <= '9') {
            const char* letters = Dict::NumToLettersLower(
                static_cast<uint8_t>(ic));
            for (const char* l = letters; *l; ++l) {
                if (*l == sc) return true;
            }
        }
        return false;
    };

    // Find the max prefix length of syllable syl that matches input
    // starting at ipos. Returns 0 if first char doesn't match.
    auto maxMatch = [&](const Syl& syl, std::size_t ipos) -> std::size_t {
        std::size_t matched = 0;
        for (std::size_t k = 0; k < syl.len && ipos + k < input.size()
                 && input[ipos + k] != '\''; ++k) {
            if (!charMatch(input[ipos + k], syl.begin[k])) break;
            ++matched;
        }
        return matched;
    };

    // Recursive search: for each syllable, try lengths 1..max (prefer
    // shorter = more abbreviated). Return true if all syllables can be
    // covered consuming all input non-separator chars.
    std::vector<std::size_t> chosen(syls.size(), 0);

    std::function<bool(std::size_t, std::size_t)> solve =
        [&](std::size_t si, std::size_t ipos) -> bool {
        // Skip input separators.
        while (ipos < input.size() && input[ipos] == '\'') ++ipos;
        if (si == syls.size()) return ipos >= input.size();
        if (ipos >= input.size()) return false;
        std::size_t mm = maxMatch(syls[si], ipos);
        if (mm == 0) return false;
        for (std::size_t len = 1; len <= mm; ++len) {
            chosen[si] = len;
            // Skip any input separator after the consumed digits.
            std::size_t next_ipos = ipos + len;
            if (solve(si + 1, next_ipos)) return true;
        }
        return false;
    };

    if (!solve(0, 0)) {
        // Fallback: greedy (original behavior) — shouldn't normally happen.
        return full_pieces;
    }

    // Build result from chosen lengths.
    std::string result;
    for (std::size_t i = 0; i < syls.size(); ++i) {
        if (i > 0) result += '\'';
        result.append(syls[i].begin, chosen[i]);
    }
    return result;
}

std::string Sime::ExtractUnits(const std::vector<Link>& path,
                               std::string_view input) {
    std::string py;
    for (const auto& link : path) {
        if (link.id == NotToken) continue;
        if (!link.pieces || link.pieces[0] == '\0') continue;
        if (!py.empty()) py += '\'';
        py += AbbreviatePieces(link.pieces,
                               input.substr(link.start, link.end - link.start));
    }
    return py;
}

std::string Sime::ExtractText(const std::vector<Link>& path) const {
    std::u32string u32;
    for (const auto& link : path) {
        u32 += ToText(link);
    }
    return TextFromU32(u32);
}

std::string Sime::TextFromU32(std::u32string& u32) {
    for (auto& ch : u32) {
        if (ch == 0x2581) ch = U' ';
    }
    return ustr::FromU32(u32);
}

std::vector<TokenID> Sime::ExtractTokens(
    const std::vector<Link>& path) const {
    std::vector<TokenID> ids;
    for (const auto& link : path) {
        if (link.id == NotToken) continue;
        ids.push_back(link.id);
    }
    return ids;
}

bool Sime::DecodeManualRunFromCache(
    std::string_view joined,
    std::vector<DecodeResult>& results) const {
    std::lock_guard<std::mutex> lock(decode_mutex_);
    results.clear();
    if (!ready_ || joined.empty()) return false;
    // Reuse the first column of the unified full-lattice cache. A confirmed
    // run may be a complete prefix of a longer cached input, but it must end
    // on a recorded complete-syllable boundary.
    const CachedManualLattice* cached_lattice = nullptr;
    std::size_t source_length = std::numeric_limits<std::size_t>::max();
    for (const auto& item : manual_edge_cache_) {
        const std::string& source = item.first;
        if (source.size() < joined.size()
                || source.compare(0, joined.size(), joined.data(), joined.size()) != 0) {
            continue;
        }
        const auto& candidate = item.second;
        if (joined.size() >= candidate.columns.size()
                || std::find(candidate.syllable_boundaries.begin(),
                             candidate.syllable_boundaries.end(), joined.size())
                    == candidate.syllable_boundaries.end()) {
            continue;
        }
        if (source.size() < source_length) {
            cached_lattice = &candidate;
            source_length = source.size();
        }
    }
    if (cached_lattice == nullptr) return false;
    const auto& cached_edges = cached_lattice->columns[0];
    if (cached_edges.empty()) return false;

    const float_t penalty_per_unit =
        std::abs(scorer_.UnknownPenalty()) / DistancePenalty;
    const bool short_input = joined.size() <= 4;
    const float_t expansion_penalty = short_input
        ? ExpansionPenaltyShort : ExpansionPenalty;
    std::vector<DecodeResult> best_entries;
    std::unordered_map<std::string, std::size_t> index_by_text;
    for (const auto& cached : cached_edges) {
        if (cached.english || cached.end > joined.size()
                || cached.id == NotToken) continue;
        Link edge;
        edge.start = 0;
        edge.end = cached.end;
        edge.id = cached.id;
        edge.pieces = cached.pieces.c_str();
        edge.expansion = cached.expansion;
        edge.english = cached.english;
        edge.fuzzy = cached.fuzzy;
        float_t en_penalty = 0.0f;
        if (edge.english) {
            const bool full_cover = edge.end == joined.size();
            en_penalty = (full_cover && !short_input)
                ? EnglishPenalty : EnglishPenaltyShort;
        }
        edge.penalty = en_penalty
            + (edge.expansion ? expansion_penalty : 0.0f);
        std::u32string text_u32 = ToText(edge);
        if (text_u32.empty()) continue;
        std::string text_utf8 = TextFromU32(text_u32);
        if (text_utf8.empty() || blocked_texts_.contains(text_utf8)) continue;
        const std::size_t distance = joined.size() > edge.end
            ? joined.size() - edge.end : 0;
        const float_t dist_penalty =
            static_cast<float_t>(distance) * penalty_per_unit;
        const auto slice = joined.substr(0, edge.end);
        Scorer::Pos pos{};
        Scorer::Pos next{};
        const float_t score = -scorer_.ScoreMove(pos, edge.id, next)
            - dist_penalty - edge.penalty;
        std::string edge_py = edge.pieces
            ? AbbreviatePieces(edge.pieces, slice) : "";
        PushBestLayer2Entry(best_entries, index_by_text,
            {std::move(text_utf8), std::move(edge_py),
             ExtractTokens({edge}), score, edge.end});
    }
    std::sort(best_entries.begin(), best_entries.end(),
        [](const DecodeResult& a, const DecodeResult& b) {
            return a.score > b.score;
        });
    results = std::move(best_entries);
    return true;
}

std::vector<DecodeResult> Sime::DecodeNumSentence(
    std::string_view nums,
    std::string_view start,
    std::size_t extra) const {
    return DecodeNumSentence(nums, start, {}, extra);
}

std::vector<DecodeResult> Sime::DecodeNumSentence(
    std::string_view nums,
    std::string_view start,
    const std::vector<TokenID>& context,
    std::size_t extra) const {
    std::lock_guard<std::mutex> lock(decode_mutex_);
    std::vector<DecodeResult> results;
    if (!ready_) return results;
    MaybeTrimCaches();
    for (char c : nums) {
        if (c == '\'') continue;
        if (c < '2' || c > '9') return results;
    }
    if (nums.empty() && start.empty()) return results;

    const std::size_t p = start.size();
    const std::size_t d = nums.size();
    const std::size_t total = p + d;
    std::string combined_input(start);
    combined_input += nums;

    std::vector<Node> net;
    // [PD-V23] Owns the typed-spelling readings of fuzzy edges for this decode.
    std::deque<std::string> fuzzy_store;
    const bool restored_from_cache =
        RestoreManualEdges(combined_input, net, &fuzzy_store);
    if (!restored_from_cache) {
        InitNumNet(start, nums, net, /*expansion=*/true,
                fuzzy_pinyin_enabled_ ? &fuzzy_store : nullptr);
        CacheManualEdges(combined_input, net);
    }
    // Penalties depend on the new suffix's total length and origin, so they
    // are recalculated even when the raw candidate edges come from cache.
    ComputeEdgePenalties(net, combined_input);
    // Preserve exact one-character matches for a complete T9 input before
    // NodeSize pruning. Common syllables can have a long character tail; a
    // low-frequency but valid character must remain reachable by scrolling.
    std::vector<Link> full_single_char_edges;
    // [PD-V10] Also when the whole input is a syllable the user fixed as letters
    // (start non-empty, nums empty): the candidate list for a tapped syllable must
    // reach every character, including rare ones cut by NodeSize.
    if ((!start.empty() || !nums.empty()) && nums.find('\'') == std::string_view::npos) {
        for (const auto& edge : net[0].es) {
            if (edge.id == NotToken || edge.english || edge.expansion
                    || edge.end != total) continue;
            std::u32string token = ToText(edge);
            if (!token.empty() && token.front() == 0x2581) {
                token.erase(token.begin());
            }
            if (token.size() == 1) full_single_char_edges.push_back(edge);
        }
    }
    // Keep distinct T9 edges until an incoming beam state supplies its real
    // language-model context. Pruning them earlier with an empty context can
    // discard words that are strong continuations of the confirmed sentence.
    for (auto& col : net) PruneNode(col.es, nullptr,
                                    /*defer_contextual_pruning=*/true);
    for (auto& col : net) col.states.SetMaxTop(T9BeamSize);
    State init = InitialState(context);
    net[0].states.Insert(init);
    Process(net, /*contextual_t9_pruning=*/true);

    // See DecodeSentence: Layer 1 dedups with a local set so beam members
    // that don't make the 1+extra cut remain eligible for Layer 2.
    std::unordered_set<std::string> dedup;
    const float_t penalty_per_unit =
        std::abs(scorer_.UnknownPenalty()) / DistancePenalty;

    // Record every cumulative text prefix in each full-sentence path. A Layer 2
    // phrase can correspond to several consecutive tokens in Layer 1.
    std::unordered_map<std::string,
        std::vector<std::pair<std::string, std::size_t>>> l1_prefix_ends;

    // === Layer 1: Full sentence N-best ===
    // (frag_penalty is already in beam scores via edge.penalty)
    {
        const auto tail = net[total + 1].states.GetStates();
        const std::size_t scan = std::min<std::size_t>(T9BeamSize, tail.size());
        const std::size_t full_cnt = start.size() + d;
        std::vector<DecodeResult> l1;
        l1.reserve(scan);
        std::unordered_set<std::string> l1_seen;
        for (std::size_t rank = 0; rank < scan; ++rank) {
            auto path = Backtrace(tail[rank], total + 1);
            std::string text = ExtractText(path);
            if (text.empty() || blocked_texts_.contains(text)
                || !l1_seen.insert(text).second) continue;
            std::string py = ExtractUnits(path, combined_input);

            std::u32string prefix_u32;
            for (const auto& link : path) {
                if (link.id == NotToken) continue;
                const std::u32string token = ToText(link);
                for (char32_t ch : token) {
                    if (ch != 0x2581) prefix_u32.push_back(ch);
                }
                if (!prefix_u32.empty()) {
                    std::u32string prefix_copy = prefix_u32;
                    l1_prefix_ends[text].emplace_back(
                        TextFromU32(prefix_copy), link.end);
                }
            }

            l1.push_back({std::move(text), std::move(py),
                          ExtractTokens(path),
                          -tail[rank].score, full_cnt,
                          std::any_of(path.begin(), path.end(),
                              [](const Link& link) { return link.english; })});
        }
        std::sort(l1.begin(), l1.end(),
                  [](const DecodeResult& a, const DecodeResult& b) {
                      return a.score > b.score;
                  });
        // Keep the original GRU candidate range: only Beam Top 10 candidates
        // enter the unified T9 GRU reranking pool.
        if (l1.size() > kGruT9Candidates) {
            l1.resize(kGruT9Candidates);
        }
        RerankWithGru(l1, gru_.get(), true);
        ApplyWordPhraseWeights(l1, user_sentence_, word_phrase_weight_model_,
                               user_sentence_enabled_);
        const std::size_t full_limit = 1 + extra;
        for (std::size_t i = 0; i < l1.size() && results.size() < full_limit;
             ++i) {
            dedup.insert(l1[i].text);
            results.push_back(std::move(l1[i]));
        }
    }

    // === Layer 2: unigram alternatives at column 0 ===
    // All entries (exact + expansion) compete on score; penalty is
    // already in the score so no separate exact/abbrev tiering.
    const std::size_t l2_start = results.size();
    std::vector<DecodeResult> best_l2;
    std::unordered_map<std::string, std::size_t> l2_index_by_text;

    std::unordered_map<std::string, std::size_t> top_prefix_ends;
    if (!results.empty()) {
        const auto found = l1_prefix_ends.find(results.front().text);
        if (found != l1_prefix_ends.end()) {
            for (const auto& prefix : found->second) {
                top_prefix_ends.emplace(prefix.first, prefix.second);
            }
        }
    }
    std::unordered_set<std::string> aligned_texts;
    std::unordered_map<std::string, float_t> best_variant_score;

    // Skip leading apostrophe-only columns (those carry only a NotToken
    // sentinel edge). Without this, an input that starts with `'` (e.g.
    // a leftover after partial commit) leaves Layer 2 with zero candidates.
    std::size_t l2_col = 0;
    while (l2_col < total && net[l2_col].es.size() == 1 &&
           net[l2_col].es[0].id == NotToken) {
        ++l2_col;
    }
    for (const auto& edge : net[l2_col].es) {
        if (edge.id == NotToken) continue;

        std::u32string text_u32 = ToText(edge);
        if (text_u32.empty()) continue;

        std::u32string alignment_u32;
        for (char32_t ch : text_u32) {
            if (ch != 0x2581) alignment_u32.push_back(ch);
        }
        std::string alignment_text = TextFromU32(alignment_u32);

        std::string text_utf8 = TextFromU32(text_u32);
        if (blocked_texts_.contains(text_utf8) || dedup.contains(text_utf8)) continue;

        std::size_t distance = (total > edge.end) ? (total - edge.end) : 0;
        float_t dist_penalty =
            static_cast<float_t>(distance) * penalty_per_unit;

        auto slice = std::string_view(combined_input).substr(
            edge.start, edge.end - edge.start);

        // Use edge.penalty (English + expansion, set by
        // ComputeEdgePenalties) so L2 score sits on the same coordinate
        // system as L1: -(LM unigram + edge.penalty) - dist_penalty.
        Scorer::Pos epos{};
        Scorer::Pos enext{};
        float_t score = -scorer_.ScoreMove(epos, edge.id, enext)
                        - dist_penalty - edge.penalty;

        std::string edge_py = edge.pieces
            ? AbbreviatePieces(edge.pieces, slice)
            : "";
        std::size_t cnt = edge.end;
        auto best = best_variant_score.emplace(text_utf8, score);
        if (!best.second && score > best.first->second) best.first->second = score;

        const auto aligned = top_prefix_ends.find(alignment_text);
        if (aligned != top_prefix_ends.end()) {
            if (aligned_texts.contains(text_utf8)) continue;
            if (edge.end == aligned->second) {
                aligned_texts.insert(text_utf8);
                DecodeResult entry{text_utf8, std::move(edge_py),
                                   ExtractTokens({edge}), score, edge.end};
                const auto at = l2_index_by_text.find(text_utf8);
                if (at == l2_index_by_text.end()) {
                    l2_index_by_text.emplace(text_utf8, best_l2.size());
                    best_l2.push_back(std::move(entry));
                } else {
                    best_l2[at->second] = std::move(entry);
                }
                continue;
            }
        }

        PushBestLayer2Entry(
            best_l2,
            l2_index_by_text,
            {std::move(text_utf8), std::move(edge_py),
             ExtractTokens({edge}), score, cnt});
    }

    // These edges were removed only by the per-span beam cap, not by the
    // dictionary or pinyin matcher. Add them to the same score-sorted Layer 2
    // pool; ordinary higher-frequency candidates retain their ranking.
    for (const auto& edge : full_single_char_edges) {
        std::u32string token = ToText(edge);
        if (!token.empty() && token.front() == 0x2581) {
            token.erase(token.begin());
        }
        if (token.size() != 1) continue;
        std::string text_utf8 = TextFromU32(token);
        if (text_utf8.empty() || blocked_texts_.contains(text_utf8)
            || dedup.contains(text_utf8)) continue;

        auto slice = std::string_view(combined_input).substr(
            edge.start, edge.end - edge.start);
        Scorer::Pos epos{};
        Scorer::Pos enext{};
        float_t score = -scorer_.ScoreMove(epos, edge.id, enext)
                        - edge.penalty;
        std::string edge_py = edge.pieces
            ? AbbreviatePieces(edge.pieces, slice)
            : "";
        PushBestLayer2Entry(
            best_l2,
            l2_index_by_text,
            {std::move(text_utf8), std::move(edge_py),
             ExtractTokens({edge}), score, edge.end});
    }

    for (const auto& text : aligned_texts) {
        const auto at = l2_index_by_text.find(text);
        const auto best = best_variant_score.find(text);
        if (at != l2_index_by_text.end() && best != best_variant_score.end()
                && best->second > best_l2[at->second].score) {
            best_l2[at->second].score = best->second;
        }
    }

    ApplyWordPhraseWeights(best_l2, user_sentence_,
                           word_phrase_weight_model_, user_sentence_enabled_);
    for (auto& entry : best_l2) {
        results.push_back(std::move(entry));
    }
    auto by_score = [](const DecodeResult& a, const DecodeResult& b) {
        return a.score > b.score;
    };
    // Sort the L2 tail (everything after the L1 sentence head) by score —
    // exact and expansion entries compete on equal footing.
    std::sort(results.begin() + l2_start, results.end(), by_score);

    return results;
}

std::vector<DecodeResult> Sime::DecodeNumStr(
    std::string_view nums,
    std::string_view start,
    std::size_t num) const {
    std::lock_guard<std::mutex> lock(decode_mutex_);
    std::vector<DecodeResult> results;
    if (!ready_) return results;
    MaybeTrimCaches();
    for (char c : nums) {
        if (c == '\'') continue;
        if (c < '2' || c > '9') return results;
    }
    if (nums.empty() && start.empty()) return results;

    const std::size_t max_top = num == 0 ? 1 : num;
    const std::size_t total = start.size() + nums.size();
    std::string combined_input(start);
    combined_input += nums;

    std::vector<Node> net;
    InitNumNet(start, nums, net, /*expansion=*/false);
    ComputeEdgePenalties(net, combined_input);
    for (auto& col : net) PruneNode(col.es);

    for (auto& col : net) col.states.SetMaxTop(BeamSize);
    State init = InitialState();
    net[0].states.Insert(init);
    Process(net);

    auto tail_states = net.back().states.GetStates();
    std::unordered_set<std::string> dedup;
    for (std::size_t rank = 0;
         rank < tail_states.size() && results.size() < max_top; ++rank) {
        auto path = Backtrace(tail_states[rank], total + 1);
        std::string text = ExtractText(path);
        if (text.empty() || !dedup.insert(text).second) continue;
        std::string py = ExtractUnits(path, combined_input);
        results.push_back({std::move(text), std::move(py),
                           ExtractTokens(path),
                           -tail_states[rank].score,
                           start.size() + nums.size()});
    }

    return results;
}

namespace {

std::string NormalizeInput(std::string_view input) {
    std::string lower;
    lower.reserve(input.size());
    for (char c : input) {
        if (c == '\'') {
            lower.push_back(c);
        } else if (c == ' ') {
            // Space → ▁ (U+2581, UTF-8: E2 96 81)
            lower.push_back(static_cast<char>(0xE2));
            lower.push_back(static_cast<char>(0x96));
            lower.push_back(static_cast<char>(0x81));
        } else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
            lower.push_back(c);
        }
    }
    return lower;
}

} // namespace

std::vector<DecodeResult> Sime::DecodeStr(
    std::string_view input,
    std::size_t num) const {
    std::lock_guard<std::mutex> lock(decode_mutex_);
    std::vector<DecodeResult> results;
    if (!ready_ || input.empty()) return results;
    MaybeTrimCaches();

    std::string lower = NormalizeInput(input);
    if (lower.empty()) return results;

    std::vector<Node> net;
    InitNet(lower, net, /*expansion=*/false);
    ComputeEdgePenalties(net, lower);
    for (auto& col : net) PruneNode(col.es);

    const std::size_t max_top = num == 0 ? 1 : num;
    for (auto& col : net) col.states.SetMaxTop(BeamSize);
    State init = InitialState();
    net[0].states.Insert(init);
    Process(net);

    const auto tail_states = net.back().states.GetStates();
    std::unordered_set<std::string> dedup;
    for (std::size_t rank = 0;
         rank < tail_states.size() && results.size() < max_top; ++rank) {
        auto path = Backtrace(tail_states[rank], net.size() - 1);
        if (path.empty()) continue;
        std::string text = ExtractText(path);
        if (text.empty() || !dedup.insert(text).second) continue;
        std::string py = ExtractUnits(path, lower);
        results.push_back({std::move(text), std::move(py),
                           ExtractTokens(path),
                           -tail_states[rank].score, input.size()});
    }
    return results;
}

void Sime::InitNet(std::string_view input,
                      std::vector<Node>& net,
                      bool expansion) const {
    const std::size_t total = input.size();
    net.clear();
    net.resize(total + 2);

    auto emit = [&](std::size_t s, std::size_t new_col,
                    TokenID tid, const char* pieces,
                    bool en = false) {
        net[s].es.push_back({s, new_col, tid, pieces, 0, false, en});
    };

    // Greedy syllable walk. seg_is_syllable[i] is true iff segment i is a
    // *terminal* (non-extendable) known pinyin syllable. Extendable
    // syllables like "xu" (→ xue/xun/xuan) are flagged false so the
    // expansion gate fires through them — the user may have abbreviated a
    // longer syllable to its prefix. best=1 fallback and apostrophe
    // segments are also incomplete.
    std::vector<std::size_t> seg_bounds;
    std::vector<bool> seg_is_syllable;
    {
        seg_bounds.push_back(0);
        std::size_t pos = 0;
        while (pos < total) {
            if (input[pos] == '\'') {
                ++pos;
                seg_bounds.push_back(pos);
                seg_is_syllable.push_back(false);
                continue;
            }
            bool terminal = false;
            std::size_t best = 1;
            for (std::size_t len = std::min(total - pos, std::size_t(6));
                 len >= 2; --len) {
                std::string p(input.substr(pos, len));
                if (Dict::IsKnownPinyin(p)) {
                    best = len;
                    terminal = !Dict::IsExtendablePinyin(p);
                    break;
                }
            }
            pos += best;
            seg_bounds.push_back(pos);
            seg_is_syllable.push_back(terminal);
        }
    }

    for (std::size_t s = 0; s < total; ++s) {
        if (input[s] == '\'') {
            net[s].es.push_back({s, s + 1, NotToken});
            continue;
        }

        std::string_view suffix = input.substr(s);

        auto emit_results = [&](const std::vector<trie::SearchResult>& results,
                                Dict::DatType type, bool en) {
            for (const auto& r : results) {
                auto entry = dict_.GetEntry(type, r.value);
                for (uint32_t i = 0; i < entry.count; ++i) {
                    emit(s, s + r.length, entry.items[i].id,
                         entry.items[i].pieces, en);
                }
            }
        };

        emit_results(
            dict_.Dat(Dict::LetterPinyin).PrefixSearchPinyin(suffix, 512, 2),
            Dict::LetterPinyin, false);
    }

    // Boundary-driven expansion: walk forward; once any segment in the
    // span is incomplete (non-terminal pinyin or best=1 fallback), fire
    // FWWPP at every subsequent boundary target. Latching catches
    // "incomplete-then-terminal" spans like "qchuang" → 起床, where the
    // first seg (q) is incomplete but the trailing seg (chuang) is
    // terminal — without the latch, PSPinyin can't reach 起床 because
    // it drops fuzzy states. English tail completion fires per boundary
    // if any non-terminal segment remains in the suffix.
    if (expansion) {
        for (std::size_t s_idx = 0; s_idx + 1 < seg_bounds.size(); ++s_idx) {
            std::size_t s = seg_bounds[s_idx];
            if (s >= total || input[s] == '\'') continue;

            bool saw_incomplete = false;
            for (std::size_t bi = s_idx + 1; bi < seg_bounds.size(); ++bi) {
                if (!seg_is_syllable[bi - 1]) saw_incomplete = true;
                if (!saw_incomplete) continue;
                std::size_t target = seg_bounds[bi];
                // Completion is only for the syllable being typed, i.e. at
                // the very end of the input.
                if (target != total) continue;
                auto raw_prefix = input.substr(s, target - s);
                std::string prefix;
                prefix.reserve(raw_prefix.size());
                for (char c : raw_prefix) {
                    if (c != '\'') prefix.push_back(c);
                }
                auto results = dict_.Dat(Dict::LetterPinyin)
                    .FindWordsWithPrefixPinyin(prefix, 512, 2);
                for (const auto& r : results) {
                    auto entry = dict_.GetEntry(Dict::LetterPinyin, r.value);
                    for (uint32_t i = 0; i < entry.count; ++i) {
                        if (!TailOnlyPrefix(entry.items[i].pieces, prefix, false)) {
                            continue;
                        }
                        net[s].es.push_back({s, target, entry.items[i].id,
                                             entry.items[i].pieces, 0, true,
                                             false});
                    }
                }
            }
        }
    }

    // Chinese pinyin lattice: keep only Chinese edges, then retain the
    // existing exact-before-expansion preference for each destination.
    auto tier_of = [](const Link& e) -> uint8_t {
        if (e.id == NotToken) return 0;
        return e.expansion ? 1 : 0;
    };
    std::vector<uint8_t> best_py(total + 2, 0xFF);
    for (std::size_t i = 0; i < total; ++i) {
        auto& edges = net[i].es;
        if (edges.empty()) continue;
        edges.erase(std::remove_if(edges.begin(), edges.end(),
            [](const Link& e) { return e.id != NotToken && e.english; }),
            edges.end());
        for (const auto& e : edges) {
            const uint8_t tier = tier_of(e);
            if (tier < best_py[e.end]) best_py[e.end] = tier;
        }
        edges.erase(std::remove_if(edges.begin(), edges.end(),
            [&](const Link& e) {
                return e.id != NotToken && tier_of(e) > best_py[e.end];
            }), edges.end());
        for (const auto& e : edges) best_py[e.end] = 0xFF;
    }

    net[total].es.push_back({total, total + 1, NotToken});
}

void Sime::PruneNode(std::vector<Link>& edges,
                     std::unordered_map<TokenID, float_t>* score_cache,
                     bool defer_contextual_pruning) const {
    if (edges.empty() || (edges.size() <= NodeSize &&
                          !defer_contextual_pruning)) return;

    // Group by span = end - start (bounded by max word length ≤ ~12).
    std::size_t max_span = 0;
    for (const auto& e : edges) {
        std::size_t span = e.end - e.start;
        if (span > max_span) max_span = span;
    }
    std::vector<std::vector<std::size_t>> groups(max_span + 1);
    for (std::size_t i = 0; i < edges.size(); ++i) {
        groups[edges[i].end - edges[i].start].push_back(i);
    }

    auto get_score = [&](TokenID id) -> float_t {
        if (id == NotToken) return 0.0;
        if (score_cache) {
            auto it = score_cache->find(id);
            if (it != score_cache->end()) return it->second;
            Scorer::Pos ppos{};
            Scorer::Pos pnext{};
            float_t s = scorer_.ScoreMove(ppos, id, pnext);
            score_cache->emplace(id, s);
            return s;
        }
        Scorer::Pos ppos{};
        Scorer::Pos pnext{};
        return scorer_.ScoreMove(ppos, id, pnext);
    };

    std::vector<Link> pruned;
    pruned.reserve(edges.size());

    for (auto& indices : groups) {
        if (indices.empty()) continue;

        // Multiple spelling paths can reach the same token over the same
        // lattice span. They create the same language-model transition and
        // displayed token, so retaining all of them wastes the per-span
        // NodeSize budget and can evict distinct candidates. Keep the path
        // with the lowest effective penalty; prefer exact, non-expansion,
        // non-English paths when penalties tie. Structural sentinels remain.
        std::vector<std::size_t> unique_indices;
        unique_indices.reserve(indices.size());
        std::unordered_map<TokenID, std::size_t> best_by_token;
        best_by_token.reserve(indices.size());
        for (const auto idx : indices) {
            const auto& candidate = edges[idx];
            if (candidate.id == NotToken) {
                unique_indices.push_back(idx);
                continue;
            }
            const auto found = best_by_token.find(candidate.id);
            if (found == best_by_token.end()) {
                best_by_token.emplace(candidate.id, unique_indices.size());                unique_indices.push_back(idx);
                continue;
            }
            auto& kept_idx = unique_indices[found->second];
            const auto& kept = edges[kept_idx];
            const auto candidate_rank = std::tuple{
                candidate.penalty, candidate.expansion, candidate.english};
            const auto kept_rank = std::tuple{
                kept.penalty, kept.expansion, kept.english};
            if (candidate_rank < kept_rank) kept_idx = idx;
        }

        if (defer_contextual_pruning || unique_indices.size() <= NodeSize) {
            for (const auto idx : unique_indices) pruned.push_back(edges[idx]);
            continue;
        }

        // Single-key sort: estimate first-pass beam cost as
        //   unigram_score + edge.penalty
        // edge.penalty already encodes the English / expansion penalties
        // set by ComputeEdgePenalties.
        std::vector<std::pair<float_t, std::size_t>> scored;
        scored.reserve(unique_indices.size());
        for (auto idx : unique_indices) {
            float_t cost = get_score(edges[idx].id) + edges[idx].penalty;
            scored.emplace_back(cost, idx);
        }
        std::partial_sort(scored.begin(),
                          scored.begin() + static_cast<std::ptrdiff_t>(NodeSize),
                          scored.end());

        for (std::size_t i = 0; i < NodeSize; ++i) {
            pruned.push_back(edges[scored[i].second]);
        }
    }

    edges = std::move(pruned);
}

State Sime::InitialState(const std::vector<TokenID>& context) const {
    Scorer::Pos pos = scorer_.StartPos();
    TokenID last = NotToken;
    const std::size_t usable =
        static_cast<std::size_t>(std::max(scorer_.Num() - 1, 1));
    const std::size_t begin = context.size() > usable
                                  ? context.size() - usable
                                  : 0;
    for (std::size_t i = begin; i < context.size(); ++i) {
        TokenID token = context[i];
        if (token == NotToken) {
            continue;
        }
        Scorer::Pos next{};
        scorer_.ScoreMove(pos, token, next);
        scorer_.Back(next);
        pos = next;
        last = token;
    }
    return State(0.0, 0, pos, nullptr, last);
}

void Sime::Process(std::vector<Node>& net,
                   bool contextual_t9_pruning) const {
    for (std::size_t col = 0; col < net.size(); ++col) {
        auto& column = net[col];
        std::vector<std::vector<State>> by_span;
        if (contextual_t9_pruning) by_span.resize(net.size() - col);
        for (auto it = column.states.begin(); it != column.states.end(); ++it) {
            const auto& value = *it;
            if (!contextual_t9_pruning) {
                // Preserve the existing full-pinyin and simple T9 path.
                for (const auto& word : column.es) {
                    Scorer::Pos cur_pos = value.pos;
                    Scorer::Pos next_pos{};
                    float_t step = scorer_.ScoreMove(cur_pos, word.id, next_pos);
                    scorer_.Back(next_pos);
                    cur_pos = next_pos;

                    float_t user_adjust = 0.0;
                    if (user_sentence_enabled_) {
                        user_adjust = user_sentence_.CostAdjustment(
                            value.backtrace_token, word.id, step);
                    }
                    float_t next_cost =
                        value.score + step + word.penalty + user_adjust;
                    State next(next_cost, word.end, cur_pos, &value, word.id,
                               word.pieces, word.english);
                    net[word.end].states.Insert(next);
                }
                continue;
            }

            // Reuse span buckets across incoming beam states at this column.
            // Their contents are copied into destination states before the next
            // clear, so this removes repeated allocations without changing pruning.
            for (auto& candidates : by_span) candidates.clear();
            for (const auto& word : column.es) {
                Scorer::Pos cur_pos = value.pos;
                Scorer::Pos next_pos{};
                float_t step = scorer_.ScoreMove(cur_pos, word.id, next_pos);
                scorer_.Back(next_pos);
                cur_pos = next_pos;

                float_t user_adjust = 0.0;
                if (user_sentence_enabled_) {
                    user_adjust = user_sentence_.CostAdjustment(
                        value.backtrace_token, word.id, step);
                }
                const float_t next_cost =
                    value.score + step + word.penalty + user_adjust;
                by_span[word.end - col].emplace_back(
                    next_cost, word.end, cur_pos, &value, word.id, word.pieces,
                    word.english);
            }

            for (auto& candidates : by_span) {
                if (candidates.empty()) continue;
                if (candidates.size() > NodeSize) {
                    std::partial_sort(
                        candidates.begin(),
                        candidates.begin() + static_cast<std::ptrdiff_t>(NodeSize),
                        candidates.end());
                    candidates.resize(NodeSize);
                }
                for (const auto& candidate : candidates) {
                    net[candidate.now].states.Insert(candidate);
                }
            }
        }
    }
}

std::vector<Sime::Link> Sime::Backtrace(
    const State& tail_state,
    std::size_t end) {
    std::vector<Link> path;
    const State* state = &tail_state;
    while (state != nullptr && state->backtrace_state != nullptr) {
        const State* prev = state->backtrace_state;
        path.push_back({prev->now, state->now,
                        state->backtrace_token,
                        state->backtrace_pieces, 0, false,
                        state->backtrace_english});
        state = prev;
    }
    std::reverse(path.begin(), path.end());
    if (!path.empty() && path.back().end == end) {
        path.pop_back();
    }
    return path;
}

std::u32string Sime::ToText(const Link& n) const {
    if (n.id == NotToken) {
        return {};
    }
    std::u32string buffer;
    const char32_t* chars = dict_.TokenAt(n.id);
    if (chars) {
        for (std::size_t i = 0; chars[i] != 0 && i < 64; ++i) {
            buffer.push_back(chars[i]);
        }
    }
    return buffer;
}

std::vector<DecodeResult> Sime::DecodeSentence(
    std::string_view input,
    std::size_t extra) const {
    return DecodeSentence(input, {}, extra);
}

std::vector<DecodeResult> Sime::DecodeSentence(
    std::string_view input,
    const std::vector<TokenID>& context,
    std::size_t extra) const {
    std::lock_guard<std::mutex> lock(decode_mutex_);
    std::vector<DecodeResult> results;
    if (!ready_ || input.empty()) return results;
    MaybeTrimCaches();

    std::string lower = NormalizeInput(input);
    if (lower.empty()) return results;

    const std::size_t total = lower.size();

    std::vector<Node> net;
    InitNet(lower, net, /*expansion=*/true);
    ComputeEdgePenalties(net, lower);
    CacheManualEdges(lower, net);
    for (auto& col : net) PruneNode(col.es);

    for (auto& col : net) col.states.SetMaxTop(BeamSize);
    State init = InitialState(context);
    net[0].states.Insert(init);
    Process(net);

    // `dedup` tracks texts already emitted in `results`; Layer 2 checks
    // against it to avoid duplicating a candidate that made it into Layer 1.
    // Layer 1 uses its own local dedup during beam scan so that beam members
    // that don't make the final 1+extra cut remain eligible for Layer 2.
    std::unordered_set<std::string> dedup;
    const float_t penalty_per_unit =
        std::abs(scorer_.UnknownPenalty()) / DistancePenalty;

    // === Layer 1: Full sentence N-best ===
    // Scan the whole beam, sort by score, take top (1 + extra).
    // (penalties are already in beam scores via edge.penalty)
    {
        const auto tail = net.back().states.GetStates();
        const std::size_t scan =
            std::min<std::size_t>(BeamSize, tail.size());
        std::vector<DecodeResult> l1;
        l1.reserve(scan);
        std::unordered_set<std::string> l1_seen;
        for (std::size_t rank = 0; rank < scan; ++rank) {
            auto path = Backtrace(tail[rank], net.size() - 1);
            if (path.empty()) continue;
            std::string text = ExtractText(path);
            if (text.empty() || blocked_texts_.contains(text)
                || !l1_seen.insert(text).second) continue;
            std::string py = ExtractUnits(path, lower);

            l1.push_back({std::move(text), std::move(py),
                          ExtractTokens(path),
                          -tail[rank].score,
                          input.size(),
                          std::any_of(path.begin(), path.end(),
                              [](const Link& link) { return link.english; })});
        }
        std::sort(l1.begin(), l1.end(),
                  [](const DecodeResult& a, const DecodeResult& b) {
                      return a.score > b.score;
                  });
        RerankWithGru(l1, gru_.get(), false);
        ApplyWordPhraseWeights(l1, user_sentence_, word_phrase_weight_model_,
                               user_sentence_enabled_);
        const std::size_t full_limit = 1 + extra;
        for (std::size_t i = 0; i < l1.size() && results.size() < full_limit;
             ++i) {
            dedup.insert(l1[i].text);
            results.push_back(std::move(l1[i]));
        }
    }

    // === Layer 2: word/char alternatives at position 0 ===
    // All entries (exact + expansion) compete on score; penalty is
    // already in the score so no separate exact/abbrev tiering.
    const std::size_t l2_start = results.size();
    std::vector<DecodeResult> best_l2;
    std::unordered_map<std::string, std::size_t> l2_index_by_text;

    // Skip leading apostrophe-only columns (see DecodeNumSentence).
    std::size_t l2_col = 0;
    while (l2_col < total && net[l2_col].es.size() == 1 &&
           net[l2_col].es[0].id == NotToken) {
        ++l2_col;
    }
    for (const auto& edge : net[l2_col].es) {
        if (edge.id == NotToken) continue;

        std::u32string text_u32 = ToText(edge);
        if (text_u32.empty()) continue;
        std::string text_utf8 = TextFromU32(text_u32);
        if (blocked_texts_.contains(text_utf8) || dedup.contains(text_utf8)) continue;

        std::size_t distance = (total > edge.end) ? (total - edge.end) : 0;
        float_t dist_penalty =
            static_cast<float_t>(distance) * penalty_per_unit;

        auto slice = std::string_view(lower).substr(
            edge.start, edge.end - edge.start);

        // Use edge.penalty (English + expansion) so L2 score is on the
        // same coordinate system as L1: -(LM unigram + edge.penalty)
        // - dist_penalty.
        Scorer::Pos epos{};
        Scorer::Pos enext{};
        float_t score = -scorer_.ScoreMove(epos, edge.id, enext)
                        - dist_penalty
                        - edge.penalty;

        std::string edge_py = edge.pieces
            ? AbbreviatePieces(edge.pieces, slice)
            : "";
        PushBestLayer2Entry(
            best_l2,
            l2_index_by_text,
            {std::move(text_utf8), std::move(edge_py),
             ExtractTokens({edge}), score, edge.end});
    }

    for (auto& entry : best_l2) {
        results.push_back(std::move(entry));
    }
    auto by_score = [](const DecodeResult& a, const DecodeResult& b) {
        return a.score > b.score;
    };
    std::sort(results.begin() + l2_start, results.end(), by_score);

    return results;
}

std::vector<DecodeResult> Sime::GetTokens(
    std::string_view prefix,
    std::size_t num,
    bool en) const {
    std::lock_guard<std::mutex> lock(decode_mutex_);
    std::vector<DecodeResult> results;
    if (!ready_ || num == 0 || prefix.empty()) return results;
    MaybeTrimCaches();

    struct Candidate {
        std::string text;
        TokenID id;
        float_t score;
    };
    std::vector<Candidate> candidates;

    auto collect = [&](Dict::DatType type,
                       const std::vector<trie::SearchResult>& matches) {
        for (const auto& r : matches) {
            auto entry = dict_.GetEntry(type, r.value);
            for (uint32_t i = 0; i < entry.count; ++i) {
                TokenID tid = entry.items[i].id;
                const char32_t* chars = dict_.TokenAt(tid);
                if (!chars || chars[0] == 0) continue;

                std::u32string u32;
                for (std::size_t j = 0; chars[j] != 0; ++j)
                    u32.push_back(chars[j]);
                std::string text = TextFromU32(u32);
                if (blocked_texts_.contains(text)) continue;

                Scorer::Pos pos{};
                Scorer::Pos next{};
                float_t cost = scorer_.ScoreMove(pos, tid, next);

                candidates.push_back({std::move(text), tid, cost});
            }
        }
    };

    // Chinese mode (en=false) searches only pinyin. English is available
    // only when the caller explicitly requests English mode.
    if (en) {
        collect(Dict::LetterEn,
                dict_.Dat(Dict::LetterEn).FindWordsWithPrefix(prefix, num * 4));
    } else {
        collect(Dict::LetterPinyin,
                dict_.Dat(Dict::LetterPinyin)
                    .FindWordsWithPrefix(prefix, num * 4));
    }

    std::sort(candidates.begin(), candidates.end(),
              [](const auto& a, const auto& b) { return a.score < b.score; });

    std::unordered_set<std::string> seen;
    for (auto& c : candidates) {
        if (results.size() >= num) break;
        if (!seen.insert(c.text).second) continue;
        results.push_back({std::move(c.text), {}, {c.id}, -c.score,
                           prefix.size()});
    }

    return results;
}

} // namespace sime