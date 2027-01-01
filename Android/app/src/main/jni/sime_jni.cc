// JNI bridge for SIME input method engine
//
// Decode methods store results in g_results; Java reads them back
// through typed accessors (nativeResultText, nativeResultConsumed,
// nativeResultTokenIds) instead of marshalling a String[] quad with
// CSV-encoded token IDs.

#include "sime.h"
#include "dict.h"
#include "ustr.h"

#include <jni.h>
#include <string.h>
#include <string>
#include <android/log.h>
#include <dlfcn.h>
#include <malloc.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/system_properties.h>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

namespace {

std::unique_ptr<sime::Sime> g_sime;
std::vector<sime::DecodeResult> g_results;

std::string jstringToString(JNIEnv* env, jstring js) {
    if (!js) return {};
    const char* chars = env->GetStringUTFChars(js, nullptr);
    std::string result(chars);
    env->ReleaseStringUTFChars(js, chars);
    return result;
}

} // namespace

extern "C" {

// ===== Lifecycle =====

// ---------------------------------------------------------------------------
// Allocator trim (memory)
//
// Android 8/9 (jemalloc 4.x) only understands mallopt(M_DECAY_TIME, 0|1); M_PURGE does
// not exist there (it returns 0). Changing a jemalloc 4.x arena's decay time restarts
// its decay backlog and, with a value of 0, immediately purges every dirty page of the
// arena (arena_decay_time_set -> arena_maybe_purge -> arena_purge_to_limit(0)). So
// "decay 0, then back to 1" is a synchronous purge of all arenas on Android 9.
// Android 10+ provides M_PURGE. mallopt() itself exists from API 26, hence dlsym.
// ---------------------------------------------------------------------------
namespace {

bool PurgeAllocator() {
    using MalloptFn = int (*)(int, int);
    static const MalloptFn mallopt_fn =
        reinterpret_cast<MalloptFn>(dlsym(RTLD_DEFAULT, "mallopt"));
    if (!mallopt_fn) return false;
    constexpr int kMDecayTime = -100;  // M_DECAY_TIME
    constexpr int kMPurge = -101;      // M_PURGE
    if (mallopt_fn(kMPurge, 0) != 0) return true;
    if (mallopt_fn(kMDecayTime, 0) != 0) {
        mallopt_fn(kMDecayTime, 1);    // back to the system default of one second
        return true;
    }
    return false;
}

bool PerfLoggingEnabled() {
    char value[PROP_VALUE_MAX] = {0};
    return __system_property_get("debug.sime.perf", value) > 0 && value[0] == '1';
}

bool MemoryLoggingEnabled() {
    char value[PROP_VALUE_MAX] = {0};
    return __system_property_get("debug.sime.meminfo", value) > 0 && value[0] == '1';
}

void LogLines(const char* tag, const char* text) {
    // logcat truncates long messages; send line by line.
    const char* line = text;
    while (*line) {
        const char* end = line;
        while (*end && *end != '\n') ++end;
        std::string chunk(line, end);
        if (!chunk.empty()) __android_log_write(ANDROID_LOG_INFO, "SimeMem", (std::string(tag) + " " + chunk).c_str());
        line = *end ? end + 1 : end;
    }
}

// Diagnostics, enabled with: adb shell setprop debug.sime.meminfo 1
void LogMemoryStats(const char* tag) {
    if (!MemoryLoggingEnabled()) return;
    // Kernel view of this process.
    if (FILE* f = fopen("/proc/self/status", "r")) {
        char line[256];
        while (fgets(line, sizeof(line), f)) {
            if (!strncmp(line, "VmRSS", 5) || !strncmp(line, "RssAnon", 7) ||
                !strncmp(line, "RssFile", 7) || !strncmp(line, "Threads", 7)) {
                size_t n = strlen(line);
                if (n && line[n - 1] == '\n') line[n - 1] = 0;
                std::string text = std::string(tag) + " " + line;
                __android_log_write(ANDROID_LOG_INFO, "SimeMem", text.c_str());
            }
        }
        fclose(f);
    }
    // Allocator view: per-arena allocated bytes (bins / large / huge).
    char* buffer = nullptr;
    size_t size = 0;
    if (FILE* mem = open_memstream(&buffer, &size)) {
        malloc_info(0, mem);
        fclose(mem);
        if (buffer) LogLines(tag, buffer);
        free(buffer);
    }
}

}  // namespace


JNIEXPORT jboolean JNICALL
Java_com_shiyu_sime_SimeEngine_nativeLoadResources(
    JNIEnv* env, jclass /*clazz*/,
    jstring triePath, jstring modelPath) {

    auto trie = jstringToString(env, triePath);
    auto model = jstringToString(env, modelPath);

    g_sime = std::make_unique<sime::Sime>(trie, model);
    if (!g_sime->Ready()) {
        g_sime.reset();
        return JNI_FALSE;
    }

    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_shiyu_sime_SimeEngine_nativeIsReady(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    return (g_sime && g_sime->Ready()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_shiyu_sime_SimeEngine_nativeContextSize(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    return (g_sime && g_sime->Ready()) ? g_sime->ContextSize() : 2;
}

// Character count of each token id (0 for an unknown id), used to find the word
// boundaries of a decoded sentence from its token ids.
JNIEXPORT jintArray JNICALL
Java_com_shiyu_sime_SimeEngine_nativeTokenCharCounts(
    JNIEnv* env, jclass /*clazz*/, jintArray ids) {
    if (!ids) return nullptr;
    const jsize n = env->GetArrayLength(ids);
    jintArray out = env->NewIntArray(n);
    if (!out || n == 0 || !g_sime || !g_sime->Ready()) return out;
    std::vector<jint> in(static_cast<std::size_t>(n));
    env->GetIntArrayRegion(ids, 0, n, in.data());
    std::vector<jint> counts(static_cast<std::size_t>(n), 0);
    for (jsize i = 0; i < n; ++i) {
        const jint id = in[static_cast<std::size_t>(i)];
        if (id >= 0) {
            counts[static_cast<std::size_t>(i)] = static_cast<jint>(
                g_sime->TokenCharCount(static_cast<sime::TokenID>(id)));
        }
    }
    env->SetIntArrayRegion(out, 0, n, counts.data());
    return out;
}

// UTF-8 dictionary text for each token id; unknown IDs map to an empty string.
JNIEXPORT jobjectArray JNICALL
Java_com_shiyu_sime_SimeEngine_nativeTokenTexts(
    JNIEnv* env, jclass /*clazz*/, jintArray ids) {
    if (!ids) return nullptr;
    const jsize n = env->GetArrayLength(ids);
    jclass string_class = env->FindClass("java/lang/String");
    if (!string_class) return nullptr;
    jstring empty = env->NewStringUTF("");
    if (!empty) {
        env->DeleteLocalRef(string_class);
        return nullptr;
    }
    jobjectArray out = env->NewObjectArray(n, string_class, empty);
    env->DeleteLocalRef(empty);
    env->DeleteLocalRef(string_class);
    if (!out || n == 0 || !g_sime || !g_sime->Ready()) return out;

    std::vector<jint> in(static_cast<std::size_t>(n));
    env->GetIntArrayRegion(ids, 0, n, in.data());
    for (jsize i = 0; i < n; ++i) {
        const jint id = in[static_cast<std::size_t>(i)];
        if (id < 0) continue;
        const std::string text = g_sime->TokenText(static_cast<sime::TokenID>(id));
        jstring value = env->NewStringUTF(text.c_str());
        if (!value) return out;
        env->SetObjectArrayElement(out, i, value);
        env->DeleteLocalRef(value);
    }
    return out;
}

JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativeReleaseMemory(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    LogMemoryStats("release:before");
    std::vector<sime::DecodeResult>().swap(g_results);
    if (g_sime && g_sime->Ready()) g_sime->ReleaseMemory();
    PurgeAllocator();
    LogMemoryStats("release:after");
}

// Allocator purge only (no page release): used once after engine initialization to
// return the temporary allocations of the load phase.
JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativePurgeAllocator(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    LogMemoryStats("purge:before");
    PurgeAllocator();
    LogMemoryStats("purge:after");
}

JNIEXPORT jboolean JNICALL
Java_com_shiyu_sime_SimeEngine_nativeIsPerfLogging(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    return PerfLoggingEnabled() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativeLogMemory(
    JNIEnv* env, jclass /*clazz*/, jstring tag) {
    if (!MemoryLoggingEnabled()) return;
    const char* chars = tag ? env->GetStringUTFChars(tag, nullptr) : nullptr;
    LogMemoryStats(chars ? chars : "mark");
    if (chars) env->ReleaseStringUTFChars(tag, chars);
}

JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativeResetCaches(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    if (g_sime && g_sime->Ready()) g_sime->ResetCaches();
}

JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativeClearResults(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    std::vector<sime::DecodeResult>().swap(g_results);
}

// ===== Decode (store results, return count) =====

JNIEXPORT jint JNICALL
Java_com_shiyu_sime_SimeEngine_nativeDecodeSentence(
    JNIEnv* env, jclass /*clazz*/,
    jstring input, jint extra) {

    if (!g_sime || !g_sime->Ready()) { g_results.clear(); return 0; }
    auto input_str = jstringToString(env, input);
    std::size_t e = extra > 0 ? static_cast<std::size_t>(extra) : 0;
    g_results = g_sime->DecodeSentence(input_str, e);
    return static_cast<jint>(g_results.size());
}

JNIEXPORT jint JNICALL
Java_com_shiyu_sime_SimeEngine_nativeDecodeNumSentence(
    JNIEnv* env, jclass /*clazz*/,
    jstring prefixLetters, jstring digits, jint extra) {

    if (!g_sime || !g_sime->Ready()) { g_results.clear(); return 0; }
    auto prefix = jstringToString(env, prefixLetters);
    auto d = jstringToString(env, digits);
    std::size_t e = extra > 0 ? static_cast<std::size_t>(extra) : 0;
    g_results = g_sime->DecodeNumSentence(d, prefix, e);
    return static_cast<jint>(g_results.size());
}

JNIEXPORT jint JNICALL
Java_com_shiyu_sime_SimeEngine_nativeDecodeManualRunFromCache(
    JNIEnv* env, jclass /*clazz*/, jstring joinedRun) {
    if (!g_sime || !g_sime->Ready()) { g_results.clear(); return -1; }
    auto joined = jstringToString(env, joinedRun);
    std::vector<sime::DecodeResult> cached;
    if (!g_sime->DecodeManualRunFromCache(joined, cached)) {
        g_results.clear();
        return -1;
    }
    g_results = std::move(cached);
    return static_cast<jint>(g_results.size());
}

JNIEXPORT jint JNICALL
Java_com_shiyu_sime_SimeEngine_nativeGetTokens(
    JNIEnv* env, jclass /*clazz*/,
    jstring prefix, jint limit, jboolean enOnly) {

    if (!g_sime || !g_sime->Ready()) { g_results.clear(); return 0; }
    auto prefix_str = jstringToString(env, prefix);
    g_results = g_sime->GetTokens(prefix_str,
        static_cast<std::size_t>(limit),
        static_cast<bool>(enOnly));
    return static_cast<jint>(g_results.size());
}

JNIEXPORT jint JNICALL
Java_com_shiyu_sime_SimeEngine_nativeNextTokens(
    JNIEnv* env, jclass /*clazz*/, jintArray contextIds, jint limit) {
    if (!g_sime || !g_sime->Ready() || !contextIds || limit <= 0) {
        g_results.clear();
        return 0;
    }
    const jsize contextCount = env->GetArrayLength(contextIds);
    std::vector<jint> contextValues(static_cast<std::size_t>(contextCount));
    if (contextCount > 0) {
        env->GetIntArrayRegion(contextIds, 0, contextCount, contextValues.data());
    }
    std::vector<sime::TokenID> context(contextValues.begin(), contextValues.end());
    g_results = g_sime->NextTokens(context, static_cast<std::size_t>(limit));
    return static_cast<jint>(g_results.size());
}

JNIEXPORT jobjectArray JNICALL
Java_com_shiyu_sime_SimeEngine_nativeT9PinyinSyllables(
    JNIEnv* env, jclass /*clazz*/,
    jstring digits, jint limit) {

    auto d = jstringToString(env, digits);
    std::size_t max = limit > 0 ? static_cast<std::size_t>(limit) : 0;
    auto alts = sime::Dict::T9PinyinSyllables(d, max);

    jclass string_class = env->FindClass("java/lang/String");
    jstring empty = env->NewStringUTF("");
    jobjectArray arr = env->NewObjectArray(
        static_cast<jsize>(alts.size()), string_class, empty);
    env->DeleteLocalRef(empty);
    for (std::size_t i = 0; i < alts.size(); ++i) {
        jstring s = env->NewStringUTF(alts[i].c_str());
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

// ===== Batched result transfer =====

JNIEXPORT jobjectArray JNICALL
Java_com_shiyu_sime_SimeEngine_nativeReadResults(
    JNIEnv* env, jclass /*clazz*/) {
    jclass result_class = env->FindClass("com/shiyu/sime/ime/engine/DecodeResult");
    if (!result_class) return nullptr;
    jmethodID ctor = env->GetMethodID(
        result_class, "<init>",
        "(Ljava/lang/String;Ljava/lang/String;I[IFIF)V");
    if (!ctor) {
        env->DeleteLocalRef(result_class);
        return nullptr;
    }

    jobjectArray array = env->NewObjectArray(
        static_cast<jsize>(g_results.size()), result_class, nullptr);
    if (!array) {
        env->DeleteLocalRef(result_class);
        return nullptr;
    }

    for (std::size_t i = 0; i < g_results.size(); ++i) {
        const auto& item = g_results[i];
        jstring text = env->NewStringUTF(item.text.c_str());
        jstring units = env->NewStringUTF(item.units.c_str());
        jintArray token_ids = env->NewIntArray(static_cast<jsize>(item.tokens.size()));
        if (!item.tokens.empty() && token_ids) {
            env->SetIntArrayRegion(token_ids, 0,
                static_cast<jsize>(item.tokens.size()),
                reinterpret_cast<const jint*>(item.tokens.data()));
        }
        jobject result = env->NewObject(
            result_class, ctor, text, units, static_cast<jint>(item.cnt),
            token_ids, static_cast<jfloat>(item.score), 0, 0.0f);
        if (result) {
            env->SetObjectArrayElement(array, static_cast<jsize>(i), result);
            env->DeleteLocalRef(result);
        }
        if (text) env->DeleteLocalRef(text);
        if (units) env->DeleteLocalRef(units);
        if (token_ids) env->DeleteLocalRef(token_ids);
        if (env->ExceptionCheck()) break;
    }
    env->DeleteLocalRef(result_class);
    return array;
}

// ===== Result accessors =====

JNIEXPORT jstring JNICALL
Java_com_shiyu_sime_SimeEngine_nativeResultText(
    JNIEnv* env, jclass /*clazz*/, jint index) {
    auto i = static_cast<std::size_t>(index);
    if (i >= g_results.size()) return env->NewStringUTF("");
    return env->NewStringUTF(g_results[i].text.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_shiyu_sime_SimeEngine_nativeResultUnits(
    JNIEnv* env, jclass /*clazz*/, jint index) {
    auto i = static_cast<std::size_t>(index);
    if (i >= g_results.size()) return env->NewStringUTF("");
    return env->NewStringUTF(g_results[i].units.c_str());
}

JNIEXPORT jint JNICALL
Java_com_shiyu_sime_SimeEngine_nativeResultConsumed(
    JNIEnv* /*env*/, jclass /*clazz*/, jint index) {
    auto i = static_cast<std::size_t>(index);
    if (i >= g_results.size()) return 0;
    return static_cast<jint>(g_results[i].cnt);
}

JNIEXPORT jfloat JNICALL
Java_com_shiyu_sime_SimeEngine_nativeResultScore(
    JNIEnv* /*env*/, jclass /*clazz*/, jint index) {
    auto i = static_cast<std::size_t>(index);
    if (i >= g_results.size()) return -1000.0f;
    return static_cast<jfloat>(g_results[i].score);
}

JNIEXPORT jintArray JNICALL
Java_com_shiyu_sime_SimeEngine_nativeResultTokenIds(
    JNIEnv* env, jclass /*clazz*/, jint index) {
    auto i = static_cast<std::size_t>(index);
    if (i >= g_results.size()) return env->NewIntArray(0);
    const auto& tokens = g_results[i].tokens;
    jintArray arr = env->NewIntArray(static_cast<jsize>(tokens.size()));
    if (!tokens.empty()) {
        env->SetIntArrayRegion(arr, 0, static_cast<jsize>(tokens.size()),
            reinterpret_cast<const jint*>(tokens.data()));
    }
    return arr;
}

// ===== User-history LM (sentences.txt) =====

JNIEXPORT jboolean JNICALL
Java_com_shiyu_sime_SimeEngine_nativeLoadUserSentence(
    JNIEnv* env, jclass /*clazz*/, jstring path) {
    if (!g_sime || !g_sime->Ready()) return JNI_FALSE;
    auto p = jstringToString(env, path);
    return g_sime->LoadUserSentence(p) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_shiyu_sime_SimeEngine_nativeSaveUserSentence(
    JNIEnv* env, jclass /*clazz*/, jstring path) {
    if (!g_sime || !g_sime->Ready()) return JNI_FALSE;
    auto p = jstringToString(env, path);
    return g_sime->SaveUserSentence(p) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativeSetFuzzyPinyinEnabled(
    JNIEnv* /*env*/, jclass /*clazz*/, jboolean enabled) {
    if (g_sime && g_sime->Ready()) {
        g_sime->SetFuzzyPinyinEnabled(static_cast<bool>(enabled));
    }
}

JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativeSetFuzzyPinyinCategoryMask(
    JNIEnv* /*env*/, jclass /*clazz*/, jint mask) {
    if (g_sime && g_sime->Ready()) {
        g_sime->SetFuzzyPinyinCategoryMask(static_cast<uint32_t>(mask));
    }
}

JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativeSetUserSentenceEnabled(
    JNIEnv* /*env*/, jclass /*clazz*/, jboolean enabled) {
    if (!g_sime || !g_sime->Ready()) return;
    g_sime->SetUserSentenceEnabled(static_cast<bool>(enabled));
}

JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativeLearnUserSentence(
    JNIEnv* env, jclass /*clazz*/,
    jintArray contextIds, jintArray tokenIds) {
    if (!g_sime || !g_sime->Ready()) return;
    if (!tokenIds) return;

    jsize ctx_len = contextIds ? env->GetArrayLength(contextIds) : 0;
    std::vector<sime::TokenID> ctx(static_cast<std::size_t>(ctx_len));
    if (ctx_len > 0) {
        env->GetIntArrayRegion(contextIds, 0, ctx_len,
            reinterpret_cast<jint*>(ctx.data()));
    }

    jsize tok_len = env->GetArrayLength(tokenIds);
    std::vector<sime::TokenID> tokens(static_cast<std::size_t>(tok_len));
    if (tok_len > 0) {
        env->GetIntArrayRegion(tokenIds, 0, tok_len,
            reinterpret_cast<jint*>(tokens.data()));
    }
    g_sime->LearnUserSentence(ctx, tokens);
}

} // extern "C"

// Convert UTF-16 text to standard UTF-8 for the native blocklist.
static std::string Utf8FromJString(JNIEnv* env, jstring str) {
    std::string out;
    if (!str) return out;
    const jsize n = env->GetStringLength(str);
    const jchar* chars = env->GetStringChars(str, nullptr);
    if (!chars) return out;
    for (jsize i = 0; i < n; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < n) {
            const uint32_t lo = chars[i + 1];
            if (lo >= 0xDC00 && lo <= 0xDFFF) {
                cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                ++i;
            }
        }
        if (cp < 0x80) {
            out.push_back(static_cast<char>(cp));
        } else if (cp < 0x800) {
            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
            out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }
    env->ReleaseStringChars(str, chars);
    return out;
}

extern "C" {

JNIEXPORT jintArray JNICALL
Java_com_shiyu_sime_SimeEngine_nativeTokenIdsForTexts(
    JNIEnv* env, jclass /*clazz*/, jobjectArray texts) {
    if (!texts || !g_sime || !g_sime->Ready()) return nullptr;
    const jsize n = env->GetArrayLength(texts);
    std::vector<std::string> values;
    values.reserve(static_cast<std::size_t>(n));
    for (jsize i = 0; i < n; ++i) {
        jstring item = static_cast<jstring>(env->GetObjectArrayElement(texts, i));
        values.push_back(Utf8FromJString(env, item));
        if (item) env->DeleteLocalRef(item);
    }
    const auto ids = g_sime->TokenIdsForTexts(values);
    jintArray out = env->NewIntArray(n);
    if (!out || ids.size() != static_cast<std::size_t>(n)) return out;
    std::vector<jint> result(ids.begin(), ids.end());
    env->SetIntArrayRegion(out, 0, n, result.data());
    return out;
}

JNIEXPORT jint JNICALL
Java_com_shiyu_sime_SimeEngine_nativeScoreStrokeCandidates(
    JNIEnv* env, jclass /*clazz*/, jintArray candidateIds, jintArray contextIds) {
    if (!g_sime || !g_sime->Ready() || !candidateIds) {
        g_results.clear();
        return 0;
    }
    const jsize candidateCount = env->GetArrayLength(candidateIds);
    const jsize contextCount = contextIds ? env->GetArrayLength(contextIds) : 0;
    std::vector<jint> candidateValues(static_cast<std::size_t>(candidateCount));
    std::vector<jint> contextValues(static_cast<std::size_t>(contextCount));
    if (candidateCount > 0) {
        env->GetIntArrayRegion(candidateIds, 0, candidateCount, candidateValues.data());
    }
    if (contextCount > 0) {
        env->GetIntArrayRegion(contextIds, 0, contextCount, contextValues.data());
    }
    std::vector<sime::TokenID> candidates(candidateValues.begin(), candidateValues.end());
    std::vector<sime::TokenID> context(contextValues.begin(), contextValues.end());
    g_results = g_sime->ScoreStrokeCandidates(candidates, context);
    return static_cast<jint>(g_results.size());
}

JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativeSetBlockedTexts(
    JNIEnv* env, jclass /*clazz*/, jobjectArray texts) {
    if (!g_sime || !g_sime->Ready()) return;
    std::vector<std::string> blocked;
    if (texts) {
        const jsize n = env->GetArrayLength(texts);
        blocked.reserve(static_cast<std::size_t>(n));
        for (jsize i = 0; i < n; ++i) {
            jstring item = static_cast<jstring>(env->GetObjectArrayElement(texts, i));
            std::string value = Utf8FromJString(env, item);
            if (item) env->DeleteLocalRef(item);
            if (!value.empty()) blocked.push_back(std::move(value));
        }
    }
    g_sime->SetBlockedTexts(blocked);
}

} // extern "C"
