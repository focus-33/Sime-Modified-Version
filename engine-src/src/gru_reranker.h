#pragma once

#include "common.h"

#include <cstddef>
#include <cstdint>
#include <filesystem>
#include <memory>
#include <vector>

namespace sime {

class GruReranker {
public:
    GruReranker();
    ~GruReranker();

    GruReranker(const GruReranker&) = delete;
    GruReranker& operator=(const GruReranker&) = delete;

    bool Load(const std::filesystem::path& directory);
    bool Ready() const;
    // Drop resident pages of the mmap'd embedding table (memory trim).
    void ReleasePages() const;

    float_t Score(const std::vector<TokenID>& tokens, bool t9) const;
    // Diagnostic variant: reports raw model output and NCNN inference status.
    float_t ScoreWithStatus(const std::vector<TokenID>& tokens, bool t9,
                            bool* inference_ok, float_t* raw_score) const;

private:
    class Impl;
    std::unique_ptr<Impl> impl_;
};

} // namespace sime
