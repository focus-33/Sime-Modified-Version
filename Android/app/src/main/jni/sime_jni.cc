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
#include <dlfcn.h>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace {

std::unique_ptr<sime::Sime> g_sime;
std::mutex g_engine_mutex;
std::vector<sime::DecodeResult> g_results;

void PurgeNativeAllocator() {
#ifdef __ANDROID__
    // mallopt(M_PURGE) is available from Android 9 (API 28).
    // Resolve it dynamically because this app supports API 24+.
    using MalloptFn = int (*)(int, int);
    static const MalloptFn mallopt_fn =
        reinterpret_cast<MalloptFn>(dlsym(RTLD_DEFAULT, "mallopt"));
    if (mallopt_fn) {
        constexpr int kMPurge = -101;  // Bionic M_PURGE
        mallopt_fn(kMPurge, 0);
    }
#endif
}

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

JNIEXPORT jboolean JNICALL
Java_com_shiyu_sime_SimeEngine_nativeLoadResources(
    JNIEnv* env, jclass /*clazz*/,
    jstring triePath, jstring modelPath) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);

    auto trie = jstringToString(env, triePath);
    auto model = jstringToString(env, modelPath);

    g_sime = std::make_unique<sime::Sime>(trie, model);
    if (!g_sime->Ready()) {
        g_sime.reset();
        return JNI_FALSE;
    }

    // Initialization touches the mapped dictionary and language-model files.
    // Drop those clean file-backed pages while the engine is idle; they are
    // faulted back in on demand during decoding. Also return any free native
    // allocator pages left behind by initialization.
    g_sime->ReleaseMemory();
    PurgeNativeAllocator();
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_shiyu_sime_SimeEngine_nativeIsReady(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
    return (g_sime && g_sime->Ready()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_shiyu_sime_SimeEngine_nativeContextSize(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
    return (g_sime && g_sime->Ready()) ? g_sime->ContextSize() : 2;
}

// Character count of each token id (0 for an unknown id), used to find the word
// boundaries of a decoded sentence from its token ids.
JNIEXPORT jintArray JNICALL
Java_com_shiyu_sime_SimeEngine_nativeTokenCharCounts(
    JNIEnv* env, jclass /*clazz*/, jintArray ids) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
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

JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativeResetCaches(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
    if (g_sime && g_sime->Ready()) g_sime->ResetCaches();
}

JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativeReleaseMemory(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
    std::vector<sime::DecodeResult>().swap(g_results);
    if (g_sime && g_sime->Ready()) g_sime->ReleaseMemory();
    PurgeNativeAllocator();
}

JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativeClearResults(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
    std::vector<sime::DecodeResult>().swap(g_results);
}

JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativeUnloadResources(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
    std::vector<sime::DecodeResult>().swap(g_results);
    g_sime.reset();
    PurgeNativeAllocator();
}

// ===== Decode (store results, return count) =====

JNIEXPORT jint JNICALL
Java_com_shiyu_sime_SimeEngine_nativeDecodeSentence(
    JNIEnv* env, jclass /*clazz*/,
    jstring input, jint extra) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);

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
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);

    if (!g_sime || !g_sime->Ready()) { g_results.clear(); return 0; }
    auto prefix = jstringToString(env, prefixLetters);
    auto d = jstringToString(env, digits);
    std::size_t e = extra > 0 ? static_cast<std::size_t>(extra) : 0;
    g_results = g_sime->DecodeNumSentence(d, prefix, e);
    return static_cast<jint>(g_results.size());
}

JNIEXPORT jint JNICALL
Java_com_shiyu_sime_SimeEngine_nativeGetTokens(
    JNIEnv* env, jclass /*clazz*/,
    jstring prefix, jint limit, jboolean enOnly) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);

    if (!g_sime || !g_sime->Ready()) { g_results.clear(); return 0; }
    auto prefix_str = jstringToString(env, prefix);
    g_results = g_sime->GetTokens(prefix_str,
        static_cast<std::size_t>(limit),
        static_cast<bool>(enOnly));
    return static_cast<jint>(g_results.size());
}

JNIEXPORT jobjectArray JNICALL
Java_com_shiyu_sime_SimeEngine_nativeT9PinyinSyllables(
    JNIEnv* env, jclass /*clazz*/,
    jstring digits, jint limit) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);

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
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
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
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
    auto i = static_cast<std::size_t>(index);
    if (i >= g_results.size()) return env->NewStringUTF("");
    return env->NewStringUTF(g_results[i].text.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_shiyu_sime_SimeEngine_nativeResultUnits(
    JNIEnv* env, jclass /*clazz*/, jint index) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
    auto i = static_cast<std::size_t>(index);
    if (i >= g_results.size()) return env->NewStringUTF("");
    return env->NewStringUTF(g_results[i].units.c_str());
}

JNIEXPORT jint JNICALL
Java_com_shiyu_sime_SimeEngine_nativeResultConsumed(
    JNIEnv* /*env*/, jclass /*clazz*/, jint index) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
    auto i = static_cast<std::size_t>(index);
    if (i >= g_results.size()) return 0;
    return static_cast<jint>(g_results[i].cnt);
}

JNIEXPORT jfloat JNICALL
Java_com_shiyu_sime_SimeEngine_nativeResultScore(
    JNIEnv* /*env*/, jclass /*clazz*/, jint index) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
    auto i = static_cast<std::size_t>(index);
    if (i >= g_results.size()) return -1000.0f;
    return static_cast<jfloat>(g_results[i].score);
}

JNIEXPORT jintArray JNICALL
Java_com_shiyu_sime_SimeEngine_nativeResultTokenIds(
    JNIEnv* env, jclass /*clazz*/, jint index) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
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
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
    if (!g_sime || !g_sime->Ready()) return JNI_FALSE;
    auto p = jstringToString(env, path);
    return g_sime->LoadUserSentence(p) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_shiyu_sime_SimeEngine_nativeSaveUserSentence(
    JNIEnv* env, jclass /*clazz*/, jstring path) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
    if (!g_sime || !g_sime->Ready()) return JNI_FALSE;
    auto p = jstringToString(env, path);
    return g_sime->SaveUserSentence(p) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativeSetUserSentenceEnabled(
    JNIEnv* /*env*/, jclass /*clazz*/, jboolean enabled) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
    if (!g_sime || !g_sime->Ready()) return;
    g_sime->SetUserSentenceEnabled(static_cast<bool>(enabled));
}

JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativeLearnUserSentence(
    JNIEnv* env, jclass /*clazz*/,
    jintArray contextIds, jintArray tokenIds) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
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

JNIEXPORT void JNICALL
Java_com_shiyu_sime_SimeEngine_nativeSetBlockedTexts(
    JNIEnv* env, jclass /*clazz*/, jobjectArray texts) {
    std::lock_guard<std::mutex> engine_lock(g_engine_mutex);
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
