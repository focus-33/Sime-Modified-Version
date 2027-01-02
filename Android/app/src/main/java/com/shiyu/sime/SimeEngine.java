package com.shiyu.sime;

import android.content.Context;

import com.shiyu.sime.ime.engine.DecodeResult;
import com.shiyu.sime.ime.engine.StrokeIndex;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.IOException;

/**
 * Java wrapper for the native SIME engine.
 *
 * <p>Asset extraction and {@code nativeLoadResources} run on a one-shot
 * background thread (started by {@link #start(Context)}). Decode methods
 * are called from the InputKernel's single-thread executor (off the main
 * thread) so that UI rendering is never blocked by JNI work.
 *
 * <p>Decode calls store results on the C++ side; Java reads them back
 * through typed accessors ({@code nativeResultText}, etc.) instead of
 * marshalling a {@code String[]} quad with CSV-encoded token IDs.
 */
public class SimeEngine {
    /**
     * Bumped whenever the bundled {@code sime.dict} / {@code sime.cnt}
     * assets change. The deployed copy in app private storage carries
     * a marker file with the version it was extracted from; mismatches
     * trigger a re-extract on the next {@link #start(Context)}.
     */
    private static final int ASSET_VERSION = 14;
    private static final String ASSET_VERSION_MARKER = ".deployed_version";

    private static boolean sLoaded = false;
    private static volatile boolean fuzzyPinyinEnabled = true;
    private static volatile int fuzzyPinyinCategoryMask = 0x0f;

    static {
        try {
            System.loadLibrary("sime_jni");
            sLoaded = true;
        } catch (UnsatisfiedLinkError ignored) {
        }
    }

    // ===== Native methods =====
    private static native boolean nativeLoadResources(String triePath, String modelPath);
    private static native boolean nativeIsReady();
    private static native int nativeContextSize();
    private static native int[] nativeTokenCharCounts(int[] ids);
    private static native String[] nativeTokenTexts(int[] ids);
    private static native int[] nativeTokenIdsForTexts(String[] texts);
    private static native void nativeResetCaches();
    private static native void nativeReleaseMemory();
    private static native void nativePurgeAllocator();
    private static native void nativeLogMemory(String tag);
    private static native void nativeClearResults();

    // Decode methods store results in C++, return count.
    private static native int nativeDecodeSentence(String input, int extra);
    private static native int nativeDecodeNumSentence(String prefixLetters, String digits, int extra);
    private static native int nativeDecodeManualRunFromCache(String joinedRun);
    private static native int nativeGetTokens(String prefix, int limit, boolean enOnly);
    private static native int nativeNextTokens(int[] contextIds, int limit);
    private static native String[] nativeT9PinyinSyllables(String digits, int limit);
    private static native int nativeScoreStrokeCandidates(int[] candidateIds, int[] contextIds);

    // One JNI crossing transfers the complete result batch.
    private static native DecodeResult[] nativeReadResults();

    // Typed accessors for stored results.
    private static native String nativeResultText(int index);
    private static native String nativeResultUnits(int index);
    private static native int nativeResultConsumed(int index);
    private static native int[] nativeResultTokenIds(int index);
    private static native float nativeResultScore(int index);

    // User-history LM (sentences.txt). Persists user picks across
    // sessions so repeated bigrams get a score boost on next decode.
    private static native boolean nativeLoadUserSentence(String path);
    private static native boolean nativeSaveUserSentence(String path);
    private static native void nativeSetUserSentenceEnabled(boolean enabled);
    private static native void nativeSetFuzzyPinyinEnabled(boolean enabled);
    private static native void nativeSetFuzzyPinyinCategoryMask(int mask);
    private static native void nativeLearnUserSentence(int[] context, int[] tokens);
    private static native void nativeSetBlockedTexts(String[] texts);

    /** Set true once init has loaded the native resources successfully. */
    private volatile boolean ready = false;
    private volatile StrokeIndex strokeIndex;
    private volatile String[] blockedTextSnapshot = new String[0];

    /**
     * Absolute path to the on-disk user-sentence history file.
     * Set during {@link #doStart} once the data dir is known.
     */
    private volatile String userSentencePath = null;

    /**
     * Number of accepted learns waiting to be persisted. We flush at
     * threshold or on lifecycle hooks (onFinishInput, detach, onTrimMemory).
     */
    private int pendingUserSentenceSaves = 0;
    private static final int USER_SENTENCE_FLUSH_THRESHOLD = 8;
    private static final String USER_SENTENCE_FILENAME = "sentences.txt";

    /** Update Native T9 fuzzy-pinyin matching immediately. */
    public static void setFuzzyPinyinEnabled(boolean enabled) {
        fuzzyPinyinEnabled = enabled;
        if (nativeIsReady()) nativeSetFuzzyPinyinEnabled(enabled);
    }

    /** Update the enabled Native T9 fuzzy-pinyin rule categories. */
    public static void setFuzzyPinyinCategoryMask(int mask) {
        fuzzyPinyinCategoryMask = mask & 0x1f;
        if (nativeIsReady()) nativeSetFuzzyPinyinCategoryMask(fuzzyPinyinCategoryMask);
    }

    public boolean isReady() {
        return ready;
    }

    public void setBlockedTexts(String[] texts) {
        String[] snapshot = texts != null ? texts.clone() : new String[0];
        blockedTextSnapshot = snapshot;
        if (ready) nativeSetBlockedTexts(snapshot);
    }

    /** Max context tokens the LM can use (n-gram order minus 1). */
    public int contextSize() {
        return ready ? nativeContextSize() : 2;
    }

    /** Character count of each dictionary token, or null when the engine is not ready. */
    public int[] tokenCharCounts(int[] ids) {
        if (!ready || ids == null) return null;
        return nativeTokenCharCounts(ids);
    }

    /** UTF-8 dictionary text for each token id, or null when the engine is not ready. */
    public String[] tokenTexts(int[] ids) {
        if (!ready || ids == null) return null;
        return nativeTokenTexts(ids);
    }

    /**
     * Idle-time trim: separator cache, mmap'd dictionary / model pages and freed allocator
     * pages are handed back to the kernel. Everything is rebuilt lazily on the next decode.
     */
    public void releaseMemory() {
        if (sLoaded) nativeReleaseMemory();
    }

    /** Return the allocator's freed (dirty) pages to the kernel now. */
    public void purgeAllocator() {
        if (sLoaded) nativePurgeAllocator();
    }

    /** Memory diagnostics to logcat tag "SimeMem"; only when debug.sime.meminfo=1. */
    public void logMemory(String tag) {
        if (sLoaded) nativeLogMemory(tag);
    }

    /** Release the native dictionary's separator cache. */
    public void resetCaches() {
        if (ready) nativeResetCaches();
    }

    /** Drop the last JNI decode batch after the input session has ended. */
    public void clearNativeResults() {
        if (sLoaded) nativeClearResults();
    }

    /**
     * Kick off engine initialization on a one-shot background thread.
     * Returns immediately. Until init finishes, {@link #isReady()}
     * returns {@code false} and the decode methods return empty arrays.
     */
    public void start(Context context) {
        final Context appCtx = context.getApplicationContext();
        synchronized (START_LOCK) {
            if (ready || starting) return;
            starting = true;
        }
        new Thread(() -> {
            try {
                for (int attempt = 0; attempt < MAX_START_ATTEMPTS && !ready; attempt++) {
                    if (attempt > 0) {
                        // A failed load may be caused by a damaged copy of
                        // the data; wipe it so the next attempt re-extracts.
                        purgeDeployed(new File(appCtx.getFilesDir(), "sime"));
                        try { Thread.sleep(1500); } catch (InterruptedException e) { break; }
                    }
                    doStart(appCtx);
                }
            } finally {
                starting = false;
            }
        }, "sime-init").start();
    }

    /**
     * Safety net: if the engine is not ready and no start is in flight
     * (first launch after install, or an earlier start failed), start it
     * again. Cheap to call; safe from any thread.
     */
    public void ensureStarted(Context context) {
        if (!ready && !starting) start(context);
    }

    private static final Object START_LOCK = new Object();
    private static final int MAX_START_ATTEMPTS = 3;
    private volatile boolean starting = false;
    private Runnable readyListener;

    /** Register a one-shot callback; runs immediately if initialization already finished. */
    public void setOnReadyListener(Runnable listener) {
        boolean callNow;
        synchronized (this) {
            readyListener = listener;
            callNow = ready && listener != null;
            if (callNow) readyListener = null;
        }
        if (callNow) listener.run();
    }

    private void notifyReady() {
        Runnable callback;
        synchronized (this) {
            callback = readyListener;
            readyListener = null;
        }
        if (callback != null) callback.run();
    }

    private static void purgeDeployed(File dataDir) {
        String[] names = {ASSET_VERSION_MARKER, "sime.dict", "sime.cnt"};
        for (String n : names) {
            //noinspection ResultOfMethodCallIgnored
            new File(dataDir, n).delete();
        }
    }

    /**
     * Mark the engine as no longer ready. The native library is
     * process-wide and is not unloaded.
     */
    public synchronized void stop() {
        // Persist accepted native learns before making the wrapper unavailable.
        flushUserSentence();
        ready = false;
    }

    /** Decode unit input to candidates. */
    public DecodeResult[] decodeSentence(String input, int extra) {
        if (!ready) return new DecodeResult[0];
        int count = nativeDecodeSentence(input, extra);
        DecodeResult[] results = readResults(count);
        return results;
    }

    /**
     * Num-key (T9 / nine-key) decode.
     */
    public DecodeResult[] decodeNumSentence(String prefixLetters, String digits, int extra) {
        if (!ready) return new DecodeResult[0];
        int count = nativeDecodeNumSentence(
                prefixLetters != null ? prefixLetters : "", digits, extra);
        DecodeResult[] results = readResults(count);
        return results;
    }

    /** Return the frequency-ordered stroke names assigned to a keyboard key. */
    public String strokeNamesForKey(char key) {
        StrokeIndex index = strokeIndex;
        return index != null ? index.getStrokeNamesForKey(key) : "";
    }

    /** Return prefix-aware stroke ranking from the independent stroke corpus. */
    public String strokeNamesForKey(char key, String prefix) {
        StrokeIndex index = strokeIndex;
        return index != null ? index.getStrokeNamesForKey(key, prefix) : "";
    }

    /** Return ID-bearing next-stroke options ranked by corpus context. */
    public java.util.List<StrokeIndex.StrokeOption> strokeOptionsForKey(
            char key, String prefix, int[] selectedIds) {
        StrokeIndex index = strokeIndex;
        return index != null ? index.getStrokeOptionsForKey(key, prefix, selectedIds)
                : java.util.Collections.emptyList();
    }

    /** Digits-only callers retain the original fuzzy lookup. */
    public DecodeResult[] scoreStrokeCandidates(String code, int[] contextIds) {
        return scoreStrokeCandidates(code, null, contextIds);
    }

    /** Exact IDs constrain selected positions; other digit positions remain fuzzy. */
    public DecodeResult[] scoreStrokeCandidates(String code, int[] selectedIds, int[] contextIds) {
        if (!ready || strokeIndex == null || code == null || code.isEmpty()) return new DecodeResult[0];
        boolean hasExact = false;
        if (selectedIds != null) {
            for (int id : selectedIds) if (id >= 0) { hasExact = true; break; }
        }
        final boolean useMixedQuery = hasExact;
        int[] candidateIds = useMixedQuery
                ? strokeIndex.findTokenIds(code, selectedIds) : strokeIndex.findTokenIds(code);
        if (candidateIds.length == 0) return new DecodeResult[0];
        int count = nativeScoreStrokeCandidates(candidateIds,
                contextIds != null ? contextIds : new int[0]);
        DecodeResult[] results = readResults(count);
        java.util.Arrays.sort(results, (left, right) -> {
            boolean leftExact = left.tokenIds.length > 0 && (useMixedQuery
                    ? strokeIndex.isExactMatch(code, selectedIds, left.tokenIds[0])
                    : strokeIndex.isExactMatch(code, left.tokenIds[0]));
            boolean rightExact = right.tokenIds.length > 0 && (useMixedQuery
                    ? strokeIndex.isExactMatch(code, selectedIds, right.tokenIds[0])
                    : strokeIndex.isExactMatch(code, right.tokenIds[0]));
            if (leftExact != rightExact) return leftExact ? -1 : 1;
            return Float.compare(right.score, left.score);
        });
        // Match the existing decoder's practical candidate ceiling; the expanded
        // grid creates one view per result and should not receive thousands.
        return results.length > 200
                ? java.util.Arrays.copyOf(results, 200) : results;
    }

    /** Return cached pre-pruning candidates for a confirmed pinyin run, or null on a miss. */
    public DecodeResult[] decodeManualRunFromCache(String joinedRun) {
        if (!ready || joinedRun == null || joinedRun.isEmpty()) return null;
        int count = nativeDecodeManualRunFromCache(joinedRun);
        return count < 0 ? null : readResults(count);
    }

    /**
     * Prefix completion: return tokens starting with {@code prefix}.
     */
    public DecodeResult[] getTokens(String prefix, int limit, boolean enOnly) {
        if (!ready || prefix == null || prefix.isEmpty())
            return new DecodeResult[0];
        int count = nativeGetTokens(prefix, limit, enOnly);
        DecodeResult[] results = readResults(count);
        return results;
    }

    /** Return context-conditioned next-token predictions from the native LM. */
    public DecodeResult[] nextTokens(int[] contextIds, int limit) {
        if (!ready || contextIds == null || contextIds.length == 0 || limit <= 0)
            return new DecodeResult[0];
        int count = nativeNextTokens(contextIds, limit);
        return readResults(count);
    }

    /**
     * Return legal pinyin syllables whose T9 spelling consumes a prefix of
     * {@code digits}. Used to fill the T9 left strip independently of hanzi
     * candidate recall.
     */
    public String[] t9PinyinSyllables(String digits, int limit) {
        if (!ready || digits == null || digits.isEmpty() || limit <= 0)
            return new String[0];
        return nativeT9PinyinSyllables(digits, limit);
    }

    /**
     * Record a single user pick into the in-memory history LM and bump the
     * dirty counter. Triggers a flush once {@link #USER_SENTENCE_FLUSH_THRESHOLD}
     * accumulated learns have happened. Cheap when engine isn't ready —
     * just a no-op.
     */
    public synchronized void learnUserSentence(int[] context, int[] tokens) {
        if (tokens == null || tokens.length == 0) return;
        if (!ready) {
            
            return;
        }
        nativeLearnUserSentence(context != null ? context : new int[0], tokens);
        pendingUserSentenceSaves++;
        
        if (pendingUserSentenceSaves >= USER_SENTENCE_FLUSH_THRESHOLD) {
            flushUserSentence();
        }
    }

    /**
     * Persist the in-memory user-history to disk if there are pending
     * learns since the last flush. Called from lifecycle hooks
     * (onFinishInput, detach, onTrimMemory) and as the threshold safety
     * net inside {@link #learnUserSentence}.
     */
    public synchronized void flushUserSentence() {
        if (!ready || pendingUserSentenceSaves == 0
                || userSentencePath == null) return;
        if (nativeSaveUserSentence(userSentencePath)) {
            
            pendingUserSentenceSaves = 0;
        } else {
            // Keep the dirty count so a later lifecycle flush can retry.
            
            
        }
    }

    // ===== Internals =====

    /** Read stored results from C++ via typed accessors. */
    private static DecodeResult[] readResults(int count) {
        if (count <= 0) return new DecodeResult[0];
        DecodeResult[] results = nativeReadResults();
        return results != null ? results : new DecodeResult[0];
    }

    private void doStart(Context appCtx) {
        synchronized (DO_START_LOCK) {
            doStartLocked(appCtx);
        }
    }

    private static final Object DO_START_LOCK = new Object();

    private void doStartLocked(Context appCtx) {
        if (ready) return;
        if (!sLoaded) {
            
            return;
        }
        try {
            File filesDir = appCtx.getFilesDir();
            File dataDir = new File(filesDir, "sime");
            // mkdirs() may return false when another initializer creates the
            // directory between exists() and mkdirs(). Verify the final state
            // instead of treating that harmless race as a startup failure.
            if (!dataDir.isDirectory() && !dataDir.mkdirs()
                    && !dataDir.isDirectory()) {
                
                return;
            }
            if (!dataDir.canWrite()) {
                
                return;
            }
            ensureAssetsFresh(appCtx, dataDir);
            String triePath = new File(dataDir, "sime.dict").getAbsolutePath();
            String modelPath = new File(dataDir, "sime.cnt").getAbsolutePath();
            if (!nativeLoadResources(triePath, modelPath)) {
                return;
            }
            strokeIndex = loadStrokeIndex(appCtx);
            nativeSetFuzzyPinyinEnabled(fuzzyPinyinEnabled);
            nativeSetFuzzyPinyinCategoryMask(fuzzyPinyinCategoryMask);
            // Load any persisted user-sentence history; vocab-signature
            // mismatch (LM regen) silently rejects the old file and a
            // fresh one is written on the next flush.
            userSentencePath =
                new File(dataDir, USER_SENTENCE_FILENAME).getAbsolutePath();
            nativeLoadUserSentence(userSentencePath);
            nativeSetUserSentenceEnabled(true);
            nativeSetBlockedTexts(blockedTextSnapshot);
            // The load phase allocates and frees a lot; return those freed pages now
            // (this thread exits right after, and jemalloc purges only when an arena
            // sees allocation activity).
            nativePurgeAllocator();
            ready = true;
            
            notifyReady();
        } catch (Throwable t) {
            
        }
    }

    private void ensureAssetsFresh(Context ctx, File dataDir) {
        File marker = new File(dataDir, ASSET_VERSION_MARKER);
        int deployed = readMarkerVersion(marker);
        if (deployed != ASSET_VERSION) {
            
            new File(dataDir, "sime.dict").delete();
            new File(dataDir, "sime.cnt").delete();
            new File(dataDir, "sime.ft.dict.txt").delete();
            new File(dataDir, "stroke.index.tsv").delete();
            new File(dataDir, "gru.embedding.i8").delete();
            new File(dataDir, "gru.pinyin.ncnn.param").delete();
            new File(dataDir, "gru.pinyin.ncnn.bin").delete();
            new File(dataDir, "gru.t9.ncnn.param").delete();
            new File(dataDir, "gru.t9.ncnn.bin").delete();
        }
        boolean trieOk    = extractAsset(ctx, "sime.dict", dataDir);
        boolean cntOk     = extractAsset(ctx, "sime.cnt",  dataDir);
        boolean ftOk      = extractAsset(ctx, "sime.ft.dict.txt", dataDir);
        boolean strokeIndexOk = extractAsset(ctx, "stroke.index.tsv", dataDir);
        boolean gruEmbeddingOk = extractAsset(ctx, "gru.embedding.i8", dataDir);
        boolean gruPinyinParamOk = extractAsset(ctx, "gru.pinyin.ncnn.param", dataDir);
        boolean gruPinyinModelOk = extractAsset(ctx, "gru.pinyin.ncnn.bin", dataDir);
        boolean gruT9ParamOk = extractAsset(ctx, "gru.t9.ncnn.param", dataDir);
        boolean gruT9ModelOk = extractAsset(ctx, "gru.t9.ncnn.bin", dataDir);
        boolean gruOk = gruEmbeddingOk && gruPinyinParamOk && gruPinyinModelOk
                && gruT9ParamOk && gruT9ModelOk;
        if (trieOk && cntOk && ftOk && strokeIndexOk && gruOk
                && deployed != ASSET_VERSION) {
            writeMarkerVersion(marker, ASSET_VERSION);
        }
    }

    private StrokeIndex loadStrokeIndex(Context context) {
        try (InputStream input = context.getAssets().open("stroke.index.tsv")) {
            return StrokeIndex.load(input, SimeEngine::nativeTokenIdsForTexts);
        } catch (IOException e) {
            return null;
        }
    }

    private static int readMarkerVersion(File marker) {
        if (!marker.exists()) return -1;
        try (FileInputStream fis = new FileInputStream(marker)) {
            byte[] buf = new byte[16];
            int n = fis.read(buf);
            if (n <= 0) return -1;
            return Integer.parseInt(new String(buf, 0, n).trim());
        } catch (IOException | NumberFormatException e) {
            
            return -1;
        }
    }

    private static void writeMarkerVersion(File marker, int version) {
        try (FileOutputStream fos = new FileOutputStream(marker)) {
            fos.write(Integer.toString(version).getBytes());
        } catch (IOException e) {
            
        }
    }

    private static boolean extractAsset(Context context, String assetName, File destDir) {
        File dest = new File(destDir, assetName);
        if (dest.exists() && dest.length() > 0) return true;
        // Write to a temp file and rename, so an interrupted extraction
        // (process killed, IME restarted) can never leave a truncated
        // file that later looks complete.
        File tmp = new File(destDir, assetName + ".tmp");
        try (InputStream is = context.getAssets().open(assetName);
             FileOutputStream os = new FileOutputStream(tmp)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
            os.getFD().sync();
        } catch (IOException e) {
            
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        if (!tmp.renameTo(dest)) {
            
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        
        return true;
    }
}
