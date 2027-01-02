package com.shiyu.sime.ime;

import com.shiyu.sime.ime.engine.DecodeResult;
import com.shiyu.sime.ime.engine.FuzzyPinyinEngine;
import com.shiyu.sime.ime.engine.PinyinSyllables;
import com.shiyu.sime.ime.engine.LearnedSentenceStore;
import com.shiyu.sime.ime.engine.ContextualSelectionMemory;
import com.shiyu.sime.ime.engine.RepeatedCandidateMemory;
import com.shiyu.sime.ime.engine.Decoder;
import com.shiyu.sime.ime.PinyinUtil;
import com.shiyu.sime.ime.keyboard.KeyType;
import com.shiyu.sime.ime.keyboard.SimeKey;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import com.shiyu.sime.ime.engine.StrokeIndex;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Input logic core. Owns the single {@link InputState} instance, dispatches
 * key and candidate events, calls into the {@link Decoder}, and notifies the
 * IME service via {@link Listener} and the UI via {@link StateObserver}.
 *
 * <p>The behaviour here is the source of truth for Android input semantics
 * and is intentionally aligned with {@code Linux/fcitx5/src/sime.cc}. See
 * {@code private/SimeAndroidRefactor.md} sections 4 and 5 for the rules.
 */
public class InputKernel {

    /**
     * Extra full-sentence alternatives to request from the decoder per
     * keystroke (Layer 1). Layer 2 single-syllable / single-char
     * alternatives are always returned in full. Mirrors Linux fcitx5
     * default {@code nbest=0}.
     */
    private static final int EXTRA_SENTENCES = 0;

    /** Maximum number of English prefix completions to request. */
    private static final int ENGLISH_COMPLETION_LIMIT = 10;

    /** Side effects requested by the kernel, forwarded to the IME service. */
    public interface Listener {
        /** Commit finalized text to the input connection. */
        void onCommitText(String text);

        /** Legacy commit hook for clients that need post-commit work. */
        default void onCommitText(String text, Runnable confirmLearning) {
            onCommitText(text);
            if (confirmLearning != null) confirmLearning.run();
        }

        /** Delete {@code count} characters before the cursor (passthrough). */
        void onDeleteBefore(int count);

        /** Ask the host to execute the default enter action. */
        void onSendEnter();

        /** Optional composing text preview (may be empty). */
        void onSetComposingText(String preedit);

        /** Text-editing panel action: cursor move, select, cut/copy/paste... */
        default void onEditAction(String action) {}
    }

    /** UI subscribes to immutable snapshots. */
    public interface StateObserver {
        void onStateChanged(Snapshot snapshot);
    }

    /** Immutable snapshot of all UI-visible state. */
    public static final class Snapshot {
        public final InputState state;
        public final List<DecodeResult> candidates;
        public final List<PinyinAlt> pinyinAlts;
        public final String topUnits;
        public final KeyboardMode mode;
        public final ChineseLayout chineseLayout;
        public final String englishBuffer;
        /** True while the candidate strip is showing the T9 "1 key" punctuation picker. */
        public final boolean inPunctuationPicker;
        /** Candidate temporarily selected by the 250ms T9 以词定字 gesture; -1 when inactive. */
        public final int wordToCharCandidateIndex;
        public final boolean strokeInputMode;
        public final String strokeKeyOptions;
        public final List<StrokeIndex.StrokeOption> strokeOptions;

        public Snapshot(InputState state, List<DecodeResult> candidates,
                 List<PinyinAlt> pinyinAlts, String topUnits,
                 KeyboardMode mode, ChineseLayout chineseLayout,
                 String englishBuffer) {
            this(state, candidates, pinyinAlts, topUnits, mode,
                    chineseLayout, englishBuffer, false, -1, false);
        }

        public Snapshot(InputState state, List<DecodeResult> candidates,
                 List<PinyinAlt> pinyinAlts, String topUnits,
                 KeyboardMode mode, ChineseLayout chineseLayout,
                 String englishBuffer, boolean inPunctuationPicker) {
            this(state, candidates, pinyinAlts, topUnits, mode, chineseLayout,
                    englishBuffer, inPunctuationPicker, -1, false);
        }

        public Snapshot(InputState state, List<DecodeResult> candidates,
                 List<PinyinAlt> pinyinAlts, String topUnits,
                 KeyboardMode mode, ChineseLayout chineseLayout,
                 String englishBuffer, boolean inPunctuationPicker,
                 int wordToCharCandidateIndex) {
            this(state, candidates, pinyinAlts, topUnits, mode, chineseLayout,
                    englishBuffer, inPunctuationPicker, wordToCharCandidateIndex, false);
        }

        public Snapshot(InputState state, List<DecodeResult> candidates,
                 List<PinyinAlt> pinyinAlts, String topUnits,
                 KeyboardMode mode, ChineseLayout chineseLayout,
                 String englishBuffer, boolean inPunctuationPicker,
                 int wordToCharCandidateIndex, boolean strokeInputMode) {
            this(state, candidates, pinyinAlts, topUnits, mode, chineseLayout,
                    englishBuffer, inPunctuationPicker, wordToCharCandidateIndex,
                    strokeInputMode, "");
        }

        public Snapshot(InputState state, List<DecodeResult> candidates,
                 List<PinyinAlt> pinyinAlts, String topUnits,
                 KeyboardMode mode, ChineseLayout chineseLayout,
                 String englishBuffer, boolean inPunctuationPicker,
                 int wordToCharCandidateIndex, boolean strokeInputMode,
                 String strokeKeyOptions) {
            this.state = state;
            this.candidates = candidates;
            this.pinyinAlts = pinyinAlts;
            this.topUnits = topUnits;
            this.mode = mode;
            this.chineseLayout = chineseLayout;
            this.englishBuffer = englishBuffer;
            this.inPunctuationPicker = inPunctuationPicker;
            this.wordToCharCandidateIndex = wordToCharCandidateIndex;
            this.strokeInputMode = strokeInputMode;
            this.strokeKeyOptions = strokeKeyOptions != null ? strokeKeyOptions : "";
            this.strokeOptions = Collections.emptyList();
        }

        public Snapshot(InputState state, List<DecodeResult> candidates,
                 List<PinyinAlt> pinyinAlts, String topUnits,
                 KeyboardMode mode, ChineseLayout chineseLayout,
                 String englishBuffer, boolean inPunctuationPicker,
                 int wordToCharCandidateIndex, boolean strokeInputMode,
                 List<StrokeIndex.StrokeOption> strokeOptions) {
            this.state = state;
            this.candidates = candidates;
            this.pinyinAlts = pinyinAlts;
            this.topUnits = topUnits;
            this.mode = mode;
            this.chineseLayout = chineseLayout;
            this.englishBuffer = englishBuffer;
            this.inPunctuationPicker = inPunctuationPicker;
            this.wordToCharCandidateIndex = wordToCharCandidateIndex;
            this.strokeInputMode = strokeInputMode;
            this.strokeKeyOptions = "";
            this.strokeOptions = strokeOptions != null ? new ArrayList<>(strokeOptions)
                    : Collections.<StrokeIndex.StrokeOption>emptyList();
        }
    }

    private final Decoder decoder;
    private final InputState state = new InputState();
    /** Per-digit selection: -1 stays fuzzy; non-negative IDs are exact. */
    private final List<Integer> selectedStrokeIds = new ArrayList<>();
    /** Four-token history reserved for Java contextual selection memory. */
    private final List<Integer> contextualContextIds = new ArrayList<>();
    private final Runner engineRunner;
    private final Runner mainRunner;
    private volatile boolean detached;

    private interface Runner {
        void post(Runnable r);
        void quitSafely();
    }

    private static final class HandlerRunner implements Runner {
        private final Handler handler;
        private final HandlerThread thread;

        HandlerRunner(Handler handler, HandlerThread thread) {
            this.handler = handler;
            this.thread = thread;
        }

        @Override
        public void post(Runnable r) {
            handler.post(r);
        }

        @Override
        public void quitSafely() {
            if (thread != null) thread.quitSafely();
        }
    }

    private static final class DirectRunner implements Runner {
        @Override
        public void post(Runnable r) {
            r.run();
        }

        @Override
        public void quitSafely() {
            // no-op
        }
    }

    /** Persisted preference; the settings UI will expose it separately. */
    private boolean autoSpaceEnglishWords = true;
    /** Tracks whether the last IME-committed text ends with an ASCII word. */
    private boolean previousCommitEndsWithAsciiWord = false;

    private KeyboardMode mode = KeyboardMode.CHINESE;
    private KeyboardMode previousMode = KeyboardMode.CHINESE;
    private boolean translationMode = false;
    /** Return to Chinese T9 after the user picks a symbol from its 符号 key. */
    private boolean returnToT9ChineseAfterSymbol;

    private boolean isChineseLike() {
        return mode == KeyboardMode.CHINESE;
    }
    private ChineseLayout chineseLayout = ChineseLayout.T9;
    /** Active only for the nine-key Chinese keyboard; toggled by long-pressing Space. */
    private boolean strokeInputMode = false;
    /** True while the candidate strip shows native next-token predictions after a stroke pick. */
    private boolean strokePredictionMode = false;
    private boolean traditionalEnabled = false;
    private com.shiyu.sime.ime.data.TraditionalConverter tradConverter;
    /** Set true while the user is in a password / OTP / "no personalized
     *  learning" field; learning is suppressed until the field changes. */
    private boolean privateField = false;

    private List<DecodeResult> candidates = Collections.emptyList();
    /** Final visible candidates that originate from the decoder, excluding Java memory entries. */
    private List<DecodeResult> engineCandidates = Collections.emptyList();
    /** Decoder candidates visible when the first segment of the current manual composition was picked. */
    private List<DecodeResult> compositionStartEngineCandidates = Collections.emptyList();
    private int compositionStartInputLength;
    private String compositionStartRawInput = "";
    private RepeatedCandidateMemory repeatedCandidateMemory;

    /**
     * Recently decoded composition states. Backspace commonly returns to an
     * exact earlier buffer, so restore the complete candidate snapshot rather
     * than running the native lattice decoder again.
     */
    private static final int DECODE_CACHE_LIMIT = 32;
    private static final class DecodedSnapshot {
        final List<DecodeResult> candidates;
        final List<DecodeResult> engineCandidates;
        final List<PinyinAlt> pinyinAlts;
        final String topUnits;

        DecodedSnapshot(List<DecodeResult> candidates,
                        List<DecodeResult> engineCandidates,
                        List<PinyinAlt> pinyinAlts, String topUnits) {
            this.candidates = new ArrayList<>(candidates);
            this.engineCandidates = new ArrayList<>(engineCandidates);
            this.pinyinAlts = new ArrayList<>(pinyinAlts);
            this.topUnits = topUnits;
        }
    }
    private final LinkedHashMap<String, DecodedSnapshot> decodeCache =
            new LinkedHashMap<String, DecodedSnapshot>(DECODE_CACHE_LIMIT, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        Map.Entry<String, DecodedSnapshot> eldest) {
                    return size() > DECODE_CACHE_LIMIT;
                }
            };

    /** Native dictionary syllable checks are repeated across candidates in one manual run. */
    private final LinkedHashMap<String, Boolean> nativeSyllableWordCache =
            new LinkedHashMap<String, Boolean>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 128;
                }
            };

    private void clearDecodeCache() {
        decodeCache.clear();
        nativeManualRunCache.clear();
    }

    /** Native dictionary candidates for explicit T9 word groups entered with the 1-key separator. */
    private final LinkedHashMap<String, List<DecodeResult>> nativeT9GroupCache =
            new LinkedHashMap<String, List<DecodeResult>>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<DecodeResult>> eldest) {
                    return size() > 64;
                }
            };

    /** Native results for manually confirmed T9 syllable runs; accessed only on the engine thread. */
    private static final int NATIVE_MANUAL_RUN_CACHE_LIMIT = 24;
    private final LinkedHashMap<String, DecodeResult[]> nativeManualRunCache =
            new LinkedHashMap<String, DecodeResult[]>(NATIVE_MANUAL_RUN_CACHE_LIMIT, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, DecodeResult[]> eldest) {
                    return size() > NATIVE_MANUAL_RUN_CACHE_LIMIT;
                }
            };

    private DecodeResult[] nativeManualRunResults(String joined) {
        String cacheKey = joined + "\u0001" + fuzzyPinyinCacheKey();
        DecodeResult[] cached = nativeManualRunCache.get(cacheKey);
        if (cached != null) return cached.clone();
        DecodeResult[] decoded = decoder.decodeManualRunFromCache(joined);
        // A manual-run cache can return an empty array when the confirmed
        // spelling has no cached native path (including a fuzzy source spelling).
        // Retry through the full-pinyin decoder; this is a confirmed pinyin run,
        // not a T9 digit-prefix query.
        if (decoded == null || decoded.length == 0) {
            decoded = decoder.decodeSentence(joined, 0);
        }
        DecodeResult[] snapshot = decoded == null
                ? new DecodeResult[0] : decoded.clone();
        nativeManualRunCache.put(cacheKey, snapshot);
        return snapshot.clone();
    }

    /** Distinguishes cached results produced under different fuzzy-pinyin settings. */
    private static String fuzzyPinyinCacheKey() {
        return (FuzzyPinyinEngine.isEnabled() ? "1" : "0")
                + ":" + FuzzyPinyinEngine.getCategoryMask();
    }

    private List<DecodeResult> nativeT9GroupCandidates(String digits) {
        String cacheKey = digits + "\u0001" + fuzzyPinyinCacheKey();
        List<DecodeResult> cached = nativeT9GroupCache.get(cacheKey);
        if (cached != null) return cached;
        DecodeResult[] decoded = decoder.decodeNumSentence("", digits, 0);
        List<DecodeResult> nativeResults = new ArrayList<>();
        if (decoded != null) {
            for (DecodeResult result : decoded) {
                if (!result.experimentalExtra && hasNativeDictionaryTokens(result)
                        && result.consumed == digits.length()
                        && result.text != null && !result.text.isEmpty()
                        && result.units != null && !result.units.isEmpty()) {
                    nativeResults.add(result);
                }
            }
        }
        nativeT9GroupCache.put(cacheKey, nativeResults);
        return nativeResults;
    }

    /**
     * Enforce the word groups explicitly separated with the T9 1-key separator.
     * Each completed group must resolve entirely to native dictionary tokens. A group
     * may be one multi-syllable token or a sequence of native tokens; every syllable
     * must also exist natively.
     */
    private boolean matchesManualT9Groups(DecodeResult candidate, String digits) {
        if (candidate == null || digits == null || digits.indexOf('\'') < 0
                || candidate.consumed <= 0 || candidate.text == null
                || candidate.units == null) return true;
        int consumed = Math.min(candidate.consumed, digits.length());
        if (consumed < digits.length() && digits.charAt(consumed) != '\'') return false;

        List<String> groups = new ArrayList<>();
        int cursor = 0;
        while (cursor < consumed) {
            int separator = digits.indexOf('\'', cursor);
            int end = separator >= 0 && separator < consumed ? separator : consumed;
            if (end == cursor) return false;
            groups.add(digits.substring(cursor, end));
            if (separator >= 0 && separator < consumed) {
                cursor = separator + 1;
                if (cursor == consumed) break; // trailing separator; no empty group
            } else {
                cursor = end;
            }
        }
        if (groups.isEmpty()) return false;

        String[] candidateUnits = splitConfirmedPinyin(
                candidate.units.toLowerCase(java.util.Locale.ROOT));
        int[] candidateChars = candidate.text.codePoints().toArray();
        if (candidateUnits.length != candidateChars.length) return false;
        return matchManualT9Groups(groups, 0, candidate, candidateUnits,
                candidateChars, 0, 0);
    }

    private boolean matchManualT9Groups(List<String> groups, int groupIndex,
            DecodeResult candidate, String[] candidateUnits, int[] candidateChars,
            int unitOffset, int charOffset) {
        if (groupIndex == groups.size()) {
            return unitOffset == candidateUnits.length && charOffset == candidateChars.length;
        }
        String groupDigits = groups.get(groupIndex);
        List<DecodeResult> groupCandidates =
                new ArrayList<>(nativeT9GroupCandidates(groupDigits));
        java.util.Set<DecodeResult> learnedGroupCandidates =
                java.util.Collections.newSetFromMap(
                        new java.util.IdentityHashMap<DecodeResult, Boolean>());
        // An exact learned word is also a valid completed group, even when it
        // has no native multi-syllable dictionary-token entry. Its stored code
        // must match this group exactly; its reading is checked below.
        if (!privateField && learnedSentenceStore != null) {
            for (LearnedSentenceStore.Entry entry : learnedSentenceStore.find(
                    learnedLayoutId(), groupDigits)) {
                if (entry.code == null || !entry.code.equals(groupDigits)
                        || entry.text == null || entry.text.isEmpty()
                        || entry.pinyin == null || entry.pinyin.isEmpty()
                        || (tuning != null && tuning.isBlocked(entry.text))) continue;
                DecodeResult learned = new DecodeResult(
                        entry.text, entry.pinyin, groupDigits.length());
                groupCandidates.add(learned);
                learnedGroupCandidates.add(learned);
            }
        }
        for (DecodeResult group : groupCandidates) {
            String[] groupUnits = splitConfirmedPinyin(
                    group.units.toLowerCase(java.util.Locale.ROOT));
            int[] groupChars = group.text.codePoints().toArray();
            if (groupUnits.length != groupChars.length
                    || unitOffset + groupUnits.length > candidateUnits.length
                    || charOffset + groupChars.length > candidateChars.length) continue;
            boolean learnedGroup = learnedGroupCandidates.contains(group);
            boolean validSyllables = true;
            for (String syllable : groupUnits) {
                if (!isPinyinSyllableOrFuzzy(syllable)
                        || (!learnedGroup && !hasNativeSyllableWord(syllable))) {
                    validSyllables = false;
                    break;
                }
            }
            if (!validSyllables) continue;

            boolean sameText = true;
            for (int i = 0; i < groupChars.length; i++) {
                if (candidateChars[charOffset + i] != groupChars[i]) {
                    sameText = false;
                    break;
                }
            }
            if (!sameText) continue;
            boolean sameReading = true;
            for (int i = 0; i < groupUnits.length; i++) {
                if (!fuzzySyllableEquivalent(groupUnits[i], candidateUnits[unitOffset + i])) {
                    sameReading = false;
                    break;
                }
            }
            if (sameReading && matchManualT9Groups(groups, groupIndex + 1,
                    candidate, candidateUnits, candidateChars,
                    unitOffset + groupUnits.length, charOffset + groupChars.length)) return true;
        }
        return false;
    }

    /** [PD-V7] Drop cached candidate lists after learned data was cleared. */
    public void clearCaches() {
        engineRunner.post(() -> { clearDecodeCache(); redecodeAndPublish(); });
    }

    /**
     * [PD-V10/V11] The first undecided syllable(s) were tapped in the left panel, so they are as
     * certain as full-keyboard input. Let k be the number of consecutive tapped syllables from
     * the start. Candidates, in this order: words the user learned for exactly that reading,
     * native dictionary entries with exactly that reading (or the first syllable alone),
     * engine words of exactly k syllables, then every character of the first syllable.
     * Returns null when the first undecided syllable was not tapped by the user.
     */
    private List<DecodeResult> tappedSyllableCandidates(String start, int startStripped,
            DecodeResult[] raw, int consumedInput,
            List<LearnedSentenceStore.Entry> exactLearnedEntries) {
        String[] fixed = splitConfirmedPinyin(start);
        if (fixed.length == 0) return null;
        boolean[] manual = manualSyllableFlags(fixed.length);
        int k = 0;
        while (k < fixed.length && manual[k]) k++;
        if (k == 0) return null;
        String[] run = new String[k];
        StringBuilder compactBuilder = new StringBuilder();
        for (int i = 0; i < k; i++) {
            run[i] = fixed[i].toLowerCase(java.util.Locale.ROOT);
            if (run[i].isEmpty()) return null;
            compactBuilder.append(run[i]);
        }
        String compact = compactBuilder.toString();
        String joined = String.join("'", run);
        int consumedRun = consumedForLetters(compact.length());
        int consumedFirst = consumedForLetters(run[0].length());
        if (consumedRun <= 0 || consumedFirst <= 0) return null;

        List<DecodeResult> list = new ArrayList<>();
        java.util.HashSet<String> seenTexts = new java.util.HashSet<>();

        if (!privateField && learnedSentenceStore != null) {
            // decode() has already queried this exact original T9 code through the
            // store's layout/code index. Reuse that snapshot instead of copying and
            // scanning every learned entry again on each manually confirmed syllable.
            // The index applies the same layout, exact-code and uses>=1 conditions.
            for (LearnedSentenceStore.Entry e : exactLearnedEntries) {
                if (e.text == null || e.text.isEmpty() || e.pinyin == null
                        || (tuning != null && tuning.isBlocked(e.text))) continue;
                String[] learnedSyllables = e.pinyin.toLowerCase(java.util.Locale.ROOT).split("'");
                if (learnedSyllables.length < k) continue;
                boolean prefixMatches = true;
                for (int i = 0; i < k; i++) {
                    if (!fuzzySyllableEquivalent(run[i], learnedSyllables[i])) {
                        prefixMatches = false;
                        break;
                    }
                }
                if (prefixMatches && seenTexts.add(e.text)) {
                    list.add(new DecodeResult(e.text, e.pinyin, consumedInput));
                }
            }
            for (LearnedSentenceStore.Entry e
                    : learnedSentenceStore.findByPinyin(learnedLayoutId(), compact)) {
                if (tuning != null && tuning.isBlocked(e.text)) continue;
                if (seenTexts.add(e.text)) list.add(new DecodeResult(e.text, joined, consumedRun));
            }
            // [PD-V12] Also match by the typed key code, in case a word was learned with a
            // differently formatted reading: same keys, one character per tapped syllable.
            for (LearnedSentenceStore.Entry e : learnedSentenceStore.find(
                    learnedLayoutId(), encodeT9(compact))) {
                if (e.text == null || e.text.codePointCount(0, e.text.length()) != k) continue;
                if (tuning != null && tuning.isBlocked(e.text)) continue;
                String ep = e.pinyin == null ? "" : e.pinyin.replace("'", "").toLowerCase();
                if (!ep.isEmpty() && !ep.equals(compact)) continue;
                if (seenTexts.add(e.text)) list.add(new DecodeResult(e.text, joined, consumedRun));
            }
        }
        List<DecodeResult> words = new ArrayList<>();
        List<DecodeResult> chars = new ArrayList<>();
        Map<String, Float> nativeCharacterScores = new java.util.HashMap<>();
        for (DecodeResult r : nativeManualRunResults(joined)) {
            if (r == null || r.text == null || r.text.isEmpty()) continue;
            if (tuning != null && tuning.isBlocked(r.text)) continue;
            String[] decodedSyllables = splitConfirmedPinyin(
                    r.units == null ? "" : r.units.toLowerCase(java.util.Locale.ROOT));
            int count = r.text.codePointCount(0, r.text.length());
            // A manually confirmed run may be re-segmented only as a last resort:
            // every resulting syllable must be a native dictionary word, and the
            // complete reading must be one native dictionary token. This prevents
            // arbitrary character/word synthesis from otherwise legal syllables.
            // A one-character result always belongs to the frequency-ranked character
            // section, including when only one syllable has been confirmed. Keep its
            // native unigram score even when a learned entry already added it.
            if (count == 1 && r.consumed == run[0].length()
                    && isNativeDictionaryToken(r)
                    && matchesManualReading(new String[] {run[0]}, decodedSyllables)) {
                Float previousScore = nativeCharacterScores.get(r.text);
                if (previousScore == null || r.score > previousScore) {
                    nativeCharacterScores.put(r.text, r.score);
                }
                if (seenTexts.add(r.text)) {
                    chars.add(new DecodeResult(r.text, r.units, consumedFirst, r.tokenIds,
                            r.score, r.fuzzyMatchCount, r.fuzzyPenalty));
                }
            } else if (count == decodedSyllables.length && r.consumed == joined.length()
                    && isNativeDictionaryToken(r)
                    && matchesManualReading(run, decodedSyllables)) {
                if (seenTexts.add(r.text)) {
                    words.add(new DecodeResult(r.text, r.units, consumedRun, r.tokenIds,
                            r.score, r.fuzzyMatchCount, r.fuzzyPenalty));
                }
            }
        }
        // [PD-V29] Engine candidates that CONTINUE past the tapped syllables and still begin with
        // exactly those syllables, taken from the normal decode (which had them fixed). The
        // best whole-input sentence goes right after the user's own entries, so a phrase such as
        // 凌寒独自开 is offered after tapping "ling" instead of forcing one character at a time;
        // the remaining continuations come after all the characters of the tapped syllable.
        List<DecodeResult> wholeSentences = new ArrayList<>();
        List<DecodeResult> continuations = new ArrayList<>();
        if (raw != null) {
            for (DecodeResult r : raw) {
                if (r == null || r.text == null || r.text.isEmpty() || r.units == null) continue;
                if (tuning != null && tuning.isBlocked(r.text)) continue;
                int consumedDigits = Math.max(0, r.consumed - start.length());
                int rawDigitSpan = t9RawDigitSpan(
                        state.buffer.substring(Math.max(state.selectedLength(), state.lettersEnd)),
                        consumedDigits);
                if (rawDigitSpan < 0) continue;
                int consumed = r.consumed + startStripped
                        + rawDigitSpan - consumedDigits;
                if (consumed <= consumedRun) continue;           // must go beyond the tapped part
                String[] units = r.units.split("'");
                if (units.length <= k) continue;
                boolean same = true;
                for (int i = 0; i < k; i++) {
                    if (!fuzzySyllableEquivalent(run[i],
                            units[i].toLowerCase(java.util.Locale.ROOT))) {
                        same = false;
                        break;
                    }
                }
                if (!same || !seenTexts.add(r.text)) continue;
                DecodeResult cand = new DecodeResult(r.text, r.units, consumed, r.tokenIds,
                        r.score, r.fuzzyMatchCount, r.fuzzyPenalty);
                if (consumed >= consumedInput) {
                    if (wholeSentences.isEmpty()) wholeSentences.add(cand);
                } else if (continuations.size() < 12) {
                    continuations.add(cand);
                }
            }
        }
        // Keep multi-character memory entries in their existing priority order,
        // but merge all single-character entries into one section ranked by the
        // native unigram score. This prevents a learned single character
        // from jumping ahead of more frequent dictionary characters.
        List<DecodeResult> ordered = new ArrayList<>(list.size() + wholeSentences.size()
                + words.size() + chars.size() + continuations.size());
        List<DecodeResult> singleCharacters = new ArrayList<>();
        for (DecodeResult candidate : list) {
            if (candidate.text != null
                    && candidate.text.codePointCount(0, candidate.text.length()) == 1) {
                singleCharacters.add(candidate);
            } else {
                ordered.add(candidate);
            }
        }
        ordered.addAll(wholeSentences);
        ordered.addAll(words);
        singleCharacters.addAll(chars);
        Collections.sort(singleCharacters, (left, right) -> {
            float leftScore = nativeCharacterScores.containsKey(left.text)
                    ? nativeCharacterScores.get(left.text) : Float.NEGATIVE_INFINITY;
            float rightScore = nativeCharacterScores.containsKey(right.text)
                    ? nativeCharacterScores.get(right.text) : Float.NEGATIVE_INFINITY;
            return Float.compare(rightScore, leftScore);
        });
        ordered.addAll(singleCharacters);
        ordered.addAll(continuations);
        list = ordered;
        // Once the user has explicitly confirmed a syllable, an empty
        // validated result is meaningful: do not fall back to ordinary decoder
        // candidates that may have re-segmented that confirmed syllable.
        return list;
    }

    /**
     * [PD-V30] Words of two or more characters (learned suffix words the user
     * confirmed at least once) whose key code equals the END of the typed digits. Each is joined
     * to the engine's best sentence for the digits in front of it. At most one such candidate is
     * returned, so a trained word like 豆萁 can finish "煮豆燃豆" instead of the engine's "丝".
     */
    private void addEndAnchoredWordCandidates(String digits, int consumedInput,
            List<DecodeResult> output, java.util.Set<String> seenKeys) {
        if (digits.length() < 4) return;
        class Word {
            final String text; final String pinyin; final String code;
            Word(String t, String p, String c) {
                text = t; pinyin = p; code = c;
            }
        }
        List<Word> words = new ArrayList<>();
        if (!privateField && learnedSentenceStore != null) {
            for (LearnedSentenceStore.Entry e : learnedSentenceStore.findSuffixes(
                    learnedLayoutId(), digits, 1, 3)) {
                if (e.text == null || e.text.codePointCount(0, e.text.length()) < 2) continue;
                words.add(new Word(e.text, e.pinyin == null ? "" : e.pinyin, e.code));
            }
        }
        for (Word w : words) {
            if (tuning != null && tuning.isBlocked(w.text)) continue;
            String prefixDigits = digits.substring(0, digits.length() - w.code.length());
            if (prefixDigits.length() < 2) continue;
            for (DecodeResult r : decoder.decodeNumSentence("", prefixDigits, 0)) {
                if (r == null || r.text == null || r.text.isEmpty() || r.units == null) continue;
                if (r.consumed != prefixDigits.length()) continue;
                if (PinyinUtil.countRealChars(r.units) != prefixDigits.length()) continue;
                String text = r.text + w.text;
                if (tuning != null && tuning.isBlocked(text)) continue;
                String units = w.pinyin.isEmpty() ? r.units : r.units + "'" + w.pinyin;
                DecodeResult composed = new DecodeResult(text, units, consumedInput,
                        new int[0], 0f, 0, 0f);
                if (seenKeys.add(candidateKey(composed))) {
                    output.add(composed);
                    return; // one is enough
                }
                break;
            }
        }
    }

    /**
     * [PD-V32] The leading parts of the engine's best whole-input sentence that end on one
     * of its own word boundaries, longest first (each at least two characters). For
     * 山外青山楼外楼 = 山外 | 青山 | 楼外楼 that is 山外青山 and 山外 - never 山外青山楼外 or
     * 山外青山楼, which cut the word 楼外楼 in half. (The old [PD-V30] version simply
     * dropped the last one and two characters.) Word lengths come from the sentence's token
     * ids; without them no parts are offered rather than arbitrary cuts.
     */
    private List<DecodeResult> sentenceLeadingParts(DecodeResult top, int consumedInput,
            java.util.Set<String> seenKeys) {
        List<DecodeResult> parts = new ArrayList<>();
        if (top == null || top.text == null || top.units == null) return parts;
        int[] ids = top.tokenIds;
        if (ids == null || ids.length < 2) return parts;
        String[] units = top.units.split("'");
        int[] cps = top.text.codePoints().toArray();
        int n = units.length;
        if (n < 4 || cps.length != n) return parts;
        int[] counts = decoder.tokenCharCounts(ids);
        if (counts == null || counts.length != ids.length) return parts;
        int total = 0;
        for (int c : counts) total += c;
        if (total != cps.length) return parts;  // token text does not match the sentence

        // Prefix lengths (in characters) at the sentence's own word boundaries.
        int[] boundaries = new int[ids.length - 1];
        int running = 0;
        for (int k = 0; k < boundaries.length; k++) {
            running += counts[k];
            boundaries[k] = running;
        }
        for (int k = boundaries.length - 1; k >= 0; k--) {   // longest first
            int m = boundaries[k];
            if (m < 2 || m >= n) continue;
            StringBuilder text = new StringBuilder();
            StringBuilder unitText = new StringBuilder();
            int letters = 0;
            for (int i = 0; i < m; i++) {
                text.appendCodePoint(cps[i]);
                if (i > 0) unitText.append('\'');
                unitText.append(units[i]);
                letters += units[i].length();
            }
            int consumed = consumedForLetters(letters);
            if (consumed <= 0 || consumed >= consumedInput) continue;
            if (tuning != null && tuning.isBlocked(text.toString())) continue;
            DecodeResult part = new DecodeResult(text.toString(), unitText.toString(), consumed);
            if (seenKeys.add(candidateKey(part))) parts.add(part);
        }
        return parts;
    }

    /**
     * True when the candidate list is showing T9 "1 key" punctuation
     * options instead of decoded hanzi. Picking commits the punctuation
     * directly; any other key dismisses the picker first.
     */
    private boolean inPunctuationPicker = false;

    /** Two-stage T9 phrase-to-character selection: candidate first, character second. */
    private boolean inWordToCharMode = false;
    private boolean choosingWordToCharCharacter = false;
    private String wordToCharPhrase = "";
    private int wordToCharCandidateIndex = -1;

    /** Punctuation shown by the T9 "1 key" picker, in display order. */
    private static final String[] T9_NUM_PUNCTUATION = {
            "@", "#", "*", "～", "(", ")", "——", "“", "”", "……"
    };
    private List<PinyinAlt> pinyinAlts = Collections.emptyList();
    /** Segmented pinyin string of the current top candidate, for preedit. */
    private String topUnits = "";

    /** Token IDs of each selection, parallel with state.selections. */
    private final List<int[]> selectionTokenIds = new ArrayList<>();

    /** English keyboard buffer (not yet committed). */
    private final StringBuilder englishBuffer = new StringBuilder();

    /**
     * A possible segmentation of the leading digits into pinyin letters.
     * Shown in the T9 left strip while input is active.
     */
    public static final class PinyinAlt {
        /** Display string without separators, e.g. {@code "ni"}. */
        public final String letters;
        /** Segmented string with {@code '} separators, e.g. {@code "ni'hao"}. */
        public final String units;
        /** How many digits this alternative consumes from the digit region. */
        public final int digitCount;

        public PinyinAlt(String letters, String units, int digitCount) {
            this.letters = letters;
            this.units = units;
            this.digitCount = digitCount;
        }
    }

    private Listener listener;
    private StateObserver observer;

    public InputKernel(Decoder decoder) {
        this.decoder = decoder;
        HandlerThread engineThread = new HandlerThread("sime-engine");
        engineThread.start();
        this.engineRunner = new HandlerRunner(
                new Handler(engineThread.getLooper()), engineThread);
        this.mainRunner = new HandlerRunner(
                new Handler(Looper.getMainLooper()), null);
        state.maxContextIds = decoder.contextSize();
    }

    InputKernel(Decoder decoder, boolean synchronous) {
        this.decoder = decoder;
        if (synchronous) {
            this.engineRunner = new DirectRunner();
            this.mainRunner = new DirectRunner();
        } else {
            HandlerThread engineThread = new HandlerThread("sime-engine");
            engineThread.start();
            this.engineRunner = new HandlerRunner(
                    new Handler(engineThread.getLooper()), engineThread);
            this.mainRunner = new HandlerRunner(
                    new Handler(Looper.getMainLooper()), null);
        }
        state.maxContextIds = decoder.contextSize();
    }

    // ===== Lifecycle =====

    public void attach(Listener l, StateObserver o) {
        this.listener = l;
        this.observer = o;
    }

    public void detach() {
        if (detached) return;
        detached = true;
        this.listener = null;
        this.observer = null;
        if (!flushLearningWrites(1500L)) {
            
        }
        engineRunner.quitSafely();
    }

    /**
     * Drain engine-thread learning work first, then wait for its queued file snapshots.
     * The caller is bounded to the requested timeout plus a short scheduling allowance.
     */
    public boolean flushLearningWrites(long timeoutMs) {
        final long waitMs = Math.max(1L, timeoutMs);
        final CountDownLatch completed = new CountDownLatch(1);
        final AtomicBoolean persisted = new AtomicBoolean(false);
        try {
            engineRunner.post(() -> {
                try {
                    decoder.flushUserSentence();
                    persisted.set(com.shiyu.sime.ime.engine.LearningFileIO
                            .flushPendingWrites(waitMs));
                    decoder.clearTransientResults();
                } catch (RuntimeException error) {
                    
                } finally {
                    completed.countDown();
                }
            });
            return completed.await(waitMs + 500L, TimeUnit.MILLISECONDS)
                    && persisted.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public void onStartInput() {
        engineRunner.post(this::resetAll);
    }

    /** Reset every transient input mode after the IME window returns to foreground. */
    /** Idle-time memory trim: drop decode caches and the last native result batch. */
    public void trimMemory() {
        if (detached) return;
        engineRunner.post(() -> {
            clearDecodeCache();
            nativeSyllableWordCache.clear();
            nativeT9GroupCache.clear();
            decoder.clearTransientResults();
        });
    }

    public void resetToDefault() {
        engineRunner.post(() -> {
            // Remove any unfinished preedit without committing it to the host.
            fireSetComposingText("");
            mode = KeyboardMode.CHINESE;
            previousMode = KeyboardMode.CHINESE;
            returnToT9ChineseAfterSymbol = false;
            state.clearContext();
            contextualContextIds.clear();
            resetAll();
        });
    }

    /** Route the confirm key to the translation session while it is active. */
    public void setTranslationMode(boolean enabled) {
        engineRunner.post(() -> translationMode = enabled);
    }

    /** Discard only the current uncommitted input; preserve the selected language mode. */
    public void clearInputComposition() {
        engineRunner.post(() -> {
            fireSetComposingText("");
            resetAll();
        });
    }

    public void onFinishInput() {
        engineRunner.post(() -> {
            resetAll();
            // Persist any pending learns at session end so we don't lose
            // them if the IME process is reaped without onDestroy.
            decoder.flushUserSentence();
            if (!com.shiyu.sime.ime.engine.LearningFileIO.flushPendingWrites(1500L)) {
                
            }
            decoder.clearTransientResults();
        });
    }

    // ===== State accessors =====

    /** Only for creating initial snapshot before engine thread starts. */
    public ChineseLayout getInitialChineseLayout() { return chineseLayout; }

    public void setChineseLayout(ChineseLayout l) {
        engineRunner.post(() -> {
            this.chineseLayout = l;
            clearDecodeCache();
        });
    }

    public void setTraditionalEnabled(boolean enabled) {
        engineRunner.post(() -> {
            this.traditionalEnabled = enabled;
            clearDecodeCache();
            if (!enabled) {
                if (tradConverter != null) tradConverter.unload();
                publish();
                return;
            }
            if (tradConverter == null) {
                publish();
                return;
            }
            // Load the conversion table when traditional output is enabled at runtime.
            // Re-publish only after loading finishes so candidates use the selected script.
            tradConverter.loadAsync(() -> engineRunner.post(() -> {
                if (!traditionalEnabled) {
                    // A load may finish after the user has switched back to simplified.
                    tradConverter.unload();
                    return;
                }
                clearDecodeCache();
                publish();
            }));
            publish();
        });
    }

    /** Kept for compatibility; automatic English word spacing is removed. */
    public void setAutoSpaceEnglishWords(boolean enabled) {
        engineRunner.post(() -> this.autoSpaceEnglishWords = enabled);
    }

    /**
     * [PD-V24] Long-press 1 while idle: show the frequently used emoji in the candidate bar,
     * exactly like the short-press 1 punctuation strip (same picker, same dismissal rules).
     * Called again while it is open, it closes it.
     */
    public void showQuickEmojiPicker(List<String> emojis) {
        engineRunner.post(() -> {
            flushStaleDecode();
            if (inPunctuationPicker) {
                dismissPunctuationPicker(/*publish=*/true);
                return;
            }
            if (!isChineseLike() || !state.buffer.isEmpty() || emojis == null) return;
            java.util.ArrayList<DecodeResult> out = new java.util.ArrayList<>(emojis.size());
            for (String e : emojis) {
                if (e != null && !e.isEmpty()) out.add(new DecodeResult(e, "", 0));
            }
            if (out.isEmpty()) return;
            candidates = out;
            topUnits = "";
            pinyinAlts = Collections.emptyList();
            inPunctuationPicker = true;
            publish();
        });
    }

    /** Same idea for the T9 "1 key" punctuation strip. */
    public void dismissPunctuationPickerPublic() {
        engineRunner.post(() -> {
            if (inPunctuationPicker) {
                dismissPunctuationPicker(/*publish=*/true);
            }
        });
    }

    public void setPrivateField(boolean privateField) {
        engineRunner.post(() -> {
            if (this.privateField == privateField) return;
            this.privateField = privateField;
            clearDecodeCache();
        });
    }

    public void setTraditionalConverter(
            com.shiyu.sime.ime.data.TraditionalConverter c) {
        this.tradConverter = c;
    }

    /** Commit raw text without changing the keyboard mode. */
    public void commitTextRaw(String text) {
        if (text == null || text.isEmpty()) return;
        engineRunner.post(() -> fireCommitText(text));
    }

    /**
     * Commit text picked from a sub-panel (clipboard / other panels). Flushes any in-flight composition the same way a
     * language switch does, commits the picked text verbatim, and
     * returns to the mode the user came from.
     */
    public void commitPanelText(String text) {
        if (text == null || text.isEmpty()) return;
        engineRunner.post(() -> {
            // Flush any current Chinese composition to keep state clean.
            if ((isChineseLike() || (mode == KeyboardMode.EMOJI
                    && previousMode == KeyboardMode.CHINESE)) && !state.buffer.isEmpty()) {
                String committed = state.committedText();
                String tail = !candidates.isEmpty()
                        ? tradTextOf(candidates.get(0))
                        : state.remaining();
                flushPendingContextChoices();
                fireCommitText(committed + tail);
                resetInput();
            }
            if (mode == KeyboardMode.ENGLISH && englishBuffer.length() > 0) {
                commitEnglishBuffer();
            }
            fireCommitText(text);
            switchModeInternal(previousMode);
        });
    }

    // ===== Key dispatch (posts to engine thread) =====

    public void onKey(SimeKey key) {
        if (key == null) return;
        pendingKeys.incrementAndGet();
        engineRunner.post(() -> {
            pendingKeys.decrementAndGet();
            onKeyInternal(key);
        });
    }

    /** Re-run decoding after the native engine finishes asynchronous startup. */
    public void onEngineReady() {
        engineRunner.post(() -> {
            state.maxContextIds = decoder.contextSize();
            clearDecodeCache();
            nativeSyllableWordCache.clear();
            nativeT9GroupCache.clear();
            if (isChineseLike() && !state.buffer.isEmpty()) {
                redecodeAndPublish();
            }
        });
    }

    /** Unified candidate pick — routes by mode on the engine thread. */
    public void onCandidatePick(int index) {
        engineRunner.post(() -> {
            flushStaleDecode();
            if (strokePredictionMode) {
                onStrokePredictionPickInternal(index);
            } else if (mode == KeyboardMode.ENGLISH) {
                onEnglishCompletionPickInternal(index);
            } else {
                onHanziCandidatePickInternal(index);
            }
        });
    }

    /** Enter the T9 phrase-to-character stage for a long-pressed candidate. */
    public void onWordToCharCandidatePick(int index) {
        engineRunner.post(() -> {
            flushStaleDecode();
            selectWordToCharCandidate(index);
        });
    }

    /** Cancel the temporary phrase-to-character selection and restore normal candidates. */
    public void cancelWordToCharSelection() {
        engineRunner.post(() -> {
            if (!inWordToCharMode) return;
            inWordToCharMode = false;
            choosingWordToCharCharacter = false;
            wordToCharPhrase = "";
            wordToCharCandidateIndex = -1;
            // The candidate list and its original ordering were never changed.
            // Publishing the inactive state restores the normal first candidate.
            publish();
        });
    }

    /** Actions of the candidate long-press menu. */
    public enum CandidateAction { MOVE_FIRST, MOVE_LAST, BLOCK }

    private com.shiyu.sime.ime.engine.CandidateTuning tuning;
    private LearnedSentenceStore learnedSentenceStore;
    private ContextualSelectionMemory contextualSelectionMemory;

    /** A manually chosen segment held until the completed composition is committed. */
    private static final class PendingContextChoice {
        final String pinyin;
        final String text;
        final int[] context;
        final int[] tokenIds;
        PendingContextChoice(String pinyin, String text, int[] context, int[] tokenIds) {
            this.pinyin = pinyin;
            this.text = text;
            this.context = context;
            this.tokenIds = tokenIds == null ? new int[0] : tokenIds.clone();
        }
    }
    private final List<PendingContextChoice> pendingContextChoices = new ArrayList<>();
    /** Learning writes collected during the current explicit candidate selection. */
    private final List<Runnable> pendingLearningActions = new ArrayList<>();
    /** Learning-action boundary for each provisional HANZI_PICK, enabling exact undo. */
    private final List<Integer> candidateLearningCheckpoints = new ArrayList<>();

    // ===== Coalescing of rapid typing =====
    /**
     * Keys posted to the engine thread but not started yet. When more keys
     * are already queued behind the one being handled, decoding for it is
     * pointless (its candidates would be replaced a few milliseconds later),
     * so it is skipped; only the last key of a burst decodes and publishes.
     */
    private final java.util.concurrent.atomic.AtomicInteger pendingKeys =
            new java.util.concurrent.atomic.AtomicInteger();
    /** Engine thread only: the state changed but its decode was skipped. */
    private boolean decodeStale = false;

    /** Make sure candidates match the state before anything reads them. */
    private void flushStaleDecode() {
        if (!decodeStale) return;
        decodeStale = false;
        redecodeAndPublish();
    }

    private void redecodeAndPublishCoalesced() {
        if (pendingKeys.get() > 0) {
            decodeStale = true;
            return;
        }
        decodeStale = false;
        redecodeAndPublish();
    }


    /** Rules store used by the long-press menu (null disables the menu). */
    public void setTuning(com.shiyu.sime.ime.engine.CandidateTuning t) {
        engineRunner.post(() -> {
            if (this.tuning != null) this.tuning.setBlockedListener(null);
            this.tuning = t;
            if (t != null) {
                t.setBlockedListener(() -> decoder.setBlockedTexts(t.blockedTexts()));
                decoder.setBlockedTexts(t.blockedTexts());
            } else {
                decoder.setBlockedTexts(new String[0]);
            }
            clearDecodeCache();
        });
    }

    /** Install the persistent store for complete sentences selected by the user. */
    public void setLearnedSentenceStore(LearnedSentenceStore store) {
        engineRunner.post(() -> { this.learnedSentenceStore = store; clearDecodeCache(); });
    }

    /** Install the independent memory for manually selected words and context. */
    public void setContextualSelectionMemory(ContextualSelectionMemory memory) {
        engineRunner.post(() -> { this.contextualSelectionMemory = memory; clearDecodeCache(); });
    }

    /** Install persistent exact-input promotion memory for repeatedly selected candidates. */
    public void setRepeatedCandidateMemory(RepeatedCandidateMemory memory) {
        engineRunner.post(() -> {
            repeatedCandidateMemory = memory;
            clearDecodeCache();
        });
    }

    /** Whether the candidate at the current strip can be reordered. */
    public boolean canTuneCandidates() {
        return !strokeInputMode && tuning != null && mode == KeyboardMode.CHINESE
                && !inPunctuationPicker
                && !state.buffer.isEmpty();
    }

    /** Candidate long-press menu entry point (移到首位/移到末尾/屏蔽). */
    public void onCandidateAction(int index, CandidateAction action) {
        engineRunner.post(() -> {
            flushStaleDecode();
            if (!canTuneCandidates()) return;
            if (index < 0 || index >= candidates.size()) return;
            List<DecodeResult> view = new ArrayList<>(candidates);
            switch (action) {
                case MOVE_FIRST: tuning.moveToFirst(view, index); break;
                case MOVE_LAST:  tuning.moveToLast(view, index); break;
                case BLOCK:      tuning.block(view.get(index).text); break;
            }
            clearDecodeCache();
            redecodeAndPublish();
        });
    }

    /** [PD-V18] Drag-and-drop: move the candidate at {@code from} to position {@code to}. */
    public void onCandidateMove(int from, int to) {
        engineRunner.post(() -> {
            flushStaleDecode();
            if (!canTuneCandidates()) return;
            if (from < 0 || to < 0 || from >= candidates.size() || to >= candidates.size()
                    || from == to) return;
            tuning.moveTo(new ArrayList<>(candidates), from, to);
            clearDecodeCache();
            redecodeAndPublish();
        });
    }

    /** English mode: tap on the highlighted "current word" cell —
     *  commit the buffer literally as if user pressed space. */
    public void onEnglishLiteralCommit() {
        engineRunner.post(() -> {
            flushStaleDecode();
            if (mode == KeyboardMode.ENGLISH && englishBuffer.length() > 0) {
                commitEnglishBuffer();
            }
        });
    }

    private void onKeyInternal(SimeKey key) {
        if (key.type == KeyType.WORD_TO_CHAR_CANDIDATE) {
            // The 250ms press gesture is only used to choose the phrase.
            // Once a phrase is selected, further holds cannot replace it.
            if (!inWordToCharMode && key.ch >= '1' && key.ch <= '9') {
                selectWordToCharCandidate(key.ch - '1');
            }
            return;
        }
        if (inWordToCharMode) {
            // Space confirms the complete phrase selected by the preceding
            // long press, using the normal candidate-pick/learning path.
            if (key.type == KeyType.SPACE) {
                int candidateIndex = wordToCharCandidateIndex;
                inWordToCharMode = false;
                choosingWordToCharCharacter = false;
                wordToCharPhrase = "";
                wordToCharCandidateIndex = -1;
                onHanziCandidatePickInternal(candidateIndex);
                return;
            }
            // Stage 2: short taps select a character from the selected phrase.
            // Digit 1 is delivered as SEPARATOR on the idle T9 key.
            if (key.type == KeyType.SEPARATOR) {
                pickWordCharacter(0);
                return;
            }
            if (key.type == KeyType.DIGIT && key.ch >= '2' && key.ch <= '9') {
                int count = wordToCharPhrase.codePointCount(0, wordToCharPhrase.length());
                pickWordCharacter(Math.min(key.ch - '1', count - 1));
                return;
            }
            // Non-selection keys leave the mode and continue with normal handling.
            inWordToCharMode = false;
            choosingWordToCharCharacter = false;
            wordToCharPhrase = "";
            wordToCharCandidateIndex = -1;
        }
        if (key.type != KeyType.LETTER && key.type != KeyType.DIGIT
                && key.type != KeyType.SEPARATOR) {
            flushStaleDecode();
        }
        if (inPunctuationPicker
                && key.type != KeyType.NUM_PUNCTUATION
                && key.type != KeyType.BACKSPACE) {
            // Backspace edits the host text but must leave the 1-key
            // punctuation candidates active so the user can still pick
            // a symbol immediately afterward.
            dismissPunctuationPicker(/*publish=*/true);
        }
        switch (key.type) {
            case LETTER:          handleLetter(key.ch); break;
            case DIRECT_LETTER:   fireCommitText(String.valueOf(key.ch)); break;
            case DIGIT:           handleDigit(key.ch); break;
            case WORD_TO_CHAR_CANDIDATE: break; // handled before normal dispatch
            case SEPARATOR:       handleSeparator(); break;
            case SPACE:           handleSpace(); break;
            case ENTER:           handleEnter(); break;
            case BACKSPACE:       handleBackspace(); break;
            case CLEAR:           resetAll(); break;
            case PUNCTUATION:     handlePunctuation(key.text); break;
            case NUM_PUNCTUATION: showPunctuationPicker(); break;
            case TO_NUMBER:
                returnToT9ChineseAfterSymbol = false;
                switchModeInternal(KeyboardMode.NUMBER);
                break;
            case TO_SYMBOL:
                returnToT9ChineseAfterSymbol = mode == KeyboardMode.CHINESE
                        && chineseLayout == ChineseLayout.T9;
                switchModeInternal(KeyboardMode.SYMBOL);
                break;
            case TO_BACK:
                returnToT9ChineseAfterSymbol = false;
                switchModeInternal(previousMode);
                break;
            case TOGGLE_STROKE_INPUT: handleToggleStrokeInput(); break;
            case TOGGLE_LANG:     handleToggleLang(); break;
            case EDIT:            fireEditAction(key.text); break;
        }
    }

    // ===== Listener fire methods (post to main thread) =====

    private void fireEditAction(String action) {
        if (action == null) return;
        mainRunner.post(() -> { if (listener != null) listener.onEditAction(action); });
    }

    private void fireCommitText(String text) {
        clearDecodeCache();
        decoder.onUserCommit(text);
        final List<Runnable> actions = new ArrayList<>(pendingLearningActions);
        pendingLearningActions.clear();
        // Apply learning to in-memory stores before dispatching the commit, but queue
        // crash-safe file writes on a dedicated worker so candidate decoding is not
        // blocked by fsync/rename operations on the engine thread.
        if (!actions.isEmpty()) {
            
            com.shiyu.sime.ime.engine.LearningFileIO.runWithDeferredWrites(() -> {
                for (Runnable action : actions) {
                    try {
                        action.run();
                    } catch (RuntimeException e) {
                        
                    }
                }
            });
            decoder.flushUserSentence();
            
            clearDecodeCache();
        }
        mainRunner.post(() -> {
            Listener current = listener;
            if (current != null) current.onCommitText(text);
        });
    }
    private void fireDeleteBefore(int count) {
        mainRunner.post(() -> { if (listener != null) listener.onDeleteBefore(count); });
    }
    private void fireSendEnter() {
        mainRunner.post(() -> { if (listener != null) listener.onSendEnter(); });
    }
    private void fireSetComposingText(String text) {
        mainRunner.post(() -> { if (listener != null) listener.onSetComposingText(text); });
    }

    private void showPunctuationPicker() {
        // The T9 1-key picker is a toggle: tapping 1 again closes it.
        if (inPunctuationPicker) {
            dismissPunctuationPicker(/*publish=*/true);
            return;
        }
        if (!isChineseLike()) {
            fireCommitText(T9_NUM_PUNCTUATION[0]);
            return;
        }
        // T9: while composing, the 1 key inserts a separator instead
        // of opening the punctuation picker (mirrors Linux sime.cc).
        if (chineseLayout == ChineseLayout.T9 && !state.buffer.isEmpty()) {
            handleSeparator();
            return;
        }
        java.util.ArrayList<DecodeResult> out =
                new java.util.ArrayList<>(T9_NUM_PUNCTUATION.length);
        for (String p : T9_NUM_PUNCTUATION) {
            out.add(new DecodeResult(p, "", 0));
        }
        candidates = out;
        topUnits = "";
        pinyinAlts = Collections.emptyList();
        inPunctuationPicker = true;
        publish();
    }

    private void dismissPunctuationPicker(boolean publish) {
        if (!inPunctuationPicker) return;
        inPunctuationPicker = false;
        candidates = Collections.emptyList();
        if (publish) publish();
    }

    // ===== Letter / digit =====

    private void handleLetter(char c) {
        if (mode == KeyboardMode.ENGLISH) {
            // English mode is literal input on both QWERTY and T9 layouts:
            // commit each tapped letter immediately.
            if (englishBuffer.length() > 0) commitEnglishBuffer();
            String literal = String.valueOf(c);
            fireCommitText(literal);
            previousCommitEndsWithAsciiWord = endsWithAsciiWord(literal);
            candidates = Collections.emptyList();
            publish();
            return;
        }
        if (!isChineseLike()) {
            fireCommitText(String.valueOf(c));
            return;
        }
        // QWERTY or T9 fallback letter: insert at lettersEnd, extend the
        // letter region. For QWERTY lettersEnd == buffer.length() so this
        // is equivalent to append.
        String buf = state.buffer;
        state.buffer = buf.substring(0, state.lettersEnd)
                + c
                + buf.substring(state.lettersEnd);
        state.lettersEnd += 1;
        state.cursor = state.lettersEnd;
        redecodeAndPublishCoalesced();
    }

    /** Confirm a specific stroke ID for the most recently entered digit. */
    public void onStrokeOptionPick(int strokeId) {
        engineRunner.post(() -> {
            if (!strokeInputMode || state.buffer.isEmpty()
                    || strokeId < 0 || strokeId >= 32) return;
            int position = state.buffer.length() - 1;
            while (selectedStrokeIds.size() < state.buffer.length()) selectedStrokeIds.add(-1);
            selectedStrokeIds.set(position, strokeId);
            redecodeAndPublishCoalesced();
        });
    }

    private void handleDigit(char c) {
        if (!isChineseLike() || chineseLayout != ChineseLayout.T9) {
            fireCommitText(String.valueOf(c));
            return;
        }
        if (strokeInputMode) {
            dismissStrokePredictions();
            if (c < '1' || c > '9') return;
            state.buffer = state.buffer + c;
            selectedStrokeIds.add(-1);
            state.cursor = state.buffer.length();
            redecodeAndPublishCoalesced();
            return;
        }
        // Typing beyond a trailing group separator implicitly confirms the
        // first candidate for that completed group, exactly like a manual tap.
        // Resolve a skipped separator decode first (rapid key bursts can defer it).
        if (!state.buffer.isEmpty()
                && state.buffer.charAt(state.buffer.length() - 1) == '\'') {
            flushStaleDecode();
            if (!candidates.isEmpty() && isCandidateBeforeTrailingT9Separator(candidates.get(0))) {
                onHanziCandidatePickInternal(0);
            }
        }
        // Capture the last complete native decode once, before the first
        // appended digit. Rapidly queued digits share this same stable prefix.
        // T9 digit: append to the end of the buffer (after any letters).
        state.buffer = state.buffer + c;
        state.cursor = state.buffer.length();
        redecodeAndPublishCoalesced();
    }

    private void handleSeparator() {
        if (mode == KeyboardMode.ENGLISH) {
            // Punctuation is literal in English mode on both layouts.
            if (englishBuffer.length() > 0) commitEnglishBuffer();
            fireCommitText("'");
            previousCommitEndsWithAsciiWord = false;
            candidates = Collections.emptyList();
            publish();
            return;
        }
        if (!isChineseLike()) {
            fireCommitText("'");
            return;
        }
        // The stroke-mode 1 key is a wildcard digit, never a separator.
        if (strokeInputMode) return;
        // Mirror Linux sime.cc L493: only respond when buffer is non-empty.
        if (state.buffer.isEmpty()) return;
        // Collapse consecutive separators — two '\'' in a row would just
        // grow the decoder net without changing any segmentation.
        if (state.buffer.charAt(state.buffer.length() - 1) == '\'') return;
        // T9: append '\'' to the digit tail as an explicit user-defined
        // word-group boundary. The decoder honors it as a hard segmentation
        // boundary; Java additionally validates each completed group against
        // one native dictionary token before exposing the candidate.
        // QWERTY: insert at lettersEnd (which equals buffer length for
        // pure letter input), keeping the old behavior.
        if (chineseLayout == ChineseLayout.T9) {
            // Keep the separator in the T9 digit tail even when the preceding
            // group was confirmed through a left-panel syllable pick. This lets
            // the normal trailing-separator candidate confirmation handle both
            // input orders identically.
            state.buffer = state.buffer + '\'';
            state.cursor = state.buffer.length();
        } else {
            String buf = state.buffer;
            state.buffer = buf.substring(0, state.lettersEnd)
                    + '\''
                    + buf.substring(state.lettersEnd);
            state.lettersEnd += 1;
            state.cursor = state.lettersEnd;
        }
        redecodeAndPublishCoalesced();
    }

    // ===== Space / Enter =====

    private void handleSpace() {
        if (mode == KeyboardMode.ENGLISH) {
            if (englishBuffer.length() > 0) {
                // Commit the word only; no trailing space is added.
                commitEnglishBuffer();
            } else {
                fireCommitText(" ");
            }
            return;
        }
        if (strokeInputMode) {
            if (strokePredictionMode) onStrokePredictionPickInternal(0);
            else if (state.buffer.isEmpty()) fireCommitText(" ");
            else if (!candidates.isEmpty()) onHanziCandidatePickInternal(0);
            return;
        }
        if (state.buffer.isEmpty()) {
            fireCommitText(" ");
            return;
        }
        if (!candidates.isEmpty()) {
            onHanziCandidatePickInternal(0);
        }
    }

    private void handleEnter() {
        if (translationMode) {
            fireSendEnter();
            return;
        }
        if (strokeInputMode) {
            if (!candidates.isEmpty()) {
                onHanziCandidatePickInternal(0);
            } else {
                resetInput();
                candidates = Collections.emptyList();
                fireSetComposingText("");
                fireSendEnter();
                publish();
            }
            return;
        }
        if (mode == KeyboardMode.ENGLISH) {
            if (englishBuffer.length() > 0) {
                // Confirm the word only; no trailing space is added.
                commitEnglishBuffer();
            } else {
                fireSendEnter();
            }
            return;
        }
        if (state.buffer.isEmpty()) {
            fireSendEnter();
            return;
        }
        // Commit what the user actually sees in the preedit:
        //   already-picked hanzi + the decoded pinyin letters.
        // For T9 input "743663" this commits "shenme" (the displayed
        // letters) instead of the raw digits, but for "94'26" it
        // commits "xi'an" — the user-typed separator is preserved
        // while decoder-inserted separators are dropped.
        String tail;
        if (chineseLayout == ChineseLayout.T9
                && topUnits != null && !topUnits.isEmpty()) {
            tail = mergeUnitsWithRawSeparators(state.remaining(), topUnits);
        } else {
            tail = state.remaining();
        }
        String out = state.committedText() + tail;
        flushPendingContextChoices();
        fireCommitText(out);
        resetAll();
    }

    /**
     * Walk {@code units} (decoder-segmented pinyin, e.g. "shen'me" or
     * "xi'an") in lockstep with {@code raw} (the user's actual buffer
     * — digits + any user-typed separators). Letters from units are
     * always emitted, but a {@code '} from units is kept only when
     * the corresponding position in raw also has a {@code '}. Decoder-
     * inserted separators are dropped.
     */
    private static String mergeUnitsWithRawSeparators(String raw, String units) {
        StringBuilder sb = new StringBuilder(units.length());
        int bi = 0;
        for (int ui = 0; ui < units.length(); ui++) {
            char u = units.charAt(ui);
            if (u == '\'') {
                if (bi < raw.length() && raw.charAt(bi) == '\'') {
                    sb.append('\'');
                    bi++;
                }
            } else {
                sb.append(u);
                if (bi < raw.length() && raw.charAt(bi) != '\'') {
                    bi++;
                }
            }
        }
        return sb.toString();
    }

    // ===== Backspace =====

    private void handleBackspace() {
        if (strokePredictionMode) {
            dismissStrokePredictions();
            fireDeleteBefore(1);
            publish();
            return;
        }
        if (mode == KeyboardMode.ENGLISH) {
            if (englishBuffer.length() > 0) {
                englishBuffer.deleteCharAt(englishBuffer.length() - 1);
                fireSetComposingText(englishBuffer.toString());
                if (englishBuffer.length() > 0) {
                    refreshEnglishCompletions();
                } else {
                    candidates = Collections.emptyList();
                    publish();
                }
            } else {
                fireDeleteBefore(1);
            }
            return;
        }
        if (strokeInputMode) {
            if (state.buffer.isEmpty()) {
                fireDeleteBefore(1);
            } else {
                state.buffer = state.buffer.substring(0, state.buffer.length() - 1);
                if (!selectedStrokeIds.isEmpty()) selectedStrokeIds.remove(selectedStrokeIds.size() - 1);
                state.cursor = state.buffer.length();
                redecodeAndPublishCoalesced();
            }
            return;
        }
        if (state.buffer.isEmpty() && state.selections.isEmpty()) {
            fireDeleteBefore(1);
            return;
        }

        InputAction top = state.undoStack.peek();
        int selectedLength = state.selectedLength();
        boolean hasConfirmedT9SeparatorPrefix = chineseLayout == ChineseLayout.T9
                && selectedLength > 0
                && state.buffer.length() > selectedLength
                && state.buffer.charAt(selectedLength - 1) == '\'';
        if (top != null && top.type == InputAction.Type.HANZI_PICK
                && hasConfirmedT9SeparatorPrefix) {
            // The selected prefix includes a user-typed T9 group separator.
            // Later undecided input belongs to the next group, so edit that
            // tail before allowing undo to reopen the confirmed prefix.
            int len = state.buffer.length();
            state.buffer = state.buffer.substring(0, len - 1);
            if (state.lettersEnd > state.buffer.length()) {
                state.lettersEnd = state.buffer.length();
            }
            if (state.cursor > state.buffer.length()) {
                state.cursor = state.buffer.length();
            }
        } else if (top != null) {
            // An action-level undo is preferred unless later input follows
            // a confirmed, explicitly separated T9 group.
            state.cancel();
            if (top.type == InputAction.Type.HANZI_PICK) {
                rollbackLastCandidateLearning();
                removeLastPendingContextChoice();
                if (!selectionTokenIds.isEmpty()) {
                    selectionTokenIds.remove(selectionTokenIds.size() - 1);
                }
            }
        } else if (!state.buffer.isEmpty()) {
            // No action on the stack — drop the last char of buffer. If
            // it was inside the letter region, shrink lettersEnd.
            int len = state.buffer.length();
            state.buffer = state.buffer.substring(0, len - 1);
            if (state.lettersEnd > state.buffer.length()) {
                state.lettersEnd = state.buffer.length();
            }
            if (state.cursor > state.buffer.length()) {
                state.cursor = state.buffer.length();
            }
        } else if (!state.selections.isEmpty()) {
            // Degenerate fallback: pop a selection.
            state.selections.remove(state.selections.size() - 1);
            rollbackLastCandidateLearning();
            removeLastPendingContextChoice();
            if (!selectionTokenIds.isEmpty()) {
                selectionTokenIds.remove(selectionTokenIds.size() - 1);
            }
        }

        if (state.isEmpty()) {
            resetAll();
        } else {
            redecodeAndPublish();
        }
    }

    // ===== Punctuation =====

    private void handlePunctuation(String text) {
        if (text == null || text.isEmpty()) return;
        dismissStrokePredictions();
        if (mode == KeyboardMode.ENGLISH && englishBuffer.length() > 0) {
            commitEnglishBuffer();
        }
        if (strokeInputMode && !state.buffer.isEmpty()) {
            if (!candidates.isEmpty()) onHanziCandidatePickInternal(0);
            else {
                resetInput();
                candidates = Collections.emptyList();
            }
        } else if (isChineseLike() && !state.buffer.isEmpty()
                && !candidates.isEmpty()) {
            // Commit first candidate before the punctuation so the
            // in-flight composition isn't lost.
            commitFirstCandidateInline();
        }
        state.clearContext();
        contextualContextIds.clear();
        previousCommitEndsWithAsciiWord = false;
        fireCommitText(text);
        if (mode == KeyboardMode.SYMBOL && returnToT9ChineseAfterSymbol) {
            returnToT9ChineseAfterSymbol = false;
            switchModeInternal(KeyboardMode.CHINESE);
        } else {
            publish();
        }
    }

    private void commitFirstCandidateInline() {
        DecodeResult c = candidates.get(0);
        learnSelectedCandidate(c);
        state.select(tradTextOf(c), c.units, c.consumed);
        if (state.fullySelected()) {
            String out = state.committedText();
            learnCompletedSentence(out);
            flushPendingContextChoices();
            queueNativeLearning(state.contextIdsArray(), c.tokenIds);
            fireCommitText(out);
            resetAll();
        } else {
            // Flush the committed portion so the app sees it immediately.
            flushPendingContextChoices();
            fireCommitText(state.committedText());
            // Keep only the remaining raw tail as a fresh state.
            String rem = state.remaining();
            int letterTail = Math.max(0, state.lettersEnd - state.selectedLength());
            state.reset();
            state.buffer = rem;
            state.lettersEnd = letterTail;
            state.cursor = rem.length();
            redecodeAndPublish();
        }
    }

    // ===== Candidate picks =====

    /**
     * Apply a pinyin letter substitution over the current digit region.
     * {@code letters} will replace a leading chunk of digits of length
     * {@code digits.length()} starting at {@link InputState#lettersEnd}.
     */
    public void onPinyinCandidatePick(String digits, String letters, boolean fallback) {
        if (digits == null || letters == null) return;
        engineRunner.post(() -> {
            if (!isChineseLike()) return;
            state.applyLetterPick(digits, letters, fallback);
            redecodeAndPublish();
        });
    }

    public void onPinyinAltPick(int index) {
        engineRunner.post(() -> {
            flushStaleDecode();
            if (index < 0 || index >= pinyinAlts.size()) return;
            if (!isChineseLike()) return;
            PinyinAlt alt = pinyinAlts.get(index);
            while (state.lettersEnd < state.buffer.length()
                    && state.buffer.charAt(state.lettersEnd) == '\'') {
                state.lettersEnd++;
            }
            int start = state.lettersEnd;
            int end = Math.min(start + alt.digitCount, state.buffer.length());
            if (end <= start) return;
            String digits = state.buffer.substring(start, end);
            state.applyManualPinyinPick(digits, alt.letters);
            redecodeAndPublish();
        });
    }

    public void onFallbackLetterPick(char letter) {
        engineRunner.post(() -> {
            if (!isChineseLike()) return;
            while (state.lettersEnd < state.buffer.length()
                    && state.buffer.charAt(state.lettersEnd) == '\'') {
                state.lettersEnd++;
            }
            int start = state.lettersEnd;
            if (start >= state.buffer.length()) return;
            String digits = state.buffer.substring(start, start + 1);
            state.applyLetterPick(digits, String.valueOf(letter), true);
            redecodeAndPublish();
        });
    }

    /**
     * A 250ms press-hold on T9 key 1–9 selects that numbered candidate
     * directly, then enters the character-selection stage.
     */
    private void selectWordToCharCandidate(int candidateIndex) {
        if (mode != KeyboardMode.CHINESE || chineseLayout != ChineseLayout.T9
                || inPunctuationPicker || inWordToCharMode
                || !state.selections.isEmpty() || candidates.isEmpty()
                || candidateIndex < 0 || candidateIndex >= candidates.size()) return;
        DecodeResult candidate = candidates.get(candidateIndex);
        if (candidate == null || candidate.text == null
                || candidate.consumed < state.buffer.length()) return;
        String phrase = tradTextOf(candidate);
        if (phrase == null || phrase.isEmpty()) return;
        int count = phrase.codePointCount(0, phrase.length());
        if (count < 2) return;
        inWordToCharMode = true;
        choosingWordToCharCharacter = true;
        wordToCharPhrase = phrase;
        wordToCharCandidateIndex = candidateIndex;
        publish();
    }

    /** Stage 2: select the 1st–9th Unicode character and commit it alone. */
    private void pickWordCharacter(int index) {
        if (!inWordToCharMode || wordToCharPhrase.isEmpty()) return;
        int count = wordToCharPhrase.codePointCount(0, wordToCharPhrase.length());
        if (index < 0 || index >= count || index >= 9) return;
        int start = wordToCharPhrase.offsetByCodePoints(0, index);
        int end = wordToCharPhrase.offsetByCodePoints(start, 1);
        String selected = wordToCharPhrase.substring(start, end);
        inWordToCharMode = false;
        choosingWordToCharCharacter = false;
        wordToCharPhrase = "";
        wordToCharCandidateIndex = -1;
        resetInput();
        candidates = Collections.emptyList();
        fireCommitText(selected);
        fireSetComposingText("");
        publish();
    }

    /** Whether a candidate consumes exactly up to a final user-typed T9 separator. */
    private boolean isCandidateBeforeTrailingT9Separator(DecodeResult candidate) {
        if (candidate == null || chineseLayout != ChineseLayout.T9
                || state.buffer.isEmpty()) return false;
        int candidateEnd = state.selectedLength() + candidate.consumed;
        return candidateEnd == state.buffer.length() - 1
                && candidateEnd >= 0
                && state.buffer.charAt(candidateEnd) == '\'';
    }

    private void onHanziCandidatePickInternal(int index) {
        if (index < 0 || index >= candidates.size()) return;
        if (strokeInputMode) {
            DecodeResult strokeCandidate = candidates.get(index);
            int[] context = currentLearningContext();
            if (!privateField) queueNativeLearning(context, strokeCandidate.tokenIds);
            state.pushContext(strokeCandidate.tokenIds);
            pushContextualContext(strokeCandidate.tokenIds);
            String text = tradTextOf(strokeCandidate);
            fireCommitText(text);
            resetInput();
            candidates = Collections.emptyList();
            fireSetComposingText("");
            showStrokePredictions();
            return;
        }
        DecodeResult c = candidates.get(index);
        // A candidate tap is provisional until the entire composition is committed.
        // Remember the action boundary so backspace can discard every learning write
        // associated with this selection, without touching earlier confirmed segments.
        candidateLearningCheckpoints.add(pendingLearningActions.size());
        
        if (inPunctuationPicker) {
            fireCommitText(c.text);
            dismissPunctuationPicker(/*publish=*/true);
            return;
        }
        // A manual candidate tap is a positive learning signal. Capture the
        // preceding token context before adding this selection, so the same
        // preference can be recognized when a later sentence reaches it.
        if (!privateField && contextualSelectionMemory != null) {
            // Keep every selected segment so later native token IDs can serve as right
            // context, but only unindexed selections are written to this independent memory.
            pendingContextChoices.add(new PendingContextChoice(
                    c.units, c.text, currentLearningContext(), c.tokenIds));
        }
        learnSelectedCandidate(c);
        // A trailing T9 separator marks an unfinished composition: selecting
        // the candidate confirms this group, but the user is expected to type
        // another group. InputState.select() absorbs that separator into the
        // confirmed prefix, so remember this before applying the selection.
        boolean awaitNextT9Group = isCandidateBeforeTrailingT9Separator(c);
        state.select(tradTextOf(c), c.units, c.consumed);
        selectionTokenIds.add(c.tokenIds);
        if (state.fullySelected() && awaitNextT9Group) {
            // Keep the selected group as composing state. The next digit will
            // be decoded after this fixed prefix instead of committing it.
            redecodeAndPublish();
            return;
        }
        if (state.fullySelected()) {
            String out = state.committedText();
            learnCompletedSentence(out);
            flushPendingContextChoices();
            // Replay selections in order. Each subsequent native learn must see
            // the token IDs selected immediately before it, not the same stale
            // pre-composition context for every segment.
            int[] nativeContext = state.contextIdsArray();
            for (int[] selTokens : selectionTokenIds) {
                queueNativeLearning(nativeContext, selTokens);
                nativeContext = appendContextTail(nativeContext, selTokens,
                        state.maxContextIds);
                state.pushContext(selTokens);
                pushContextualContext(selTokens);
            }
            fireCommitText(out);
            previousCommitEndsWithAsciiWord = endsWithAsciiWord(out);
            resetInput();
            // A completed selection must leave the candidate strip in its idle state.
            // resetInput() clears composition metadata but intentionally does not
            // clear candidates, because some partial-selection paths decode again.
            candidates = Collections.emptyList();
            fireSetComposingText("");
            publish();
        } else {
            redecodeAndPublish();
        }
    }

    /** True when a prediction consists only of punctuation (ignoring whitespace). */
    private static boolean isPunctuationOnly(String text) {
        if (text == null || text.isEmpty()) return false;
        boolean foundPunctuation = false;
        for (int offset = 0; offset < text.length();) {
            int codePoint = text.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (Character.isWhitespace(codePoint)) continue;
            int type = Character.getType(codePoint);
            boolean punctuation = type == Character.CONNECTOR_PUNCTUATION
                    || type == Character.DASH_PUNCTUATION
                    || type == Character.START_PUNCTUATION
                    || type == Character.END_PUNCTUATION
                    || type == Character.INITIAL_QUOTE_PUNCTUATION
                    || type == Character.FINAL_QUOTE_PUNCTUATION
                    || type == Character.OTHER_PUNCTUATION;
            if (!punctuation) return false;
            foundPunctuation = true;
        }
        return foundPunctuation;
    }

    /** Display the official native LM's next-token predictions after a stroke selection. */
    private void showStrokePredictions() {
        int[] context = currentLearningContext();
        DecodeResult[] predicted = decoder.nextTokens(context, 18);
        candidates = new ArrayList<>();
        if (predicted != null) {
            for (DecodeResult candidate : predicted) {
                if (candidate != null && !isPunctuationOnly(candidate.text)) {
                    candidates.add(candidate);
                }
            }
        }
        engineCandidates = new ArrayList<>(candidates);
        pinyinAlts = Collections.emptyList();
        topUnits = "";
        strokePredictionMode = !candidates.isEmpty();
        publish();
    }

    /** Commit one association and continue predicting from its token context. */
    private void onStrokePredictionPickInternal(int index) {
        if (!strokePredictionMode || index < 0 || index >= candidates.size()) return;
        DecodeResult candidate = candidates.get(index);
        int[] context = currentLearningContext();
        if (!privateField) queueNativeLearning(context, candidate.tokenIds);
        state.pushContext(candidate.tokenIds);
        pushContextualContext(candidate.tokenIds);
        fireCommitText(tradTextOf(candidate));
        showStrokePredictions();
    }

    /** Leave association mode without changing the committed LM context. */
    private void dismissStrokePredictions() {
        if (!strokePredictionMode) return;
        strokePredictionMode = false;
        candidates = Collections.emptyList();
        engineCandidates = Collections.emptyList();
        pinyinAlts = Collections.emptyList();
        topUnits = "";
    }

    /**
     * Commit an English completion exactly as returned by the prefix lookup.
     */
    private void commitEnglishCompletionText(String text) {
        fireCommitText(text);
        previousCommitEndsWithAsciiWord = endsWithAsciiWord(text);
    }

    private void onEnglishCompletionPickInternal(int index) {
        if (index < 0 || index >= candidates.size()) return;
        DecodeResult c = candidates.get(index);
        state.pushContext(c.tokenIds);
        pushContextualContext(c.tokenIds);
        englishBuffer.setLength(0);
        // English completion is for English buffer — trad doesn't apply
        // (English text doesn't get converted), but call through anyway
        // for consistency.
        commitEnglishCompletionText(tradTextOf(c));
        fireSetComposingText("");
    }

    // ===== Mode switching =====

    public void switchMode(KeyboardMode next) {
        engineRunner.post(() -> switchModeInternal(next));
    }

    private void switchModeInternal(KeyboardMode next) {
        if (next == mode) return;
        dismissStrokePredictions();
        // Only remember "real" input modes as previousMode, so TO_BACK from
        // NUMBER/SYMBOL/EMOJI/SETTINGS/CLIPBOARD returns to CHINESE or ENGLISH.
        if (mode != KeyboardMode.NUMBER
                && mode != KeyboardMode.SYMBOL
                && mode != KeyboardMode.SETTINGS
                && mode != KeyboardMode.CLIPBOARD
                && mode != KeyboardMode.TEXT_EDIT
                && mode != KeyboardMode.EMOJI) {
            this.previousMode = mode;
        }
        // Flush English buffer when leaving ENGLISH mode.
        if (mode == KeyboardMode.ENGLISH && englishBuffer.length() > 0) {
            commitEnglishBuffer();
        }
        this.mode = next;
        // Do not touch InputState — resuming CHINESE should continue the
        // in-flight input. ENGLISH / NUMBER / SYMBOL / SETTINGS don't run
        // the decoder.
        if (next == KeyboardMode.CHINESE) {
            redecodeAndPublish();
        } else {
            // Clear candidate list so the bar shows idle state.
            candidates = Collections.emptyList();
            topUnits = "";
            publish();
        }
    }

    public void switchChineseLayout(ChineseLayout layout) {
        engineRunner.post(() -> {
            if (layout == chineseLayout) return;
            this.chineseLayout = layout;
            clearDecodeCache();
            if (isChineseLike()) redecodeAndPublish();
        });
    }

    private void handleToggleStrokeInput() {
        if (mode != KeyboardMode.CHINESE || chineseLayout != ChineseLayout.T9) return;
        dismissStrokePredictions();

        // Finish pending pinyin input before changing the meaning of keys 2–9.
        if (!strokeInputMode && !state.buffer.isEmpty()) {
            String committed = state.committedText();
            String tail;
            if (!candidates.isEmpty()) {
                tail = tradTextOf(candidates.get(0));
            } else if (topUnits != null && !topUnits.isEmpty()) {
                tail = mergeUnitsWithRawSeparators(state.remaining(), topUnits);
            } else {
                tail = state.remaining();
            }
            flushPendingContextChoices();
            fireCommitText(committed + tail);
            resetInput();
        } else if (strokeInputMode && !state.buffer.isEmpty()) {
            resetInput();
        }

        strokeInputMode = !strokeInputMode;
        clearDecodeCache();
        if (strokeInputMode) {
            candidates = Collections.emptyList();
            engineCandidates = Collections.emptyList();
            pinyinAlts = Collections.emptyList();
            topUnits = "";
            publish();
        } else {
            redecodeAndPublish();
        }
    }

    private void handleToggleLang() {
        KeyboardMode target = (mode == KeyboardMode.ENGLISH)
                ? KeyboardMode.CHINESE
                : KeyboardMode.ENGLISH;
        if (strokeInputMode && isChineseLike() && !state.buffer.isEmpty()) {
            if (!candidates.isEmpty()) {
                onHanziCandidatePickInternal(0);
            } else {
                resetInput();
                candidates = Collections.emptyList();
                fireSetComposingText("");
                publish();
            }
        }
        // Flush any in-flight composition when leaving CHINESE.
        if (isChineseLike() && !state.buffer.isEmpty()) {
            String committed = state.committedText();
            String tail;
            if (!candidates.isEmpty()) {
                // Commit first candidate's hanzi instead of raw digits/letters.
                tail = tradTextOf(candidates.get(0));
            } else if (chineseLayout == ChineseLayout.T9
                    && topUnits != null && !topUnits.isEmpty()) {
                tail = mergeUnitsWithRawSeparators(state.remaining(), topUnits);
            } else {
                tail = state.remaining();
            }
            flushPendingContextChoices();
            fireCommitText(committed + tail);
            resetInput();
        }
        // Flush English buffer when leaving ENGLISH.
        if (mode == KeyboardMode.ENGLISH && englishBuffer.length() > 0) {
            commitEnglishBuffer();
        }
        switchModeInternal(target);
    }

    // ===== Decoding =====

    private void redecodeAndPublish() {
        if (strokeInputMode) {
            decodeStrokeAndPublish();
            return;
        }
        decode();
        publish();
    }

    /** Query the independent stroke index without entering pinyin/T9 decoding. */
    private void decodeStrokeAndPublish() {
        if (!strokeInputMode || state.buffer.isEmpty()) {
            candidates = Collections.emptyList();
            engineCandidates = Collections.emptyList();
            topUnits = "";
            pinyinAlts = Collections.emptyList();
            publish();
            return;
        }
        state.cursor = state.buffer.length();
        // A lone wildcard can match only non-basic strokes. Wait for a following
        // key so the broadest lookup is not performed on the first tap.
        int[] selectedIds = selectedIdsArray(state.buffer.length());
        if (state.buffer.length() == 1 && state.buffer.charAt(0) == '1'
                && selectedIds[0] < 0) {
            candidates = Collections.emptyList();
            engineCandidates = Collections.emptyList();
            topUnits = "";
            pinyinAlts = Collections.emptyList();
            publish();
            return;
        }
        DecodeResult[] decoded = decoder.decodeStrokeCandidates(
                state.buffer, selectedIdsArray(state.buffer.length()), currentLearningContext());
        candidates = decoded == null
                ? new ArrayList<>() : new ArrayList<>(Arrays.asList(decoded));
        engineCandidates = new ArrayList<>(candidates);
        topUnits = "";
        pinyinAlts = Collections.emptyList();
        publish();
    }

    private int[] selectedIdsArray(int length) {
        int[] ids = new int[length];
        java.util.Arrays.fill(ids, -1);
        for (int i = 0; i < Math.min(length, selectedStrokeIds.size()); i++) ids[i] = selectedStrokeIds.get(i);
        return ids;
    }

    /** Build a key from every mutable input/context field used by decode(). */
    private String decodeCacheKey() {
        StringBuilder key = new StringBuilder(96);
        key.append(chineseLayout.ordinal()).append('|')
                .append(privateField ? '1' : '0')
                .append(traditionalEnabled ? '1' : '0').append('|')
                .append("fuzzy:").append(fuzzyPinyinCacheKey()).append('|')
                .append(state.lettersEnd).append('|')
                .append(state.selectedLength()).append('|')
                .append(state.buffer.length()).append(':').append(state.buffer);
        for (InputState.Selection selection : state.selections) {
            appendCachePart(key, selection.text);
            appendCachePart(key, selection.pinyin);
            key.append(selection.consumed).append(';');
        }
        key.append('|');
        for (Integer id : state.contextIds) key.append(id).append(',');
        key.append('|');
        for (int[] ids : selectionTokenIds) {
            if (ids == null) { key.append("null;"); continue; }
            for (int id : ids) key.append(id).append(',');
            key.append(';');
        }
        // Identical visible buffers can arise from an ordinary pinyin pick or
        // an explicit left-panel confirmation; their candidate priority differs.
        for (InputAction action : state.undoStack) {
            if (action.type != InputAction.Type.MANUAL_PINYIN_PICK) continue;
            key.append("manual:").append(action.start).append(':');
            appendCachePart(key, action.pickedLetters);
        }
        return key.toString();
    }

    private static void appendCachePart(StringBuilder key, String value) {
        String safe = value == null ? "" : value;
        key.append(safe.length()).append(':').append(safe).append(';');
    }

    /**
     * Maps a count of real T9 digits to the corresponding span in the raw
     * buffer, including separators before later digits but excluding a
     * separator immediately after the final consumed digit. InputState.select
     * absorbs that trailing group boundary when the candidate is selected.
     */
    private static int t9RawDigitSpan(String rawDigits, int digitCount) {
        if (digitCount <= 0) return 0;
        int seen = 0;
        for (int i = 0; i < rawDigits.length(); i++) {
            if (rawDigits.charAt(i) == '\'') continue;
            if (++seen == digitCount) return i + 1;
        }
        return -1;
    }

    /** Synchronous decode on engine thread. */
    /** Skip five consecutive eligible T9 probes after a probe round finds no result. */
    private int t9ProbeSkipRemaining;

    /** Upper bounds for the first-syllable probe: each probe is a full native decode. */
    private static final int MAX_FIRST_SYLLABLE_PROBES = 4;
    private static final long PROBE_BUDGET_MS = 60L;

    private void decode() {
        if (!isChineseLike() || state.buffer.isEmpty()) {
            candidates = Collections.emptyList();
            engineCandidates = Collections.emptyList();
            pinyinAlts = Collections.emptyList();
            topUnits = "";
            return;
        }

        String cacheKey = decodeCacheKey();
        DecodedSnapshot cached = decodeCache.get(cacheKey);
        if (cached != null) {
            candidates = cached.candidates;
            engineCandidates = cached.engineCandidates;
            pinyinAlts = cached.pinyinAlts;
            topUnits = cached.topUnits;
            return;
        }

        int sel = state.selectedLength();
        int len = state.buffer.length();
        int letterStart = Math.min(sel, state.lettersEnd);
        int letterEnd = state.lettersEnd;
        String bufferLetters = (letterEnd > letterStart)
                ? state.buffer.substring(letterStart, letterEnd)
                : "";
        int digitStart = Math.max(sel, state.lettersEnd);
        String digits = (digitStart < len)
                ? state.buffer.substring(digitStart, len)
                : "";
        // Share one native segmentation result between the speculative fallback probe
        // and the visible pinyin-alternative strip. Calling JNI twice for the same
        // unchanged digit buffer added avoidable work to every T9 keystroke.
        String decodeDigits = chineseLayout == ChineseLayout.T9
                ? digits.replace("'", "") : digits;
        // The left strip offers syllables only from the first unfinished group.
        // Skip a boundary immediately after a manually fixed pinyin prefix, but
        // never let a T9 syllable alternative cross a user-inserted group edge.
        int altStart = 0;
        while (altStart < digits.length() && digits.charAt(altStart) == '\'') altStart++;
        int altEnd = digits.indexOf('\'', altStart);
        if (altEnd < 0) altEnd = digits.length();
        String altDigits = digits.substring(altStart, altEnd);
        String[] t9SyllableAlternatives =
                chineseLayout == ChineseLayout.T9 && !altDigits.isEmpty()
                        ? decoder.t9PinyinSyllables(altDigits, MAX_PINYIN_ALTS)
                        : new String[0];
        String start = bufferLetters;
        int startStripped = 0;
        while (start.startsWith("'")) {
            start = start.substring(1);
            startStripped++;
        }

        DecodeResult[] raw;
        if (chineseLayout == ChineseLayout.T9 && !decodeDigits.isEmpty()) {
            // The 1-key apostrophe is a Java-side word-group constraint, not
            // a native decoder syllable boundary. Decode the same uninterrupted
            // digit stream as ordinary T9 input, then validate group edges below.
            raw = decoder.decodeNumSentence(start, decodeDigits, EXTRA_SENTENCES);
        } else if (!start.isEmpty()) {
            raw = decoder.decodeSentence(start, EXTRA_SENTENCES);
        } else {
            raw = new DecodeResult[0];
        }

        // Separate experimental additions before any kernel-side learning or
        // ranking. The original raw list must continue through the legacy path.
        List<DecodeResult> experimentalRaw = new ArrayList<>();
        if (raw != null && raw.length > 0) {
            List<DecodeResult> baselineRaw = new ArrayList<>(raw.length);
            boolean allowLongT9Extras = chineseLayout == ChineseLayout.T9
                    && start.isEmpty() && digits.indexOf('\'') < 0;
            for (DecodeResult result : raw) {
                if (result == null) continue;
                if (result.experimentalExtra) {
                    if (allowLongT9Extras) experimentalRaw.add(result);
                } else {
                    baselineRaw.add(result);
                }
            }
            raw = baselineRaw.toArray(new DecodeResult[0]);
        }

        List<DecodeResult> learnedCandidates = new ArrayList<>();
        java.util.IdentityHashMap<DecodeResult, LearnedSentenceStore.Entry>
                exactLearnedByCandidate = new java.util.IdentityHashMap<>();
        // [PD-V15] words learned earlier, matched only at the start of longer input
        List<DecodeResult> learnedPrefixCandidates = new ArrayList<>();
        List<DecodeResult> manualCandidates = new ArrayList<>();
        List<DecodeResult> decoded = new ArrayList<>(raw.length);
        List<DecodeResult> additionalCandidates = new ArrayList<>();
        // Keep user-memory de-duplication separate from native results. Memory candidates
        // must not reserve a key before the decoder has had a chance to return its candidate.
        java.util.HashSet<String> seenKeys = new java.util.HashSet<>();
        java.util.HashSet<String> memoryKeys = new java.util.HashSet<>();

        String typedLetters = state.buffer.substring(
                Math.min(sel, state.lettersEnd), state.lettersEnd).replace("'", "");
        String typedDigits = state.buffer.substring(
                Math.max(sel, state.lettersEnd)).replace("'", "");
        String typedCode = chineseLayout == ChineseLayout.T9
                ? encodeT9(typedLetters) + typedDigits
                : typedLetters + typedDigits;
        int consumedInput = state.buffer.length() - sel;

        // Resolve exact learned matches once. They are already valid full-input candidates,
        // so speculative first-syllable decoding cannot add useful recall for this code.
        // Reusing this snapshot also avoids copying/scanning the complete learning store twice
        // on every T9 keystroke.
        List<LearnedSentenceStore.Entry> exactLearnedEntries = Collections.emptyList();
        if (!typedCode.isEmpty() && !privateField && learnedSentenceStore != null) {
            exactLearnedEntries = learnedSentenceStore.find(
                    learnedLayoutId(), typedCode.toLowerCase(java.util.Locale.ROOT));
        }

        // A complete exact learned match also restores the normal probe cadence.
        if (!exactLearnedEntries.isEmpty()) t9ProbeSkipRemaining = 0;

        // If neither the native decode nor an exact learned entry covers the whole input,
        // probe legal first-syllable alternatives. Exact learned matches are already appended
        // below, so probing them again only repeats expensive native decodes.
        if (chineseLayout == ChineseLayout.T9 && start.isEmpty() && !digits.isEmpty()
                && digits.indexOf('\'') < 0
                && !privateField && learnedSentenceStore != null
                && exactLearnedEntries.isEmpty() && learnedSentenceStore.hasEntries()) {
            raw = probeT9FirstSyllableAlternatives(
                    digits, consumedInput, raw, t9SyllableAlternatives);
        }


        // Previously confirmed sentences are collected as fallback candidates. They are
        // appended after native decoder results below, never allowed to reserve native keys.
        if (!typedCode.isEmpty() && !privateField && learnedSentenceStore != null) {
            String layoutId = learnedLayoutId();
            for (LearnedSentenceStore.Entry entry : exactLearnedEntries) {
                if (tuning != null && tuning.isBlocked(entry.text)) continue;
                // A trailing T9 separator belongs to the next group boundary,
                // not to this learned candidate's consumed span. InputState.select()
                // will absorb it when the user confirms the remembered word.
                int learnedConsumed = consumedInput;
                if (chineseLayout == ChineseLayout.T9 && learnedConsumed > 0
                        && state.buffer.charAt(state.buffer.length() - 1) == '\'') {
                    learnedConsumed--;
                }
                DecodeResult learned = new DecodeResult(
                        entry.text, entry.pinyin, learnedConsumed);
                String key = candidateKey(learned);
                if (memoryKeys.add(key)) {
                    learnedCandidates.add(learned);
                    exactLearnedByCandidate.put(learned, entry);
                }
            }
            // [PD-V12] Words/phrases the user has confirmed once are offered again at
            // the start of longer input (e.g. 屐齿 trained on "54244" inside a long sentence).
            // Only entries whose reading agrees with syllables already fixed are used.
            for (LearnedSentenceStore.Entry entry : learnedSentenceStore.findPrefixes(
                    layoutId, typedCode.toLowerCase(), 1, 3)) {
                if (tuning != null && tuning.isBlocked(entry.text)) continue;
                // [PD-V30] a single remembered character (e.g. a trained "字") must not jump in
                // behind the best sentence of every input that merely starts with its keys
                if (entry.text.codePointCount(0, entry.text.length()) < 2) continue;
                String entryLetters = entry.pinyin.replace("'", "");
                boolean agrees = true;
                for (int i = 0, n = Math.min(typedLetters.length(), entryLetters.length());
                        i < n; i++) {
                    if (Character.toLowerCase(typedLetters.charAt(i)) != entryLetters.charAt(i)) {
                        agrees = false;
                        break;
                    }
                }
                if (!agrees) continue;
                int consumed = consumedForLetters(entry.code.length());
                if (consumed <= 0 || consumed >= consumedInput) continue;
                DecodeResult learned = new DecodeResult(entry.text, entry.pinyin, consumed);
                if (memoryKeys.add(candidateKey(learned))) learnedPrefixCandidates.add(learned); // [PD-V15]
            }
        }

        DecodeResult[] rawForPinyinAlts = raw;
        DecodeResult[] candidateRaw = raw;

        // Preserve native results and split manually confirmed syllables from ordinary LM results.
        DecodeResult lmFirst = null;
        for (DecodeResult r : candidateRaw) {
            String text = r.text != null ? r.text : "";
            if (text.isEmpty() || (tuning != null && tuning.isBlocked(text))) continue;
            int consumed = r.consumed + startStripped;
            if (chineseLayout == ChineseLayout.T9 && !digits.isEmpty()) {
                // Native T9 consumption counts digit characters, while the
                // editable buffer also contains Java-side group separators.
                // Map the consumed digit prefix back to its real buffer span.
                int consumedDigits = Math.max(0, r.consumed - start.length());
                int rawDigitSpan = t9RawDigitSpan(digits, consumedDigits);
                if (rawDigitSpan < 0) continue;
                consumed += rawDigitSpan - consumedDigits;
            }
            if (consumed <= 0) continue;
            DecodeResult candidate = new DecodeResult(text,
                    r.units != null ? r.units : "", consumed, r.tokenIds,
                    r.score, r.fuzzyMatchCount, r.fuzzyPenalty);
            String key = candidateKey(candidate);
            if (!seenKeys.add(key)) continue;
            if (lmFirst == null) lmFirst = candidate;
            if (matchesManualPinyinPicks(candidate.units)) manualCandidates.add(candidate);
            else decoded.add(candidate);
        }

        // Convert the isolated long-T9 additions using the same input-span mapping.
        // They are kept out of the legacy candidate lists so later memories cannot
        // reorder or replace any baseline candidate.
        for (DecodeResult r : experimentalRaw) {
            if (r.text == null || r.text.isEmpty()) {
                continue;
            }
            if (tuning != null && tuning.isBlocked(r.text)) {
                continue;
            }
            int consumed = r.consumed + startStripped;
            if (chineseLayout == ChineseLayout.T9 && !digits.isEmpty()) {
                int consumedDigits = Math.max(0, r.consumed - start.length());
                int rawDigitSpan = t9RawDigitSpan(digits, consumedDigits);
                if (rawDigitSpan < 0) {
                    continue;
                }
                consumed += rawDigitSpan - consumedDigits;
            }
            if (consumed < consumedInput) {
                continue;
            }
            additionalCandidates.add(new DecodeResult(r.text,
                    r.units != null ? r.units : "", consumed, r.tokenIds,
                    r.score, r.fuzzyMatchCount, r.fuzzyPenalty));
        }

        // Replace a learned word inside a complete native sentence when its reading
        // occupies an exact contiguous syllable span. A bare interior word cannot be
        // returned as a candidate for the whole buffer: selecting it would consume the
        // preceding input and commit text at the wrong position. Instead, retain the
        // decoder's surrounding text and replace only the learned span.
        List<DecodeResult> learnedInteriorCandidates = new ArrayList<>();
        if (chineseLayout == ChineseLayout.T9 && !privateField
                && learnedSentenceStore != null && candidateRaw != null && !typedCode.isEmpty()) {
            addLearnedInteriorWordCandidates(candidateRaw, typedCode, consumedInput,
                    learnedInteriorCandidates, memoryKeys);
        }


        // Contextual selection memory is reserved for candidates without a native word ID.
        // Existing memory records learned before this rule therefore cannot keep boosting
        // ordinary native words. Re-rank only the unindexed slots, preserving the engine's
        // relative order and positions for indexed candidates.
        if (!privateField && contextualSelectionMemory != null && !decoded.isEmpty()) {
            List<DecodeResult> unindexed = new ArrayList<>();
            for (DecodeResult r : decoded) {
                if (r.tokenIds == null || r.tokenIds.length == 0) unindexed.add(r);
            }
            if (!unindexed.isEmpty()) {
                List<DecodeResult> ranked = contextualSelectionMemory.apply(
                        unindexed, currentLearningContext());
                int next = 0;
                List<DecodeResult> merged = new ArrayList<>(decoded.size());
                for (DecodeResult r : decoded) {
                    if (r.tokenIds == null || r.tokenIds.length == 0) {
                        if (next < ranked.size()) merged.add(ranked.get(next++));
                    } else {
                        merged.add(r);
                    }
                }
                while (next < ranked.size()) merged.add(ranked.get(next++));
                decoded = merged;
            }
        }

        // Apply contextual selection memory to the isolated additions only.
        // This preserves the legacy decoded list's exact ordering and positions.
        if (!privateField && contextualSelectionMemory != null
                && !additionalCandidates.isEmpty()) {
            List<DecodeResult> unindexed = new ArrayList<>();
            for (DecodeResult r : additionalCandidates) {
                if (r.tokenIds == null || r.tokenIds.length == 0) unindexed.add(r);
            }
            if (!unindexed.isEmpty()) {
                List<DecodeResult> ranked = contextualSelectionMemory.apply(
                        unindexed, currentLearningContext());
                int next = 0;
                List<DecodeResult> merged = new ArrayList<>(additionalCandidates.size());
                for (DecodeResult r : additionalCandidates) {
                    if (r.tokenIds == null || r.tokenIds.length == 0) {
                        if (next < ranked.size()) merged.add(ranked.get(next++));
                    } else {
                        merged.add(r);
                    }
                }
                while (next < ranked.size()) merged.add(ranked.get(next++));
                additionalCandidates = merged;
            }
        }

        List<DecodeResult> out = new ArrayList<>(learnedCandidates.size()
                + manualCandidates.size() + decoded.size());
        if (lmFirst != null && hasPendingManualPicks() && manualCandidates.contains(lmFirst)) {
            // Preserve the language model's first result when it satisfies an explicit
            // syllable pick; other manually confirmed candidates follow it.
            out.add(lmFirst);
            for (DecodeResult r : manualCandidates) if (r != lmFirst) out.add(r);
        } else {
            out.addAll(manualCandidates);
            // Exact learned multi-character matches are promoted to the first slot
            // after candidate filtering; single-character memories remain fallbacks here.
            for (DecodeResult learned : learnedCandidates) {
                if (learned.text != null
                        && learned.text.codePointCount(0, learned.text.length()) >= 2
                        && seenKeys.add(candidateKey(learned))) {
                    out.add(learned);
                }
            }
            if (lmFirst != null && decoded.contains(lmFirst)) out.add(lmFirst);
        }
        // Single-character learned entries remain fallback candidates after the native result.
        for (DecodeResult learned : learnedCandidates) {
            if ((learned.text == null
                    || learned.text.codePointCount(0, learned.text.length()) < 2)
                    && seenKeys.add(candidateKey(learned))) {
                out.add(learned);
            }
        }
        // Learned interior compositions are generated from native sentence paths.
        // Do not append one when the native decoder already returned the same
        // visible text for the same consumed span; that duplicate would occupy a
        // candidate slot and could push a distinct result beyond the strip limit.
        for (DecodeResult learned : learnedInteriorCandidates) {
            if (seenKeys.add(candidateKey(learned))) out.add(learned);
        }
        // The native winner was emitted above; preserve the relative order of every
        // remaining decoder result exactly as returned by the language model.
        for (DecodeResult r : decoded) if (r != lmFirst) out.add(r);

        // Place leading parts and learned-prefix fallbacks immediately after the best
        // whole-input native result. If the engine has no whole-input result, keep these
        // fallbacks after its ordinary candidates rather than promoting them to the top.
        {
            int pos = -1;
            DecodeResult anchor = null;
            for (int i = 0; i < out.size(); i++) {
                DecodeResult candidate = out.get(i);
                if ((decoded.contains(candidate) || manualCandidates.contains(candidate))
                        && candidate.consumed >= consumedInput) {
                    pos = i + 1;
                    anchor = candidate;
                    break;
                }
            }
            List<DecodeResult> after = new ArrayList<>(sentenceLeadingParts(
                    anchor, consumedInput, seenKeys));
            for (DecodeResult learned : learnedPrefixCandidates) {
                if (!seenKeys.contains(candidateKey(learned))) {
                    after.add(learned);
                    seenKeys.add(candidateKey(learned));
                }
            }
            if (!after.isEmpty()) {
                if (pos < 0) pos = out.size();
                out.addAll(Math.min(pos, out.size()), after);
            }
        }

        // [PD-V10] The first undecided syllable was tapped in the left panel: it is as
        // certain as full-keyboard input. Offer every character of that syllable and
        // matching native dictionary words, but nothing else; the
        // engine's guesses wait until the user has chosen. Candidate expansion for following
        // syllables resumes after this one is picked.
        if (chineseLayout == ChineseLayout.T9 && !start.isEmpty()) {
            List<DecodeResult> syllableOnly = tappedSyllableCandidates(start, startStripped,
                    raw, consumedInput, exactLearnedEntries);
            if (syllableOnly != null) {
                // A manually confirmed first syllable narrows ordinary decoder results to
                // that syllable's characters. Do not discard Java-learned multi-syllable
                // words that match the complete typed code: they are valid continuations
                // (e.g. learned "ji'chi" while the user has tapped only "ji").
                java.util.HashSet<String> syllableKeys = new java.util.HashSet<>();
                for (DecodeResult candidate : syllableOnly) {
                    syllableKeys.add(candidateKey(candidate));
                }
                for (DecodeResult learned : learnedCandidates) {
                    if (matchesManualPinyinPicks(learned.units)
                            && syllableKeys.add(candidateKey(learned))) {
                        syllableOnly.add(learned);
                    }
                }
                for (DecodeResult learned : learnedPrefixCandidates) {
                    if (matchesManualPinyinPicks(learned.units)
                            && syllableKeys.add(candidateKey(learned))) {
                        syllableOnly.add(learned);
                    }
                }
                out = syllableOnly;
            }
        }
        // Apply the explicit 1-key group constraint to every source, including
        // learned candidates, not only native LM results.
        if (chineseLayout == ChineseLayout.T9 && start.isEmpty()
                && digits.indexOf('\'') >= 0 && !out.isEmpty()) {
            List<DecodeResult> grouped = new ArrayList<>(out.size());
            for (DecodeResult candidate : out) {
                if (matchesManualT9Groups(candidate, digits)) grouped.add(candidate);
            }
            out = grouped;
        }

        // [PD-V5] Direct T9 selection history adjusts ordinary candidate ordering.
        if (!privateField && chineseLayout == ChineseLayout.T9
                && repeatedCandidateMemory != null && !typedCode.isEmpty() && !out.isEmpty()) {
            repeatedCandidateMemory.applyPromotions(typedCode, out);
        }

        // Apply persisted T9 promotions to the additions separately. Their
        // ordering may change within the appended group, never against baseline items.
        if (!privateField && chineseLayout == ChineseLayout.T9
                && repeatedCandidateMemory != null && !typedCode.isEmpty()
                && !additionalCandidates.isEmpty()) {
            repeatedCandidateMemory.applyPromotions(typedCode, additionalCandidates);
        }

        // A single explicit confirmation is enough to pin a learned multi-character
        // exact-input match. This pin has no time limit; it is displaced only when a
        // later selection for the same complete input lowers its learned frequency.
        // Prefix/interior memories are deliberately excluded from this exact-match pin.
        if (!privateField && learnedSentenceStore != null && !learnedCandidates.isEmpty()) {
            List<DecodeResult> pinned = new ArrayList<>();
            for (DecodeResult learned : learnedCandidates) {
                if (learned.text == null
                        || learned.text.codePointCount(0, learned.text.length()) < 2) continue;
                String key = candidateKey(learned);
                boolean survivedInputFilters = false;
                for (int i = out.size() - 1; i >= 0; i--) {
                    if (candidateKey(out.get(i)).equals(key)) {
                        out.remove(i);
                        survivedInputFilters = true;
                    }
                }
                if (survivedInputFilters) pinned.add(learned);
            }
            if (!pinned.isEmpty()) out.addAll(0, pinned);
        }

        // Apply user-defined ordering once, to the final candidate set, after all
        // automatic learning and filtering. Manual rules therefore remain authoritative.
        if (tuning != null) out = new ArrayList<>(tuning.apply(out));
        // Keep the original primary-candidate boundary: experimental additions
        // remain appended and must not become the source of topUnits.
        List<DecodeResult> primaryCandidates = new ArrayList<>(out);

        // Run the final user ordering rules on additions as their own group, then
        // append them. A rule targeting an addition cannot displace the legacy
        // first candidate or alter the order of any legacy short-word candidate.
        if (!additionalCandidates.isEmpty()) {
            if (tuning != null) {
                additionalCandidates = new ArrayList<>(tuning.apply(additionalCandidates));
            }
            java.util.HashSet<String> finalKeys = new java.util.HashSet<>();
            for (DecodeResult r : out) finalKeys.add(candidateKey(r));
            for (DecodeResult r : additionalCandidates) {
                if (finalKeys.add(candidateKey(r))) out.add(r);
            }
        }

        // The candidate list is now fully filtered, ordered, and includes the
        // overflow candidates available through the expanded candidate panel.
        // Only candidates from this final list that were not injected by Java
        // sentence memory count as decoder-generated choices.
        java.util.Set<DecodeResult> memorySources =
                java.util.Collections.newSetFromMap(
                        new java.util.IdentityHashMap<DecodeResult, Boolean>());
        memorySources.addAll(learnedCandidates);
        memorySources.addAll(learnedPrefixCandidates);
        memorySources.addAll(learnedInteriorCandidates);
        List<DecodeResult> visibleEngineCandidates = new ArrayList<>();
        for (DecodeResult candidate : out) {
            if (!memorySources.contains(candidate)) visibleEngineCandidates.add(candidate);
        }

        // Older versions stored every explicitly selected word. Remove an exact
        // memory entry once the final candidate list proves that the decoder can
        // already offer the same complete text for the complete input. The native
        // candidate keeps its own consumption span; no separator accounting changes.
        if (!privateField && learnedSentenceStore != null
                && !exactLearnedByCandidate.isEmpty()) {
            List<LearnedSentenceStore.Entry> redundantEntries = new ArrayList<>();
            for (Map.Entry<DecodeResult, LearnedSentenceStore.Entry> item
                    : exactLearnedByCandidate.entrySet()) {
                DecodeResult learned = item.getKey();
                LearnedSentenceStore.Entry entry = item.getValue();
                boolean generated = false;
                for (DecodeResult visible : visibleEngineCandidates) {
                    if (entry.text.equals(tradTextOf(visible))
                            && candidateCoversInput(visible, consumedInput,
                                    state.buffer.substring(sel))) {
                        generated = true;
                        break;
                    }
                }
                if (generated) {
                    for (int i = out.size() - 1; i >= 0; i--) {
                        if (out.get(i) == learned) out.remove(i);
                    }
                    redundantEntries.add(entry);
                }
            }
            if (!redundantEntries.isEmpty()) {
                com.shiyu.sime.ime.engine.LearningFileIO.runWithDeferredWrites(
                        () -> learnedSentenceStore.removeEntries(redundantEntries));
                // Other cached buffers may still contain these now-obsolete memory
                // candidates. Keep only the snapshot being built for this decode.
                decodeCache.clear();
            }
        }

        engineCandidates = visibleEngineCandidates;
        candidates = out;
        DecodeResult topCandidate = null;
        for (DecodeResult primary : primaryCandidates) {
            for (DecodeResult remaining : out) {
                if (remaining == primary) {
                    topCandidate = primary;
                    break;
                }
            }
            if (topCandidate != null) break;
        }

        String topU = topCandidate != null ? topCandidate.units : "";
        if (!topU.isEmpty()) {
            int rawLen = PinyinUtil.countRealChars(bufferLetters) + PinyinUtil.countRealChars(digits);
            topU = clipUnitsToLetterCount(topU, rawLen);
            if (chineseLayout == ChineseLayout.T9 && !digits.isEmpty()) {
                topU = extendUnitsForUncoveredDigits(topU, digits, rawLen);
            }
        }
        topUnits = topU;

        if (chineseLayout == ChineseLayout.T9 && !digits.isEmpty()) {
            pinyinAlts = computePinyinAltsFromRaw(
                    rawForPinyinAlts, countSyllables(start), altDigits.length(), altDigits,
                    t9SyllableAlternatives);
        } else {
            pinyinAlts = Collections.emptyList();
        }
        decodeCache.put(cacheKey,
                new DecodedSnapshot(candidates, engineCandidates, pinyinAlts, topUnits));
    }

    /**
     * Probe legal first-syllable alternatives when the undecided T9 buffer has no complete
     * native decode. A successful result must spell the entire original digit sequence;
     * it is then normalized to the exact current buffer length for safe selection.
     */
    private DecodeResult[] probeT9FirstSyllableAlternatives(String digits, int consumedInput,
            DecodeResult[] existing, String[] alternatives) {
        if (digits == null || digits.isEmpty()) return existing;
        boolean hasComplete = false;
        if (existing != null) {
            for (DecodeResult r : existing) {
                if (r != null && r.text != null && !r.text.isEmpty()
                        && r.consumed >= consumedInput) {
                    hasComplete = true;
                    break;
                }
            }
        }
        if (hasComplete) {
            t9ProbeSkipRemaining = 0;
            return existing;
        }

        if (alternatives == null || alternatives.length == 0) return existing;
        if (t9ProbeSkipRemaining > 0) {
            t9ProbeSkipRemaining--;
            return existing;
        }
        List<DecodeResult> expanded = new ArrayList<>();
        if (existing != null) Collections.addAll(expanded, existing);
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (DecodeResult r : expanded) {
            if (r != null && r.text != null) seen.add(r.text + "\u0001" + r.consumed);
        }
        final long probeDeadline = System.nanoTime() + PROBE_BUDGET_MS * 1_000_000L;
        int probes = 0;
        int addedResults = 0;
        for (String syllable : alternatives) {
            // Each probe is a full native decode of the remaining digits; a long input
            // multiplies that cost. Bound both the count and the total time.
            if (probes >= MAX_FIRST_SYLLABLE_PROBES || System.nanoTime() > probeDeadline) break;
            // A newer key is already queued. Any speculative result for this
            // intermediate buffer will be discarded by the next decode, so stop
            // probing immediately and let the queued key produce the visible list.
            if (pendingKeys.get() > 0) break;
            if (syllable == null || syllable.isEmpty()) continue;
            String prefixCode = encodeT9(syllable);
            if (prefixCode.isEmpty() || !digits.startsWith(prefixCode)
                    || prefixCode.length() >= digits.length()) continue;
            String tail = digits.substring(prefixCode.length());
            probes++;
            DecodeResult[] probed = decoder.decodeNumSentence(syllable, tail, EXTRA_SENTENCES);
            if (probed == null) continue;
            for (DecodeResult candidate : probed) {
                if (candidate == null || candidate.text == null || candidate.text.isEmpty()
                        || candidate.units == null || candidate.units.isEmpty()
                        || candidate.consumed < consumedInput) continue;
                String candidateCode = encodeT9(candidate.units.replace("'", "")
                        .toLowerCase(java.util.Locale.ROOT));
                if (!digits.equals(candidateCode)) continue;
                String key = candidate.text + "\u0001" + consumedInput;
                if (!seen.add(key)) continue;
                expanded.add(new DecodeResult(candidate.text, candidate.units, consumedInput,
                        candidate.tokenIds, candidate.score, candidate.fuzzyMatchCount,
                        candidate.fuzzyPenalty));
                addedResults++;
            }
        }
        if (probes > 0) {
            // A hit restores normal probing; a miss skips the next five eligible buffers.
            t9ProbeSkipRemaining = addedResults > 0 ? 0 : 5;
        }
        return expanded.toArray(new DecodeResult[0]);
    }

    private static String candidateKey(DecodeResult result) {
        return result.text + "\u0001" + result.consumed;
    }

    /** True only when every explicitly selected syllable still matches at its original position. */
    private boolean matchesManualPinyinPicks(String units) {
        if (units == null || units.isEmpty()) return false;
        String[] syllables = units.toLowerCase(java.util.Locale.ROOT).split("'");
        boolean hasManual = false;
        for (InputAction action : state.undoStack) {
            if (action.type != InputAction.Type.MANUAL_PINYIN_PICK) continue;
            hasManual = true;
            int selected = state.selectedLength();
            if (action.start < selected) continue;
            int index = manualPickSyllableIndex(action); // [PD-V11]
            if (index >= syllables.length || !fuzzySyllableEquivalent(
                    action.pickedLetters, syllables[index])) return false;
        }
        return hasManual;
    }


    /**
     * [PD-V11] Syllable index (0 = first undecided syllable) of a left-panel pick. Orphan
     * separators right after the already selected text (left over from earlier picks) must
     * not be counted, otherwise a syllable tapped after choosing characters is attributed
     * to the wrong slot and the tap is ignored.
     */
    private int manualPickSyllableIndex(InputAction action) {
        int selected = state.selectedLength();
        int end = Math.min(action.start + (action.leadingSeparator ? 1 : 0), state.buffer.length());
        int i = selected;
        while (i < end && state.buffer.charAt(i) == '\'') i++;
        int index = 0;
        for (; i < end; i++) if (state.buffer.charAt(i) == '\'') index++;
        return index;
    }

    /**
     * [PD-V10] Which syllables of the confirmed prefix were tapped by the user in the
     * left syllable panel (as opposed to being guessed by the decoder).
     */
    private boolean[] manualSyllableFlags(int count) {
        boolean[] flags = new boolean[Math.max(0, count)];
        int selected = state.selectedLength();
        for (InputAction action : state.undoStack) {
            if (action.type != InputAction.Type.MANUAL_PINYIN_PICK) continue;
            if (action.start < selected) continue;
            int index = manualPickSyllableIndex(action); // [PD-V11]
            if (index < flags.length) flags[index] = true;
        }
        return flags;
    }

    /** True while a left-panel syllable the user tapped is still inside the undecided input. */
    private boolean hasPendingManualPicks() {
        int selected = state.selectedLength();
        for (InputAction action : state.undoStack) {
            if (action.type == InputAction.Type.MANUAL_PINYIN_PICK && action.start >= selected) {
                return true;
            }
        }
        return false;
    }

    /**
     * Number of buffer characters (counted from the first undecided character,
     * apostrophes included) that cover the first {@code letters} real letters;
     * -1 when the remaining input is shorter.
     */
    private int consumedForLetters(int letters) {
        if (letters <= 0) return -1;
        int sel = Math.min(state.selectedLength(), state.buffer.length());
        int count = 0;
        for (int i = sel; i < state.buffer.length(); i++) {
            if (state.buffer.charAt(i) == '\'') continue;
            if (++count == letters) return i + 1 - sel;
        }
        return -1;
    }

    /** True for a legal syllable or an enabled directed fuzzy spelling of one. */
    private static boolean isPinyinSyllableOrFuzzy(String syllable) {
        if (PinyinSyllables.isSyllable(syllable)) return true;
        for (com.shiyu.sime.ime.engine.FuzzyVariant variant
                : FuzzyPinyinEngine.expandPinyin(syllable)) {
            if (PinyinSyllables.isSyllable(variant.value)) return true;
        }
        return false;
    }

    /** True if {@code s} splits into complete syllables (the last may be unfinished). */
    private static boolean canSegmentPinyin(String s) {
        if (s.isEmpty()) return true;
        for (int len = Math.min(6, s.length()); len >= 1; len--) {
            String head = s.substring(0, len);
            String tail = s.substring(len);
            if (isPinyinSyllableOrFuzzy(head) && canSegmentPinyin(tail)) return true;
            if (tail.isEmpty() && com.shiyu.sime.ime.engine.PinyinSyllables.isSyllablePrefix(head)) return true;
        }
        return false;
    }

    /**
     * Build complete-sentence candidates by substituting a learned T9 word at an
     * interior syllable boundary of a native full-input result. This deliberately
     * requires a one-syllable/one-Hanzi alignment for the native result and the
     * learned entry; otherwise a text offset cannot be proven safe.
     */
    private void addLearnedInteriorWordCandidates(DecodeResult[] raw, String typedCode,
            int consumedInput, List<DecodeResult> output, java.util.Set<String> seenKeys) {
        if (raw == null || raw.length == 0 || typedCode == null || typedCode.isEmpty()
                || learnedSentenceStore == null) return;
        // Filter once by code containment. The previous implementation copied and
        // scanned every learned record for every native sentence candidate.
        List<LearnedSentenceStore.Entry> entries = learnedSentenceStore.findContainedCodes(
                learnedLayoutId(), typedCode);
        if (entries.isEmpty()) return;
        int added = 0;
        for (DecodeResult base : raw) {
            if (base == null || base.text == null || base.units == null
                    || base.consumed <= 0) continue;
            if (base.consumed < consumedInput) continue;
            String[] baseSyllables = splitConfirmedPinyin(base.units.toLowerCase(
                    java.util.Locale.ROOT));
            int[] baseChars = base.text.codePoints().toArray();
            if (baseSyllables.length < 3 || baseSyllables.length != baseChars.length) continue;
            String[] baseCodes = new String[baseSyllables.length];
            StringBuilder fullCode = new StringBuilder();
            boolean valid = true;
            for (int i = 0; i < baseSyllables.length; i++) {
                baseCodes[i] = encodeT9(baseSyllables[i]);
                if (baseCodes[i].isEmpty()) { valid = false; break; }
                fullCode.append(baseCodes[i]);
            }
            if (!valid || !typedCode.startsWith(fullCode.toString())
                    || fullCode.length() != typedCode.length()) continue;

            for (LearnedSentenceStore.Entry entry : entries) {
                if (!learnedLayoutId().equals(entry.layout) || entry.uses < 1
                        || entry.text == null || entry.text.isEmpty()
                        || entry.pinyin == null || entry.code == null) continue;
                if (tuning != null && tuning.isBlocked(entry.text)) continue;
                String[] learnedSyllables = splitConfirmedPinyin(
                        entry.pinyin.toLowerCase(java.util.Locale.ROOT));
                int[] learnedChars = entry.text.codePoints().toArray();
                if (learnedSyllables.length < 2
                        || learnedSyllables.length != learnedChars.length
                        || !entry.code.equals(encodeT9(entry.pinyin.replace("'", "")))) continue;

                for (int start = 1; start + learnedSyllables.length < baseSyllables.length; start++) {
                    boolean matches = true;
                    StringBuilder spanCode = new StringBuilder();
                    for (int j = 0; j < learnedSyllables.length; j++) {
                        if (!baseSyllables[start + j].equals(learnedSyllables[j])) {
                            matches = false;
                            break;
                        }
                        spanCode.append(baseCodes[start + j]);
                    }
                    if (!matches || !entry.code.equals(spanCode.toString())) continue;

                    StringBuilder composedText = new StringBuilder();
                    for (int j = 0; j < start; j++) composedText.appendCodePoint(baseChars[j]);
                    composedText.append(entry.text);
                    for (int j = start + learnedChars.length; j < baseChars.length; j++) {
                        composedText.appendCodePoint(baseChars[j]);
                    }
                    DecodeResult composed = new DecodeResult(composedText.toString(),
                            base.units, consumedInput);
                    if (seenKeys.add(candidateKey(composed))) {
                        output.add(composed);
                        if (++added >= 12) return;
                    }
                }
            }
        }
    }

    private static boolean hasNativeDictionaryTokens(DecodeResult result) {
        return result != null && result.tokenIds != null
                && result.tokenIds.length > 0;
    }

    private static boolean isNativeDictionaryToken(DecodeResult result) {
        return result != null && result.tokenIds != null
                && result.tokenIds.length == 1;
    }

    /**
     * A syllable is independently valid only when the native dictionary can
     * return a single-token reading for it. Fuzzy en/eng and in/ing matches
     * are accepted through the same variant rules as normal decoding.
     */
    private boolean hasNativeSyllableWord(String syllable) {
        if (syllable == null || syllable.isEmpty()
                || !isPinyinSyllableOrFuzzy(syllable)) return false;
        String key = syllable.toLowerCase(java.util.Locale.ROOT);
        String cacheKey = key + "\u0001" + fuzzyPinyinCacheKey();
        Boolean cached = nativeSyllableWordCache.get(cacheKey);
        if (cached != null) return cached;
        boolean valid = false;
        DecodeResult[] found = decoder.decodeSentence(key, 16);
        if (found != null) {
            for (DecodeResult result : found) {
                if (!isNativeDictionaryToken(result) || result.units == null) continue;
                String[] units = splitConfirmedPinyin(
                        result.units.toLowerCase(java.util.Locale.ROOT));
                if (units.length == 1 && fuzzySyllableEquivalent(key, units[0])) {
                    valid = true;
                    break;
                }
            }
        }
        nativeSyllableWordCache.put(cacheKey, valid);
        return valid;
    }

    private static boolean fuzzySyllableEquivalent(String left, String right) {
        if (left == null || right == null) return false;
        String a = left.toLowerCase(java.util.Locale.ROOT);
        String b = right.toLowerCase(java.util.Locale.ROOT);
        if (a.equals(b)) return true;
        for (com.shiyu.sime.ime.engine.FuzzyVariant variant
                : FuzzyPinyinEngine.expandPinyin(a)) {
            if (b.equals(variant.value)) return true;
        }
        return false;
    }

    /**
     * Match the user's manually selected syllables against a dictionary
     * reading. Prefer one-to-one syllable matches (including fuzzy pairs).
     * A selected segment may be split only if it has no native syllable-word
     * entry of its own, the split fully covers its letters, every resulting
     * syllable is independently present in the native dictionary, and the
     * caller has already verified that the combined result is one native token.
     */
    private boolean matchesManualReading(String[] selected, String[] decoded) {
        return matchesManualReading(selected, 0, decoded, 0);
    }

    private boolean matchesManualReading(String[] selected, int selectedIndex,
            String[] decoded, int decodedIndex) {
        if (selectedIndex == selected.length) return decodedIndex == decoded.length;
        if (decodedIndex >= decoded.length) return false;

        String typed = selected[selectedIndex].toLowerCase(java.util.Locale.ROOT);
        if (fuzzySyllableEquivalent(typed, decoded[decodedIndex])
                && hasNativeSyllableWord(typed)) {
            if (matchesManualReading(selected, selectedIndex + 1,
                    decoded, decodedIndex + 1)) return true;
        }

        // Longest valid syllable wins. Never split a selected segment that
        // already has its own native dictionary syllable entry.
        if (hasNativeSyllableWord(typed)) return false;

        // If a split is unavoidable, derive it greedily from the longest
        // native-dictionary-backed syllable at each position. Also try only
        // the enabled fuzzy spellings of the complete selected segment.
        List<String> spellings = new ArrayList<>();
        spellings.add(typed);
        for (com.shiyu.sime.ime.engine.FuzzyVariant variant
                : FuzzyPinyinEngine.expandPinyin(typed)) {
            if (!spellings.contains(variant.value)) spellings.add(variant.value);
        }
        for (String spelling : spellings) {
            List<String> parts = greedyNativeSyllableSplit(spelling);
            if (parts == null || parts.size() < 2
                    || decodedIndex + parts.size() > decoded.length) continue;
            boolean matches = true;
            for (int i = 0; i < parts.size(); i++) {
                if (!fuzzySyllableEquivalent(parts.get(i), decoded[decodedIndex + i])) {
                    matches = false;
                    break;
                }
            }
            if (matches && matchesManualReading(selected, selectedIndex + 1,
                    decoded, decodedIndex + parts.size())) return true;
        }
        return false;
    }

    /** Longest-first complete segmentation; every selected part is a native word. */
    private List<String> greedyNativeSyllableSplit(String spelling) {
        return greedyNativeSyllableSplit(spelling, 0);
    }

    private List<String> greedyNativeSyllableSplit(String spelling, int offset) {
        if (offset == spelling.length()) return new ArrayList<>();
        int max = Math.min(6, spelling.length() - offset);
        for (int length = max; length >= 1; length--) {
            String candidate = spelling.substring(offset, offset + length);
            if (!PinyinSyllables.isSyllable(candidate)
                    || !hasNativeSyllableWord(candidate)) continue;
            // Longest first, but backtrack when it cannot lead to complete
            // coverage. The first complete path is therefore the longest
            // valid segmentation that consumes the entire selected segment.
            List<String> tail = greedyNativeSyllableSplit(spelling, offset + length);
            if (tail != null) {
                tail.add(0, candidate);
                return tail;
            }
        }
        return null;
    }

    private String[] splitConfirmedPinyin(String pinyin) {
        if (pinyin == null || pinyin.isEmpty()) return new String[0];
        String[] explicit = pinyin.split("'", -1);
        for (String part : explicit) if (part.isEmpty()) {
            List<String> segmented = greedyNativeSyllableSplit(pinyin);
            return segmented == null ? new String[] {pinyin}
                    : segmented.toArray(new String[0]);
        }
        return explicit;
    }

    private static boolean matchesSyllables(String[] input, int inputStart,
            String[] expected, int expectedStart, int count) {
        if (inputStart < 0 || expectedStart < 0 || count < 0
                || inputStart + count > input.length
                || expectedStart + count > expected.length) return false;
        for (int i = 0; i < count; i++) {
            if (!input[inputStart + i].equalsIgnoreCase(expected[expectedStart + i])) return false;
        }
        return true;
    }

    private static String joinSyllableRange(String[] syllables, int start, int end) {
        if (syllables == null || start >= end) return "";
        StringBuilder result = new StringBuilder();
        for (int i = start; i < end; i++) {
            if (result.length() > 0) result.append('\'');
            result.append(syllables[i]);
        }
        return result.toString();
    }


    /** Restore syllable separators for dictionary readings stored in compact form. */
    /**
     * Truncate a segmented pinyin string to at most {@code maxLetters}
     * real letters, preserving {@code '} separators but dropping any
     * trailing separator left behind by the clip.
     */
    private static String encodeT9(String pinyin) {
        if (pinyin == null || pinyin.isEmpty()) return "";
        StringBuilder digits = new StringBuilder(pinyin.length());
        for (int i = 0; i < pinyin.length(); i++) {
            char c = Character.toLowerCase(pinyin.charAt(i));
            if (c >= 'a' && c <= 'c') digits.append('2');
            else if (c >= 'd' && c <= 'f') digits.append('3');
            else if (c >= 'g' && c <= 'i') digits.append('4');
            else if (c >= 'j' && c <= 'l') digits.append('5');
            else if (c >= 'm' && c <= 'o') digits.append('6');
            else if (c >= 'p' && c <= 's') digits.append('7');
            else if (c >= 't' && c <= 'v') digits.append('8');
            else if (c >= 'w' && c <= 'z') digits.append('9');
            else return "";
        }
        return digits.toString();
    }

    /**
     * The top candidate often covers only the first syllables of a longer
     * nine-key input, so the preedit would show the rest as raw digits
     * (e.g. "pi57"). Fill the uncovered tail with the best-guess pinyin of
     * those digits so the hint stays readable while typing a phrase.
     */
    private String extendUnitsForUncoveredDigits(String units, String digits, int rawLen) {
        String dd = digits.replace("'", "");
        for (int i = 0; i < 3; i++) {
            int missing = rawLen - PinyinUtil.countRealChars(units);
            if (missing <= 0 || missing > dd.length()) break;
            // Guess the next few syllables only (cheap), then loop for the rest.
            String tail = dd.substring(dd.length() - missing);
            if (tail.length() > 10) tail = tail.substring(0, 10);
            String guess = decoder.bestNumUnits(tail);
            if (guess == null || guess.isEmpty()) break;
            guess = clipUnitsToLetterCount(guess, tail.length());
            if (guess.isEmpty()) break;
            units = units + "'" + guess;
        }
        return units;
    }

    private static String clipUnitsToLetterCount(String units, int maxLetters) {
        if (maxLetters <= 0) return "";
        int letters = 0;
        int end = 0;
        for (int i = 0; i < units.length(); i++) {
            char c = units.charAt(i);
            if (c == '\'') {
                end = i + 1;
                continue;
            }
            if (letters >= maxLetters) break;
            letters++;
            end = i + 1;
        }
        while (end > 0 && units.charAt(end - 1) == '\'') end--;
        return units.substring(0, end);
    }

    /** Max single-syllable alternatives to show in the T9 left strip. */
    private static final int MAX_PINYIN_ALTS = 12;

    /**
     * Extract pinyin alternatives for the next syllable position from a
     * {@code raw} array returned by {@code DecodeNumSentence}, then fill
     * recall gaps with native pinyin syllables derived directly from the
     * digit tail.
     *
     * <p>The decoder built its lattice with {@code start} syllables fixed
     * in columns {@code [0, p)}, so every result's {@code units} string
     * begins with the same {@code start.split("'")} sequence (the first
     * {@code startSyllables} segments). Stripping those by index gives
     * the next-position syllable directly — no value-level prefix match
     * is needed because the lattice already enforces it.
     *
     * <p>Each pinyin letter maps to exactly one T9 digit, so
     * {@code digitCount = nextSyllable.length()}. A syllable longer than
     * the available digits ({@code maxDigits}) is a tail-expanded
     * candidate (the lattice's {@code tail_expansion} pass invents
     * "what the user might be typing" syllables that span past the
     * existing buffer); the alt strip rejects these because picking
     * one would consume more digits than the buffer actually has.
     */
    private static final String[] T9_LETTERS = {
        null, null, "abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz"
    };

    private static List<PinyinAlt> computePinyinAltsFromRaw(
            DecodeResult[] raw, int startSyllables, int maxDigits,
            String digits, String[] nativeSyllables) {
        // Keep decoded alternatives in their original order. Collect them
        // before applying the display limit so enabled fuzzy spellings can
        // receive reserved slots even when the native result list is crowded.
        java.util.LinkedHashMap<String, PinyinAlt> decoded =
                new java.util.LinkedHashMap<>();
        if (raw != null) {
            for (DecodeResult r : raw) {
                if (r == null || r.units == null || r.units.isEmpty()) continue;
                String[] segs = r.units.split("'");
                if (segs.length <= startSyllables) continue;
                String nextSyl = segs[startSyllables];
                if (nextSyl.isEmpty() || nextSyl.length() > maxDigits) continue;
                // Reject abbreviations / concatenated fragments.
                if (!isPinyinSyllableOrFuzzy(nextSyl)) continue;
                // Skip segments committed literally as English / brand names.
                if (r.text != null && r.text.contains(nextSyl)) continue;
                decoded.putIfAbsent(nextSyl,
                        new PinyinAlt(nextSyl, nextSyl, nextSyl.length()));
            }
        }

        java.util.LinkedHashMap<String, PinyinAlt> seen =
                new java.util.LinkedHashMap<>();
        // Preserve the original top decoded alternative as the first item.
        if (!decoded.isEmpty()) {
            Map.Entry<String, PinyinAlt> first = decoded.entrySet().iterator().next();
            seen.put(first.getKey(), first.getValue());
        }

        // Add every matching enabled fuzzy source spelling before ordinary
        // fallback syllables. This path does not depend on native Hanzi recall.
        for (String syl : FuzzyPinyinEngine.matchingT9SourceSyllables(digits)) {
            if (seen.size() >= MAX_PINYIN_ALTS) break;
            if (syl.length() > maxDigits) continue;
            seen.putIfAbsent(syl, new PinyinAlt(syl, syl, syl.length()));
        }

        // Fill remaining slots with decoded alternatives, preserving their order.
        for (Map.Entry<String, PinyinAlt> entry : decoded.entrySet()) {
            if (seen.size() >= MAX_PINYIN_ALTS) break;
            seen.putIfAbsent(entry.getKey(), entry.getValue());
        }

        if (nativeSyllables != null) {
            for (String syl : nativeSyllables) {
                if (seen.size() >= MAX_PINYIN_ALTS) break;
                if (syl == null || syl.isEmpty()) continue;
                String code = encodeT9(syl);
                if (syl.length() > maxDigits || code.isEmpty()
                        || !digits.startsWith(code)) continue;
                seen.putIfAbsent(syl, new PinyinAlt(syl, syl, syl.length()));
            }
        }
        // Always add the current digit's individual letters as fallback.
        char firstDigit = 0;
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            if (c >= '2' && c <= '9') { firstDigit = c; break; }
        }
        if (firstDigit != 0) {
            String letters = T9_LETTERS[firstDigit - '0'];
            if (letters != null) {
                for (int i = 0; i < letters.length(); i++) {
                    if (seen.size() >= MAX_PINYIN_ALTS) break;
                    String l = String.valueOf(letters.charAt(i));
                    if (!seen.containsKey(l)) {
                        seen.put(l, new PinyinAlt(l, l, 1));
                    }
                }
            }
        }

        // Keep the first alternative in its original position. Sort only the
        // remaining display choices by descending syllable length; stable sort
        // preserves the decoder's order when two alternatives have equal length.
        List<PinyinAlt> result = new ArrayList<>(seen.values());
        if (result.size() > 1) {
            List<PinyinAlt> tail = new ArrayList<>(result.subList(1, result.size()));
            Collections.sort(tail, (a, b) ->
                    Integer.compare(b.letters.length(), a.letters.length()));
            result.subList(1, result.size()).clear();
            result.addAll(tail);
        }
        return result;
    }

    /** Number of non-empty pinyin syllables in a {@code '}-separated string. */
    private static int countSyllables(String s) {
        if (s == null || s.isEmpty()) return 0;
        int n = 0;
        for (String seg : s.split("'")) {
            if (!seg.isEmpty()) n++;
        }
        return n;
    }

    /** Include the output script in the key so traditional text is not replayed in simplified mode. */
    private String learnedLayoutId() {
        String layoutId = chineseLayout == ChineseLayout.T9 ? "T9" : "QWERTY";
        return layoutId + (traditionalEnabled ? "_TRAD" : "_SIMPLIFIED");
    }

    /** Keep the newest context tokens after replaying one selected segment. */
    private static int[] appendContextTail(int[] context, int[] tokens, int maxSize) {
        if (maxSize <= 0) return new int[0];
        int contextLength = context == null ? 0 : context.length;
        int tokenLength = tokens == null ? 0 : tokens.length;
        int keep = Math.min(maxSize, contextLength + tokenLength);
        int[] result = new int[keep];
        int skip = contextLength + tokenLength - keep;
        int out = 0;
        for (int i = 0; i < contextLength && out < keep; i++) {
            if (skip > 0) { skip--; continue; }
            result[out++] = context[i];
        }
        for (int i = 0; i < tokenLength && out < keep; i++) {
            if (skip > 0) { skip--; continue; }
            result[out++] = tokens[i];
        }
        return result;
    }

    /** Queue native language-model learning for the explicit candidate selection. */

    private void queueNativeLearning(int[] context, int[] tokens) {
        if (privateField || context == null || tokens == null || tokens.length == 0) return;
        final int[] contextCopy = context.clone();
        final int[] tokenCopy = tokens.clone();
        
        pendingLearningActions.add(() -> {
            decoder.learnUserSentence(contextCopy, tokenCopy);
            
        });
    }

    /** Queue selected-word learning for the successful composition commit. */
    private void flushPendingContextChoices() {
        if (!privateField && contextualSelectionMemory != null
                && !pendingContextChoices.isEmpty()) {
            final List<PendingContextChoice> choices = new ArrayList<>(pendingContextChoices);
            final int[][] following = new int[choices.size()][];
            for (int i = 0; i < choices.size(); i++) {
                following[i] = followingTokenContext(i);
            }
            final ContextualSelectionMemory store = contextualSelectionMemory;
            pendingLearningActions.add(() -> {
                for (int i = 0; i < choices.size(); i++) {
                    PendingContextChoice choice = choices.get(i);
                    if (choice.tokenIds != null && choice.tokenIds.length > 0) {
                        
                        continue;
                    }
                    store.learn(choice.pinyin, choice.text, choice.context,
                            choice.tokenIds, following[i]);
                }
            });
        }
        pendingContextChoices.clear();
    }

    private void removeLastPendingContextChoice() {
        if (!pendingContextChoices.isEmpty()) {
            pendingContextChoices.remove(pendingContextChoices.size() - 1);
        }
    }

    /** Collect up to four token IDs selected after the given segment. */
    private int[] followingTokenContext(int choiceIndex) {
        int[] result = new int[4];
        int count = 0;
        for (int i = choiceIndex + 1;
                i < pendingContextChoices.size() && count < result.length; i++) {
            int[] tokens = pendingContextChoices.get(i).tokenIds;
            if (tokens == null || tokens.length == 0) break; // [PD-V8] gap ends the right context
            for (int token : tokens) {
                result[count++] = token;
                if (count == result.length) break;
            }
        }
        if (count == result.length) return result;
        int[] trimmed = new int[count];
        System.arraycopy(result, 0, trimmed, 0, count);
        return trimmed;
    }

    /** Append token IDs to the independent four-token Java context history. */
    private void pushContextualContext(int[] tokens) {
        if (tokens == null) return;
        for (int token : tokens) contextualContextIds.add(token);
        while (contextualContextIds.size() > 4) contextualContextIds.remove(0);
    }

    /**
     * Context visible at the current selection point: committed history plus
     * earlier manually selected segments in the current composition.
     */
    private int[] currentLearningContext() {
        List<Integer> ids = new ArrayList<>(contextualContextIds);
        for (int[] selected : selectionTokenIds) {
            // [PD-V8] a selection without token ids breaks the context chain
            if (selected == null || selected.length == 0) { ids.clear(); continue; }
            for (int token : selected) ids.add(token);
        }
        int keep = Math.min(4, ids.size());
        int[] result = new int[keep];
        for (int i = 0; i < keep; i++) {
            result[i] = ids.get(ids.size() - keep + i);
        }
        return result;
    }


    /** Discard learning writes belonging to the most recently undone candidate pick. */
    private void rollbackLastCandidateLearning() {
        if (candidateLearningCheckpoints.isEmpty()) return;
        int checkpoint = candidateLearningCheckpoints.remove(
                candidateLearningCheckpoints.size() - 1);
        while (pendingLearningActions.size() > checkpoint) {
            pendingLearningActions.remove(pendingLearningActions.size() - 1);
        }
    }

    /** Code for the still-undecided input, excluding segments already selected. */
    /**
     * Record independent T9 whole-code ranking feedback for a directly selected candidate.
     * LearnedSentenceStore is intentionally not updated here: it stores only completed
     * multi-segment phrases that the final decoder candidate list could not offer.
     */
    private void learnSelectedCandidate(DecodeResult candidate) {
        if (privateField || candidate == null
                || candidate.text == null || candidate.text.isEmpty()
                || candidate.units == null || candidate.units.isEmpty()) return;

        // Preserve the final decoder-generated choices that the user could see
        // before beginning a multi-segment manual composition.
        if (state.selections.isEmpty()) {
            compositionStartInputLength = state.buffer.length() - state.selectedLength();
            compositionStartRawInput = state.buffer.substring(state.selectedLength());
            compositionStartEngineCandidates = new ArrayList<>(engineCandidates);
        }

        String pinyin = candidate.units.toLowerCase(java.util.Locale.ROOT);
        String compact = pinyin.replace("'", "");
        String code;
        if (chineseLayout == ChineseLayout.T9) {
            String originalCode = LearnedSentenceStore.originalInputCode(state);
            int offset = 0;
            for (InputState.Selection selection : state.selections) {
                offset += encodeT9(selection.pinyin == null ? "" : selection.pinyin).length();
            }
            int codeLength = encodeT9(compact).length();
            code = offset + codeLength <= originalCode.length()
                    ? originalCode.substring(offset, offset + codeLength)
                    : encodeT9(compact);
            if (code.length() != codeLength) code = encodeT9(compact);
        } else {
            code = compact;
        }
        if (code.isEmpty()) return;
        final String savedCode = code;
        final String savedText = tradTextOf(candidate);
        int selectedRank = -1;
        for (int i = 0; i < candidates.size(); i++) {
            DecodeResult visible = candidates.get(i);
            if (visible.text.equals(candidate.text)
                    && visible.consumed == candidate.consumed) {
                selectedRank = i;
                break;
            }
        }
        final int savedRank = selectedRank;
        final boolean directT9Selection = chineseLayout == ChineseLayout.T9
                && !hasPendingManualPicks() && repeatedCandidateMemory != null;
        // Individual candidate selections are not sentence-memory entries.
        // The store is reserved for complete phrases assembled from multiple
        // manual selections and absent from the final decoder candidate list.
        // Keep the independent whole-code T9 ranking behavior unchanged.
        if (directT9Selection) {
            pendingLearningActions.add(() ->
                    repeatedCandidateMemory.recordSelection(savedCode, savedText, savedRank));
        }
    }

    /**
     * Store only a phrase assembled from multiple manual selections when the
     * decoder did not offer that complete text for the complete input.
     */
    private void learnCompletedSentence(String text) {
        if (privateField || learnedSentenceStore == null || state.selections.size() <= 1
                || text == null || text.isEmpty()) return;
        if (wasOfferedByEngineForComposition(text)) return;
        String code = LearnedSentenceStore.originalInputCode(state);
        String pinyin = LearnedSentenceStore.selectedPinyin(state);
        if (code.isEmpty() || pinyin.length() == 0) return;
        final String layout = learnedLayoutId();
        final String savedCode = code;
        final String savedPinyin = pinyin;
        final String savedText = text;
        pendingLearningActions.add(() -> learnedSentenceStore.learnCompletedSentence(
                layout, savedCode, savedPinyin, savedText));
    }

    /** Whether the initial final candidate list already offered this complete phrase. */
    private boolean wasOfferedByEngineForComposition(String text) {
        if (compositionStartInputLength <= 0 || compositionStartEngineCandidates.isEmpty()) {
            return false;
        }
        for (DecodeResult candidate : compositionStartEngineCandidates) {
            if (text.equals(tradTextOf(candidate))
                    && candidateCoversInput(candidate, compositionStartInputLength,
                            compositionStartRawInput)) {
                return true;
            }
        }
        return false;
    }

    /** Treat a trailing T9 separator as part of the completed group boundary. */
    private boolean candidateCoversInput(DecodeResult candidate, int inputLength,
                                         String rawInput) {
        if (candidate == null || inputLength <= 0) return false;
        if (candidate.consumed >= inputLength) return true;
        return chineseLayout == ChineseLayout.T9 && rawInput != null
                && rawInput.endsWith("'") && candidate.consumed == inputLength - 1;
    }

    /**
     * Reset the current composition but keep language-model context.
     */
    private void resetInput() {
        strokePredictionMode = false;
        t9ProbeSkipRemaining = 0;
        clearDecodeCache();
        state.reset();
        selectedStrokeIds.clear();
        selectionTokenIds.clear();
        pendingContextChoices.clear();
        candidateLearningCheckpoints.clear();
        compositionStartEngineCandidates = Collections.emptyList();
        compositionStartInputLength = 0;
        compositionStartRawInput = "";
        engineCandidates = Collections.emptyList();
        pinyinAlts = Collections.emptyList();
        topUnits = "";
        inPunctuationPicker = false;
        inWordToCharMode = false;
        choosingWordToCharCharacter = false;
        wordToCharPhrase = "";
        wordToCharCandidateIndex = -1;
    }

    // ===== English completion =====

    private void refreshEnglishCompletions() {
        DecodeResult[] results = decoder.getTokens(
                englishBuffer.toString(), ENGLISH_COMPLETION_LIMIT, true);
        candidates = new ArrayList<>(results.length);
        for (DecodeResult r : results) candidates.add(r);
        topUnits = "";
        pinyinAlts = Collections.emptyList();
        publish();
    }

    /**
     * Commit the English buffer as-is (user pressed space without
     * picking a completion).
     */
    private void commitEnglishBuffer() {
        commitEnglishBuffer(false);
    }

    /** Commit the current English preedit; space is explicit when requested. */
    private void commitEnglishBuffer(boolean appendSpace) {
        String text = englishBuffer.toString();
        englishBuffer.setLength(0);
        fireCommitText(appendSpace ? text + " " : text);
        previousCommitEndsWithAsciiWord = endsWithAsciiWord(text);
        fireSetComposingText("");
        candidates = Collections.emptyList();
        // No context push for raw text (no token IDs)
        publish();
    }

    // ===== Helpers =====

    private static boolean startsWithAsciiWord(String text) {
        return text != null && !text.isEmpty() && isAsciiWordChar(text.charAt(0));
    }

    private static boolean endsWithAsciiWord(String text) {
        return text != null && !text.isEmpty()
                && isAsciiWordChar(text.charAt(text.length() - 1));
    }

    private static boolean isAsciiWordChar(char c) {
        return c <= 0x7f && (Character.isLetterOrDigit(c) || c == '_');
    }

    private void resetAll() {
        strokePredictionMode = false;
        t9ProbeSkipRemaining = 0;
        clearDecodeCache();
        state.reset();
        selectedStrokeIds.clear();
        selectionTokenIds.clear();
        pendingContextChoices.clear();
        candidateLearningCheckpoints.clear();
        compositionStartEngineCandidates = Collections.emptyList();
        compositionStartInputLength = 0;
        compositionStartRawInput = "";
        engineCandidates = Collections.emptyList();
        candidates = Collections.emptyList();
        pinyinAlts = Collections.emptyList();
        topUnits = "";
        inPunctuationPicker = false;
        inWordToCharMode = false;
        choosingWordToCharCharacter = false;
        wordToCharPhrase = "";
        wordToCharCandidateIndex = -1;
        returnToT9ChineseAfterSymbol = false;
        englishBuffer.setLength(0);
        previousCommitEndsWithAsciiWord = false;
        publish();
    }

    private void publish() {
        Snapshot snap = new Snapshot(
                state.copy(),
                tradTransform(candidates),
                new ArrayList<>(pinyinAlts),
                topUnits,
                mode,
                chineseLayout,
                englishBuffer.toString(),
                inPunctuationPicker,
                wordToCharCandidateIndex,
                strokeInputMode,
                strokeInputMode && !state.buffer.isEmpty()
                        ? decoder.strokeOptionsForKey(
                                state.buffer.charAt(state.buffer.length() - 1),
                                state.buffer.substring(0, state.buffer.length() - 1),
                                selectedIdsArray(state.buffer.length() - 1))
                        : Collections.<StrokeIndex.StrokeOption>emptyList());
        mainRunner.post(() -> {
            if (observer != null) observer.onStateChanged(snap);
        });
    }

    /**
     * Apply traditional conversion to a candidate list (per-token via
     * {@link com.shiyu.sime.ime.data.TraditionalConverter}). Returns
     * a defensive copy regardless so the caller can mutate freely.
     */
    private List<DecodeResult> tradTransform(List<DecodeResult> in) {
        if (!traditionalEnabled || tradConverter == null || in.isEmpty()) {
            return new ArrayList<>(in);
        }
        List<DecodeResult> out = new ArrayList<>(in.size());
        for (DecodeResult r : in) {
            String trad = tradConverter.convert(r.tokenIds, r.text);
            if (trad.equals(r.text)) {
                out.add(r);
            } else {
                out.add(new DecodeResult(trad, r.units, r.consumed, r.tokenIds, r.score,
                        r.fuzzyMatchCount, r.fuzzyPenalty));
            }
        }
        return out;
    }

    /** Trad-aware text accessor for a single DecodeResult. */
    private String tradTextOf(DecodeResult r) {
        if (!traditionalEnabled || tradConverter == null) return r.text;
        return tradConverter.convert(r.tokenIds, r.text);
    }
}
