#pragma once

#include "common.h"
#include "score.h"
#include "state.h"
#include "dict.h"
#include "user.h"
#include "word_phrase_weight.h"
#include <cstdint>
#include <deque>
#include <filesystem>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace sime {

class GruReranker;

struct DecodeResult {
    std::string text;        // UTF-8 display text (▁ prefix stripped)
    std::string units;       // segmented pinyin (e.g. "ni'hao")
    std::vector<TokenID> tokens;  // token IDs for LM context
    float_t score = 0.0;    // larger is better (negative log probability negated)
    std::size_t cnt = 0;     // bytes of input consumed
    bool english = false;    // true if any path edge came from the English DAT
};

class Sime {
public:
    Sime() = default;
    Sime(const std::filesystem::path& dict_path,
         const std::filesystem::path& model_path);
    ~Sime();

    bool Ready() const { return ready_; }
    bool GruReady() const;
    int ContextSize() const { return scorer_.Num() - 1; }

    // Reset the trie separator caches. Decode entry points also perform
    // periodic soft trimming to keep long-running service memory bounded.
    void ResetCaches() const;
    // Idle-time trim: drop the separator cache and give the mmap'd dictionary,
    // language-model and GRU pages back to the kernel. Rebuilt lazily on use.
    void ReleaseMemory() const;

    // Number of characters (code points, word-start marker excluded) of a
    // dictionary token; 0 for an unknown id. Used by the app to find the
    // word boundaries of a decoded sentence from its token ids.
    std::size_t TokenCharCount(TokenID id) const;

    void SetUserSentenceEnabled(bool enabled);
    bool UserSentenceEnabled() const { return user_sentence_enabled_; }
    UserSentence& MutableUserSentence() { return user_sentence_; }
    const UserSentence& GetUserSentence() const { return user_sentence_; }
    // Loads from disk. Returns false on missing/corrupt/vocab-mismatch
    // files; the in-memory state is left empty in those cases. The
    // caller may delete the stale file when this returns false.
    bool LoadUserSentence(const std::filesystem::path& path);
    bool SaveUserSentence(const std::filesystem::path& path) const;
    // Opaque tag identifying the LM vocabulary the engine is currently
    // bound to. Stored alongside user sentences so they get dropped
    // when the LM is regenerated and TokenIDs no longer mean the same
    // thing. Empty until/unless an LM was successfully loaded.
    const std::string& VocabSignature() const { return vocab_sig_; }
    void SetBlockedTexts(const std::vector<std::string>& texts);
    void SetFuzzyPinyinEnabled(bool enabled);
    void SetFuzzyPinyinCategoryMask(uint32_t mask);

    void LearnUserSentence(const std::vector<TokenID>& context,
                           const std::vector<TokenID>& sentence);
    // UTF-8 text for a single token id, sourced from the dict's
    // mmap'd token table. Empty for NotToken or out-of-range ids.
    std::string TokenText(TokenID id) const;
    // Resolve plain display characters to their best sentence-initial token IDs.
    std::vector<TokenID> TokenIdsForTexts(const std::vector<std::string>& texts) const;
    // Score preselected stroke-mode tokens against the confirmed LM context.
    // This bypasses pinyin/T9 lookup and leaves their decode paths unchanged.
    std::vector<DecodeResult> ScoreStrokeCandidates(
        const std::vector<TokenID>& candidates,
        const std::vector<TokenID>& context = {}) const;
    // Context-conditioned next-token predictions for the IME association strip.
    std::vector<DecodeResult> NextTokens(
        const std::vector<TokenID>& context,
        std::size_t num = 10,
        bool en = false) const;

    // Decode
    std::vector<DecodeResult> DecodeStr(std::string_view input,
                                        std::size_t num = 5) const;
    std::vector<DecodeResult> DecodeSentence(std::string_view input,
                                             std::size_t extra = 0) const;
    std::vector<DecodeResult> DecodeSentence(
        std::string_view input,
        const std::vector<TokenID>& context,
        std::size_t extra = 0) const;
    // Prefix completion: return tokens starting with `prefix`, sorted by
    // unigram score. Chinese mode (`en == false`) searches only the pinyin
    // DAT; English mode (`en == true`) searches only the English DAT.
    std::vector<DecodeResult> GetTokens(
        std::string_view prefix,
        std::size_t num = 10,
        bool en = false) const;

    // Num-key decode (T9/nine-key).
    // `start` is the confirmed prefix (letters, possibly with `'`
    // separators). Supports both pinyin and English prefixes.
    std::vector<DecodeResult> DecodeNumStr(
        std::string_view nums,
        std::string_view start = {},
        std::size_t num = 18) const;
    // Layer 1: full sentence N-best covering start + nums. Returns
    // 1 + `extra` sentences (top sentence is always included; `extra`
    // additional alternatives are appended).
    // Layer 2: word/char alternatives anchored at the first digit
    // column. Both layers are scored against the
    // LM context produced by the prefix `start`.
    std::vector<DecodeResult> DecodeNumSentence(
        std::string_view nums,
        std::string_view start = {},
        std::size_t extra = 0) const;
    std::vector<DecodeResult> DecodeNumSentence(
        std::string_view nums,
        std::string_view start,
        const std::vector<TokenID>& context,
        std::size_t extra = 0) const;
    bool DecodeManualRunFromCache(
        std::string_view joined,
        std::vector<DecodeResult>& results) const;
private:
    // Lattice types
    struct Link {
        std::size_t start = 0;
        std::size_t end = 0;
        TokenID id = 0;
        const char* pieces = nullptr;  // piece path, e.g. "ni'hao"
        float_t penalty = 0;           // syllable mismatch penalty
        bool expansion = false;        // tail-expansion edge (lower priority in PruneNode)
        bool english = false;          // edge from English DAT (lower priority than full pinyin)
        bool fuzzy = false;            // Category-controlled fuzzy-pinyin edge
    };

    struct Node {
        std::vector<Link> es;
        NetStates states;
    };

    struct CachedManualEdge {
        // End offset relative to the column where this edge starts.
        std::size_t end = 0;
        TokenID id = 0;
        std::string pieces;
        bool expansion = false;
        bool english = false;
        bool fuzzy = false;
    };

    struct CachedManualLattice {
        // One edge list for every input position, including the terminal column.
        std::vector<std::vector<CachedManualEdge>> columns;
        // Only complete-syllable boundaries may be used as a new decode origin.
        std::vector<std::size_t> syllable_boundaries;
    };

    // Search parameters
    static constexpr std::size_t NodeSize = 60;
    static constexpr std::size_t BeamSize = 20;
    // T9 has substantially more pronunciation paths than direct pinyin.
    // Keep a slightly wider per-LM-state beam to reduce early loss of valid
    // long-word paths without increasing the global NetStates cap.
    static constexpr std::size_t T9BeamSize = 24;
    static constexpr float_t DistancePenalty = 1.8;
    // Flat per-edge penalty for expansion edges (abbreviations / tail
    // completions). A single value — not multiplied by syllable mismatch
    // count — so longer abbreviations aren't punished more than shorter
    // ones (mirrors English exact). Short input (≤4) gets a smaller
    // penalty so n-initial abbreviations like 87 → 他说 can beat short
    // English exact (e.g. up); long input gets a larger penalty so
    // abbreviation expansions don't crowd out the natural full-pinyin
    // path in long sentences.
    static constexpr float_t ExpansionPenalty = 5.5;
    static constexpr float_t ExpansionPenaltyShort = 4.0;
    // Flat penalty for English edges so Chinese full-pinyin matches rank
    // higher in beam search and Layer 2, while common English words
    // (iphone, hello) still surface when there's no strong Chinese rival.
    static constexpr float_t EnglishPenalty = 2.5;
    // Short-input English penalty: short inputs (≤4 letters/digits) where
    // an English exact word coincidentally spell-matches the input
    // (e.g. "nm" / "us" / "be") need a stronger nudge so CN 简拼
    // candidates can win — the LM's <eos>|english=0 transition gives
    // English an unfair tail-cost edge in beam scoring otherwise.
    static constexpr float_t EnglishPenaltyShort = 8.0;

    // Lattice building
    void InitNet(std::string_view input,
                    std::vector<Node>& net,
                    bool expansion = true) const;
    static void ComputeEdgePenalties(std::vector<Node>& net,
                                     std::string_view input);
    void PruneNode(std::vector<Link>& edges,
                   std::unordered_map<TokenID, float_t>* score_cache = nullptr,
                   bool defer_contextual_pruning = false) const;

    // Beam search
    State InitialState(const std::vector<TokenID>& context = {}) const;
    void Process(std::vector<Node>& net,
                 bool contextual_t9_pruning = false) const;
    static std::vector<Link> Backtrace(const State& tail_state,
                                       std::size_t end);

    std::u32string ToText(const Link& n) const;
    std::string ExtractText(const std::vector<Link>& path) const;
    static std::string ExtractUnits(const std::vector<Link>& path,
                                    std::string_view input);
    static std::string AbbreviatePieces(const char* full_pieces,
                                        std::string_view input);
    std::vector<TokenID> ExtractTokens(const std::vector<Link>& path) const;
    static std::string TextFromU32(std::u32string& u32);

    // Num-key lattice
    void InitNumNet(std::string_view start,
                     std::string_view nums,
                     std::vector<Node>& net,
                     bool expansion = true,
                     std::deque<std::string>* fuzzy_store = nullptr) const;
    void CacheManualEdges(std::string_view input,
                          const std::vector<Node>& net) const;
    bool RestoreManualEdges(std::string_view input,
                            std::vector<Node>& net,
                            std::deque<std::string>* pieces_store) const;

    // Periodic soft trim of trie sep_cache, called from decode entries.
    // Drops cached sep lists every kSepCacheTrimInterval decodes so the
    // daemon's memory footprint stays bounded. Soft (no allocator
    // churn): ~free in latency.
    void MaybeTrimCaches() const;
    static constexpr std::size_t kSepCacheTrimInterval = 5000;
    mutable std::size_t decode_count_ = 0;
    // Dict::scratch_ and the trie separator caches are intentionally reused
    // between calls. Serialize public decode/cache entry points so const
    // callers may safely share one Sime instance across threads.
    mutable std::mutex decode_mutex_;
    // Full pre-pruning lattices keyed by the original input. Each entry
    // retains edges from every input position so a selected prefix can reuse
    // the exact suffix lattice without another trie search.
    mutable std::unordered_map<std::string, CachedManualLattice>
        manual_edge_cache_;

    std::unordered_set<std::string> blocked_texts_;

    // Resources
    Dict dict_;
    Scorer scorer_;
    UserSentence user_sentence_;
    std::string vocab_sig_;
    bool user_sentence_enabled_ = false;
    bool fuzzy_pinyin_enabled_ = true;
    uint32_t fuzzy_pinyin_category_mask_ = 0x0f;
    bool ready_ = false;
    std::unique_ptr<GruReranker> gru_;
    WordPhraseWeightModel word_phrase_weight_model_;
};

} // namespace sime
