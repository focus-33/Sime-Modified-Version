#include "gru_reranker.h"

#ifdef SIME_ENABLE_NCNN
#if defined(__GNUC__)
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wconversion"
#endif
#include <mat.h>
#include <net.h>
#if defined(__GNUC__)
#pragma GCC diagnostic pop
#endif
#endif

#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <fstream>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

namespace sime {

namespace {

#ifdef SIME_ENABLE_NCNN
constexpr std::uint32_t kEmbeddingVersion = 1;
constexpr std::uint32_t kEmbeddingDimension = 32;

#endif

} // namespace

class GruReranker::Impl {
public:
#ifdef SIME_ENABLE_NCNN
    // Clear the raw embedding mmap and NCNN nets when the engine is destroyed.
    ~Impl() { Clear(); }

    bool Load(const std::filesystem::path& directory) {
        Clear();
        // [MEM] The int8 embedding table (~9 MB) used to be read into heap
        // vectors, i.e. 9 MB of private dirty memory for the whole process
        // lifetime. It is read-only and only a few rows are touched per
        // decode, so map it instead: pages are file-backed and loaded on demand.
        const auto path = (directory / "gru.embedding.i8").string();
        int fd = ::open(path.c_str(), O_RDONLY);
        if (fd < 0) return false;
        struct stat st;
        if (::fstat(fd, &st) != 0 || st.st_size < 16) {
            ::close(fd);
            return false;
        }
        const auto file_size = static_cast<std::size_t>(st.st_size);
        void* addr = ::mmap(nullptr, file_size, PROT_READ, MAP_PRIVATE, fd, 0);
        ::close(fd);
        if (addr == MAP_FAILED) return false;
        map_addr_ = addr;
        map_len_ = file_size;
        ::madvise(map_addr_, map_len_, MADV_RANDOM);

        const auto* bytes = static_cast<const std::uint8_t*>(map_addr_);
        auto u32 = [&](std::size_t off) {
            return static_cast<std::uint32_t>(bytes[off])
                | (static_cast<std::uint32_t>(bytes[off + 1]) << 8)
                | (static_cast<std::uint32_t>(bytes[off + 2]) << 16)
                | (static_cast<std::uint32_t>(bytes[off + 3]) << 24);
        };
        const std::uint32_t version = u32(4);
        rows_ = u32(8);
        dimension_ = u32(12);
        if (std::memcmp(bytes, "STI8", 4) != 0
            || version != kEmbeddingVersion || rows_ < 2
            || dimension_ != kEmbeddingDimension) {
            Clear();
            return false;
        }
        const std::size_t scales_bytes =
            static_cast<std::size_t>(rows_) * sizeof(std::uint16_t);
        const std::size_t values_bytes =
            static_cast<std::size_t>(rows_) * dimension_;
        if (file_size < 16 + scales_bytes + values_bytes) {
            Clear();
            return false;
        }
        // Offset 16 is 2-byte aligned (file mapping is page aligned).
        scales_ = reinterpret_cast<const std::uint16_t*>(bytes + 16);
        values_ = reinterpret_cast<const std::int8_t*>(bytes + 16 + scales_bytes);

        pinyin_.opt.num_threads = 1;
        t9_.opt.num_threads = 1;
        if (pinyin_.load_param((directory / "gru.pinyin.ncnn.param").c_str()) != 0
            || pinyin_.load_model((directory / "gru.pinyin.ncnn.bin").c_str()) != 0
            || t9_.load_param((directory / "gru.t9.ncnn.param").c_str()) != 0
            || t9_.load_model((directory / "gru.t9.ncnn.bin").c_str()) != 0) {
            Clear();
            return false;
        }
        ready_ = true;
        return true;
    }

    float_t Score(const std::vector<TokenID>& tokens, bool t9,
                  bool* inference_failed) const {
        if (inference_failed) *inference_failed = false;
        if (!ready_ || tokens.empty()) return 0.0;

        ncnn::Mat embedded(static_cast<int>(dimension_),
                           static_cast<int>(tokens.size()));
        for (std::size_t row = 0; row < tokens.size(); ++row) {
            const auto index = 1U + static_cast<std::uint32_t>(tokens[row])
                % (rows_ - 1U);
            const auto scale = ncnn::float16_to_float32(scales_[index]);
            const auto* source = values_
                + static_cast<std::size_t>(index) * dimension_;
            auto* destination = embedded.row(static_cast<int>(row));
            for (std::uint32_t column = 0; column < dimension_; ++column) {
                destination[column] = static_cast<float>(source[column]) * scale;
            }
        }

        // NCNN's default local pool allocators belong to the Net and can
        // retain inference buffers for the lifetime of the loaded model.
        // Give each inference its own pools so their cached blocks are freed
        // when this Score() call returns. The Net weights remain loaded.
        ncnn::PoolAllocator blob_allocator;
        ncnn::PoolAllocator workspace_allocator;
        auto extractor = (t9 ? t9_ : pinyin_).create_extractor();
        extractor.set_blob_allocator(&blob_allocator);
        extractor.set_workspace_allocator(&workspace_allocator);
        if (extractor.input("in0", embedded) != 0) {
            if (inference_failed) *inference_failed = true;
            return 0.0;
        }
        ncnn::Mat output;
        if (extractor.extract("out0", output) != 0 || output.empty()) {
            if (inference_failed) *inference_failed = true;
            return 0.0;
        }
        const float_t score = output[0];

        return score;
    }

    // Drop resident embedding pages (re-faulted from the page cache on use).
    void ReleasePages() const {
        if (map_addr_) ::madvise(map_addr_, map_len_, MADV_DONTNEED);
    }

    void Clear() {
        ready_ = false;
        rows_ = 0;
        dimension_ = 0;
        scales_ = nullptr;
        values_ = nullptr;
        if (map_addr_) {
            ::munmap(map_addr_, map_len_);
            map_addr_ = nullptr;
            map_len_ = 0;
        }
        pinyin_.clear();
        t9_.clear();
    }


    ncnn::Net pinyin_;
    ncnn::Net t9_;
    const std::uint16_t* scales_ = nullptr;
    const std::int8_t* values_ = nullptr;
    void* map_addr_ = nullptr;
    std::size_t map_len_ = 0;
    std::uint32_t rows_ = 0;
    std::uint32_t dimension_ = 0;
    bool ready_ = false;
#else
    bool Load(const std::filesystem::path&) { return false; }
    float_t Score(const std::vector<TokenID>&, bool, bool* inference_failed) const {
        if (inference_failed) *inference_failed = false;
        return 0.0;
    }
#endif


};

GruReranker::GruReranker() : impl_(std::make_unique<Impl>()) {}
GruReranker::~GruReranker() = default;

bool GruReranker::Load(const std::filesystem::path& directory) {
    return impl_->Load(directory);
}

bool GruReranker::Ready() const {
#ifdef SIME_ENABLE_NCNN
    return impl_->ready_;
#else
    return false;
#endif
}


void GruReranker::ReleasePages() const {
#ifdef SIME_ENABLE_NCNN
    impl_->ReleasePages();
#endif
}

float_t GruReranker::Score(const std::vector<TokenID>& tokens, bool t9) const {
    return ScoreWithStatus(tokens, t9, nullptr, nullptr);
}

float_t GruReranker::ScoreWithStatus(
    const std::vector<TokenID>& tokens, bool t9,
    bool* inference_ok, float_t* raw_score) const {
    if (inference_ok) *inference_ok = false;
    if (raw_score) *raw_score = 0.0;
    if (!Ready() || tokens.empty()) return 0.0;
    bool failed = false;
    const float_t score = impl_->Score(tokens, t9, &failed);
    if (inference_ok) *inference_ok = !failed;
    if (raw_score) *raw_score = score;
    return score;
}


} // namespace sime
