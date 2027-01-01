package com.shiyu.sime;

import android.inputmethodservice.InputMethodService;
import android.app.ActivityOptions;
import android.content.Intent;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;

import com.shiyu.sime.ime.InputKernel;
import com.shiyu.sime.ime.InputState;
import com.shiyu.sime.ime.InputView;
import com.shiyu.sime.ime.KeyboardMode;
import com.shiyu.sime.ime.data.ClipboardWatcher;
import com.shiyu.sime.ime.data.TraditionalConverter;
import com.shiyu.sime.ime.engine.CandidateTuning;
import com.shiyu.sime.ime.engine.ContextualSelectionMemory;
import com.shiyu.sime.ime.engine.FuzzyPinyinDecoder;
import com.shiyu.sime.ime.engine.FuzzyPinyinEngine;
import com.shiyu.sime.ime.engine.LearnedSentenceStore;
import com.shiyu.sime.ime.engine.PronunciationWeightStore;
import com.shiyu.sime.ime.engine.SimeEngineDecoder;
import com.shiyu.sime.ime.engine.TunedDecoder;
import com.shiyu.sime.ime.prefs.SimePrefs;
import com.shiyu.sime.ime.translation.OnDeviceTranslationManager;
import com.shiyu.sime.ime.translation.LiveTranslationPanel;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.text.BreakIterator;

/**
 * Thin IME host. Life-cycle + {@link InputConnection} bridging only —
 * all input semantics live in {@link InputKernel}.
 */
public class SimeService extends InputMethodService
        implements InputKernel.Listener {

    private static final String TAG = "SimeIME";
    private static SimeService activeService;

    public static SimeService getActiveService() {
        return activeService;
    }

    /** Launch the settings page as a real Activity so Android can animate the host window too. */
    public void openSettingsPage() {
        // Must run before startActivity, while the host editor is still connected.
        suspendTranslationForSettings();
        Intent intent = new Intent(this, SettingsPageActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions options = ActivityOptions.makeCustomAnimation(
                this, R.anim.settings_push_enter, R.anim.settings_push_exit);
        startActivity(intent, options.toBundle());
    }

    public void applySettingsLayout(com.shiyu.sime.ime.ChineseLayout layout) {
        if (kernel != null && layout != null) kernel.setChineseLayout(layout);
    }

    public void applySettingsTraditional(boolean enabled) {
        if (kernel != null) kernel.setTraditionalEnabled(enabled);
        if (inputView != null) inputView.setTraditionalActive(enabled);
    }

    /** Restore the keyboard as soon as the host editor regains focus during the return transition. */
    public void restoreImeAfterSettings() {
        settingsPageOpen = false;
        idleHandler.postDelayed(() -> {
            if (getCurrentInputConnection() != null) {
                requestShowSelf(android.view.inputmethod.InputMethod.SHOW_EXPLICIT);
            }
        }, 0L);
    }

    /** Remember the live-translation session, then close it cleanly. */
    private void suspendTranslationForSettings() {
        settingsPageOpen = true;
        EditorInfo editor = getCurrentInputEditorInfo();
        if (!translationMode || translationPanel == null || editor == null) return;
        suspendedEditor = editor;
        suspendedSource = translationPanel.getSourceText();
        suspendedCursor = translationPanel.getSelectionEnd();
        // Also removes the preview from the host, so resuming cannot duplicate it.
        exitTranslationMode(false);
    }

    /** Called when the settings page is no longer on screen (e.g. Home was pressed). */
    public void onSettingsPageStopped() {
        settingsPageOpen = false;
    }

    /** Post so the framework has finished showing the IME window first. */
    private void scheduleTranslationResume() {
        idleHandler.removeCallbacks(resumeTranslation);
        if (suspendedEditor != null) idleHandler.post(resumeTranslation);
    }

    private void resumeTranslationIfPossible() {
        if (suspendedEditor == null || settingsPageOpen || !isInputViewShown()) return;
        EditorInfo editor = getCurrentInputEditorInfo();
        if (editor == null || getCurrentInputConnection() == null) return;
        boolean sameEditor = editor.fieldId == suspendedEditor.fieldId
                && editor.inputType == suspendedEditor.inputType
                && java.util.Objects.equals(editor.packageName, suspendedEditor.packageName);
        if (!sameEditor) {
            // A different text field: drop the old session. Windows without an
            // editor (TYPE_NULL) are only passing through, so keep waiting.
            if (editor.inputType != InputType.TYPE_NULL) suspendedEditor = null;
            return;
        }
        enterTranslationMode();
        if (!translationMode) return;
        suspendedEditor = null;
        translationPanel.setSourceText(suspendedSource, suspendedCursor);
        suspendedSource = "";
        scheduleLiveTranslation();
    }

    /** Non-null while a translation session waits for the settings page to close. */
    private EditorInfo suspendedEditor;
    private String suspendedSource = "";
    private int suspendedCursor;
    private boolean settingsPageOpen;
    private final Runnable resumeTranslation = this::resumeTranslationIfPossible;

    private SimeEngine engine;
    private InputKernel kernel;
    private InputView inputView;
    private ClipboardWatcher clipboardWatcher;
    private TraditionalConverter tradConverter;

    private OnDeviceTranslationManager translationManager;
    private LiveTranslationPanel translationPanel;
    private boolean translationMode;
    private boolean translationComposing;
    private boolean translationConfirmPending;
    private String translationResult = "";
    private String translationResultSource = "";
    private long translationSourceGeneration;
    /** Set after the IME window is hidden; consumed on its next foreground show. */
    private boolean inputWindowWasHidden;
    /** Prevent the Back key-up from reaching the framework after we consumed its key-down. */
    private boolean systemBackConsumed;
    private boolean modelManagerBackConsumed;
    /** Preserve the current keyboard panel while the model manager Activity is on top. */
    private boolean preservePanelOnNextShow;

    @Override
    public void onCreate() {
        super.onCreate();
        activeService = this;
        translationManager = new OnDeviceTranslationManager(getApplicationContext());
        engine = new SimeEngine();
        engine.start(getApplicationContext());
        File rankDir = new File(getApplicationContext().getFilesDir(), "sime");
        //noinspection ResultOfMethodCallIgnored
        rankDir.mkdirs();
        CandidateTuning tuning = new CandidateTuning(new File(rankDir, "candidate_rank.txt"));
        PronunciationWeightStore pronunciationWeights = new PronunciationWeightStore();
        new Thread(() -> {
            try (InputStream weights = getAssets().open("sime.reading.weights.tsv")) {
                pronunciationWeights.load(weights);
            } catch (IOException ignored) {
                // Older or custom asset sets continue with the original ranking.
                pronunciationWeights.markUnavailable();
            }
        }, "sime-pronunciation-weights").start();
        kernel = new InputKernel(new TunedDecoder(
                new FuzzyPinyinDecoder(new SimeEngineDecoder(engine)),
                tuning, pronunciationWeights));
        kernel.setTuning(tuning);
        LearnedSentenceStore learnedSentences =
                new LearnedSentenceStore(new File(rankDir, "learned_sentences.txt"));
        ContextualSelectionMemory contextualMemory = new ContextualSelectionMemory(
                new File(rankDir, "contextual_selection_memory.txt"));
        kernel.setLearnedSentenceStore(learnedSentences);
        kernel.setContextualSelectionMemory(contextualMemory);
        kernel.setRepeatedCandidateMemory(new com.shiyu.sime.ime.engine.RepeatedCandidateMemory(
                new File(rankDir, "repeated_candidate_memory.txt")));
        engine.setOnReadyListener(kernel::onEngineReady);
        clipboardWatcher = new ClipboardWatcher(this);
        clipboardWatcher.start();
        // [MEM] The simplified->traditional table is only loaded while
        // traditional output is enabled (see applyPrefs()); it used to be
        // loaded unconditionally and kept ~10 MB of Java heap alive.
        tradConverter = new TraditionalConverter();
        tradConverter.setSource(new File(rankDir, "sime.ft.dict.txt"));
        kernel.setTraditionalConverter(tradConverter);
        applyPrefs();
    }

    @Override
    public void onStartInputView(android.view.inputmethod.EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        if (engine != null) {
            engine.ensureStarted(getApplicationContext());
            if (!firstInputViewLogged) {
                firstInputViewLogged = true;
                engine.logMemory("first-activation");
            }
        }
        scheduleTranslationResume();
    }

    private boolean firstInputViewLogged;
    private boolean settingsWindowExpanded;
    private static final long SETTINGS_WINDOW_EXPAND_DELAY_MS = 50L;
    private Runnable pendingSettingsExpansion;
    /** How long the keyboard must stay hidden before memory is released. */
    private static final long IDLE_RELEASE_DELAY_MS = 8000L;
    private final android.os.Handler idleHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable allocatorPurgeAfterViewRelease = () -> {
        if (engine != null) engine.purgeAllocator();
    };
    private final Runnable idleRelease = () -> {
        // Diagnostic trial: discard the expanded-candidate View pools first.
        // Their RenderNode / text-rendering resources become collectible only
        // after the owning view tree is no longer referenced.
        if (inputView != null) inputView.releaseTransientViews();
        if (engine != null) engine.releaseMemory();
        if (kernel != null) kernel.trimMemory();
        System.gc();
        idleHandler.removeCallbacks(allocatorPurgeAfterViewRelease);
        idleHandler.postDelayed(allocatorPurgeAfterViewRelease, 1500L);
    };

        /** Expand the IME window before showing the full-screen settings popup. */
    public void setSettingsWindowExpanded(boolean expanded) {
        setSettingsWindowExpanded(expanded, null);
    }

    /**
     * Wait for the IME decor to finish expanding before showing the settings popup.
     * This keeps the popup display-sized without racing the IME window layout.
     */
    public void setSettingsWindowExpanded(boolean expanded, Runnable afterExpanded) {
        settingsWindowExpanded = expanded;
        if (pendingSettingsExpansion != null) {
            idleHandler.removeCallbacks(pendingSettingsExpansion);
            pendingSettingsExpansion = null;
        }
        if (!expanded) {
            applyImeWindowHeight(false);
            return;
        }

        pendingSettingsExpansion = () -> {
            pendingSettingsExpansion = null;
            if (!settingsWindowExpanded) return;

            android.view.Window window = getWindow().getWindow();
            if (window == null) {
                if (afterExpanded != null) afterExpanded.run();
                return;
            }

            android.view.View decor = window.getDecorView();
            final int oldHeight = decor.getHeight();
            final boolean[] completed = {false};
            final android.view.View.OnLayoutChangeListener[] listener = new
                    android.view.View.OnLayoutChangeListener[1];
            Runnable complete = () -> {
                if (completed[0]) return;
                completed[0] = true;
                decor.removeOnLayoutChangeListener(listener[0]);
                if (afterExpanded != null) afterExpanded.run();
            };
            listener[0] = (view, left, top, right, bottom,
                           oldLeft, oldTop, oldRight, oldBottom) -> {
                if (bottom - top != oldHeight) {
                    decor.postOnAnimation(complete);
                }
            };
            decor.addOnLayoutChangeListener(listener[0]);

            applyImeWindowHeight(true);
            if (decor.getHeight() != oldHeight) {
                decor.postOnAnimation(complete);
            }
            decor.postDelayed(() -> decor.postOnAnimation(complete), 300L);
        };
        idleHandler.postDelayed(pendingSettingsExpansion, SETTINGS_WINDOW_EXPAND_DELAY_MS);
    }

    private void applyImeWindowHeight(boolean expanded) {
        android.view.Window window = getWindow().getWindow();
        if (window == null) return;
        window.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                expanded ? android.view.ViewGroup.LayoutParams.MATCH_PARENT
                        : android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    @Override
    public void onWindowHidden() {
        if (translationMode) exitTranslationMode(false);
        super.onWindowHidden();
        idleHandler.removeCallbacks(idleRelease);
        idleHandler.postDelayed(idleRelease, IDLE_RELEASE_DELAY_MS);
        inputWindowWasHidden = true;
        com.shiyu.sime.ime.candidates.CandidateMenu.dismissActive();
    }

    @Override
    public void onWindowShown() {
        super.onWindowShown();
        idleHandler.removeCallbacks(idleRelease);
        idleHandler.removeCallbacks(allocatorPurgeAfterViewRelease);
        scheduleTranslationResume();
        if (!inputWindowWasHidden) return;
        inputWindowWasHidden = false;
        if (preservePanelOnNextShow) {
            preservePanelOnNextShow = false;
            return;
        }
        if (inputView != null) inputView.resetTransientPanels();
        if (kernel != null) kernel.resetToDefault();
    }

    /** Called before opening the model manager so the settings panel survives the Activity switch. */
    public static void prepareModelManagerLaunch() {
        SimeService service = activeService;
        if (service != null) service.preservePanelOnNextShow = true;
    }

    /** Re-show the IME after the model manager Activity returns to the host editor. */
    public static void restoreImeAfterModelManager() {
        SimeService service = activeService;
        if (service != null) {
            service.requestShowSelf(android.view.inputmethod.InputMethod.SHOW_EXPLICIT);
        }
    }

    @Override
    public void onDestroy() {
        if (activeService == this) activeService = null;
        idleHandler.removeCallbacks(idleRelease);
        idleHandler.removeCallbacks(allocatorPurgeAfterViewRelease);
        idleHandler.removeCallbacks(resumeTranslation);
        if (clipboardWatcher != null) clipboardWatcher.stop();
        if (translationManager != null) translationManager.close();
        if (kernel != null) kernel.detach();
        if (engine != null) engine.stop();
        super.onDestroy();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // Persist pending learning when the system is under memory pressure.
        if (level >= TRIM_MEMORY_RUNNING_MODERATE) {
            if (engine != null) {
                engine.flushUserSentence();
                engine.releaseMemory();
            }
            if (kernel != null) {
                kernel.flushLearningWrites(500L);
                kernel.trimMemory();
            }
        }
    }

    private void applyPrefs() {
        SimePrefs prefs = new SimePrefs(this);
        kernel.setChineseLayout(prefs.getChineseLayout());
        kernel.setTraditionalEnabled(prefs.getTraditionalEnabled());
        kernel.setAutoSpaceEnglishWords(prefs.getAutoSpaceEnglishWords());
        boolean fuzzyPinyin = prefs.getFuzzyPinyinEnabled();
        int fuzzyPinyinCategoryMask = prefs.getFuzzyPinyinCategoryMask();
        FuzzyPinyinEngine.setEnabled(fuzzyPinyin);
        FuzzyPinyinEngine.setCategoryMask(fuzzyPinyinCategoryMask);
        SimeEngine.setFuzzyPinyinEnabled(fuzzyPinyin);
        SimeEngine.setFuzzyPinyinCategoryMask(fuzzyPinyinCategoryMask);
    }

    @Override
    public View onCreateInputView() {
        inputView = new InputView(this);
        InputKernel.Snapshot initialSnapshot = new InputKernel.Snapshot(
                new InputState(), java.util.Collections.emptyList(),
                java.util.Collections.emptyList(), "",
                KeyboardMode.CHINESE, kernel.getInitialChineseLayout(), "");
        inputView.attach(kernel, initialSnapshot);
        kernel.attach(this, inputView);
        inputView.setTranslationListener(() -> {
            if (translationMode) exitTranslationMode(false);
            else enterTranslationMode();
        });
        inputView.setOnHideRequest(() -> requestHideSelf(0));
        return inputView;
    }

    @Override
    public View onCreateCandidatesView() {
        translationPanel = new LiveTranslationPanel(this);
        translationPanel.setListener(new LiveTranslationPanel.Listener() {
            @Override public void onSourceTextChanged(String text, int start, int end) {
                onTranslationSourceChanged(text, start, end);
            }
            @Override public void onSourceSelectionChanged(int start, int end) {
                // Cursor changes affect where subsequent Sime commits are inserted.
            }
            @Override public void onLanguagesChanged(String source, String target) {
                if (translationManager == null) return;
                translationSourceGeneration++;
                translationResultSource = "";
                translationConfirmPending = false;
                translationManager.cancelPending();
                translationManager.setLanguages(source, target);
                scheduleLiveTranslation();
            }
            @Override public void onCloseRequested() {
                if (translationMode) exitTranslationMode(false);
            }
            @Override public void onRetryRequested() {
                if (translationMode) scheduleLiveTranslation();
            }
        });
        return translationPanel;
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && translationMode
                && translationPanel != null && translationPanel.handleSystemBack()) {
            systemBackConsumed = true;
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BACK
                && com.shiyu.sime.ime.candidates.CandidateMenu.dismissActive()) {
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BACK && inputView != null
                && inputView.handleSystemBack()) {
            systemBackConsumed = true;
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BACK && translationMode) {
            exitTranslationMode(false);
            systemBackConsumed = true;
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && systemBackConsumed) {
            systemBackConsumed = false;
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    public void onStartInput(EditorInfo attribute, boolean restarting) {
        super.onStartInput(attribute, restarting);
        // Pick up any layout change made in SettingsActivity since we last ran.
        applyPrefs();
        // First launch after install (or an earlier failed start): make
        // sure the engine is loading, instead of staying silent forever.
        if (engine != null) engine.ensureStarted(getApplicationContext());
        // Detect password / OTP-style fields. While focused there:
        //   - clipboard watcher pauses (don't capture pasted secrets)
        //   - prediction is suppressed (avoid leaking previous-context
        //     suggestions into a sensitive field)
        boolean privateField = isPrivateField(attribute);
        if (clipboardWatcher != null) clipboardWatcher.setPaused(privateField);
        if (kernel != null) kernel.setPrivateField(privateField);
        if (kernel != null) kernel.onStartInput();
    }

    @Override
    public void onFinishInput() {
        if (translationMode) exitTranslationMode(false);
        super.onFinishInput();
        if (clipboardWatcher != null) clipboardWatcher.setPaused(false);
        if (kernel != null) kernel.setPrivateField(false);
        if (kernel != null) kernel.onFinishInput();
    }

    private static boolean isPrivateField(EditorInfo info) {
        if (info == null) return false;
        // Apps / autofill providers can opt out of personalized learning
        // explicitly. Honor that flag wherever Android sets it.
        if ((info.imeOptions & EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0) {
            return true;
        }
        int type = info.inputType;
        int cls = type & InputType.TYPE_MASK_CLASS;
        int variation = type & InputType.TYPE_MASK_VARIATION;
        if (cls == InputType.TYPE_CLASS_TEXT) {
            if (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD) {
                return true;
            }
        }
        if (cls == InputType.TYPE_CLASS_NUMBER
                && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) {
            return true;
        }
        return false;
    }

    // ===== InputKernel.Listener =====

    @Override
    public void onCommitText(String text) {
        if (translationMode && translationPanel != null) {
            translationPanel.insertAtSelection(text);
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        ic.commitText(text, 1);
    }

    @Override
    public void onDeleteBefore(int count) {
        if (translationMode && translationPanel != null) {
            for (int i = 0; i < Math.max(1, count); i++) {
                translationPanel.deleteBeforeSelection();
            }
            return;
        }
        // Route the keyboard's delete key through the same backspace action
        // used by the text-edit panel. This keeps selected-text deletion
        // and grapheme-aware deletion in one implementation.
        onEditAction("backspace");
    }

    private static int graphemeUnitsBefore(InputConnection ic, int graphemes) {
        // Pull a generous window before the cursor — enough to cover the
        // longest plausible ZWJ emoji sequence times `graphemes`.
        CharSequence before = ic.getTextBeforeCursor(64 * graphemes, 0);
        if (before == null || before.length() == 0) return graphemes;
        BreakIterator it = BreakIterator.getCharacterInstance();
        it.setText(before.toString());
        int boundary = before.length();
        for (int i = 0; i < graphemes; i++) {
            int prev = it.preceding(boundary);
            if (prev == BreakIterator.DONE) break;
            boundary = prev;
        }
        int deleted = before.length() - boundary;
        // Fallback to char-count if the buffer was empty / iterator did
        // nothing — never return 0 when the caller asked for a deletion.
        return deleted > 0 ? deleted : graphemes;
    }

    @Override
    public void onSendEnter() {
        if (translationMode) {
            confirmTranslation();
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER));
        ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER));
    }

    @Override
    public void onSetComposingText(String preedit) {
        if (translationMode) return;
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        if (preedit == null || preedit.isEmpty()) {
            ic.finishComposingText();
        } else {
            ic.setComposingText(preedit, 1);
        }
    }

    private void enterTranslationMode() {
        if (translationManager == null || inputView == null || translationPanel == null) return;
        InputConnection ic = getCurrentInputConnection();
        // Finalize any composition that existed before translation starts.
        // Collapse a host selection at its right edge so the translated preview
        // is inserted at the cursor instead of replacing pre-existing selected text.
        if (ic != null) {
            ic.finishComposingText();
            ExtractedTextRequest request = new ExtractedTextRequest();
            request.hintMaxChars = 100000;
            request.hintMaxLines = 10000;
            ExtractedText extracted = ic.getExtractedText(request, 0);
            if (extracted != null && extracted.selectionStart >= 0
                    && extracted.selectionEnd >= 0
                    && extracted.selectionStart != extracted.selectionEnd) {
                int cursor = extracted.startOffset
                        + Math.max(extracted.selectionStart, extracted.selectionEnd);
                ic.setSelection(cursor, cursor);
            } else {
                CharSequence selected = ic.getSelectedText(0);
                if (selected != null && selected.length() > 0) {
                    sendCursorKey(ic, KeyEvent.KEYCODE_DPAD_RIGHT, false);
                }
            }
        }
        translationMode = true;
        if (kernel != null) {
            kernel.setTranslationMode(true);
            kernel.clearInputComposition();
        }
        translationComposing = false;
        translationConfirmPending = false;
        translationResult = "";
        translationResultSource = "";
        translationSourceGeneration++;
        translationPanel.setSupportedLanguages(
                OnDeviceTranslationManager.getSupportedLanguages());
        translationPanel.setLanguages(
                translationManager.getSourceLanguage(),
                translationManager.getTargetLanguage());
        translationPanel.setSourceText("", 0);
        inputView.setTranslationMode(true);
        setCandidatesViewShown(true);
    }

    private void exitTranslationMode(boolean commitPreview) {
        if (!translationMode) return;
        if (translationManager != null) translationManager.releaseTranslator();
        InputConnection ic = getCurrentInputConnection();
        if (ic != null && translationComposing) {
            // Empty commit replaces only Sime's composing span, not surrounding host text.
            if (commitPreview && !translationResult.isEmpty()) {
                ic.commitText(translationResult, 1);
            } else {
                ic.commitText("", 1);
            }
        }
        translationMode = false;
        if (kernel != null) {
            kernel.setTranslationMode(false);
            kernel.clearInputComposition();
        }
        translationComposing = false;
        translationConfirmPending = false;
        translationResult = "";
        translationResultSource = "";
        translationSourceGeneration++;
        if (inputView != null) inputView.setTranslationMode(false);
        setCandidatesViewShown(false);
    }

    private void onTranslationSourceChanged(String text, int selectionStart, int selectionEnd) {
        if (!translationMode) return;
        translationSourceGeneration++;
        translationConfirmPending = false;
        if (translationManager != null) translationManager.cancelPending();
        scheduleLiveTranslation();
    }

    private void scheduleLiveTranslation() {
        if (!translationMode) return;
        if (translationPanel == null || translationPanel.getSourceText().trim().isEmpty()) {
            if (translationManager != null) translationManager.cancelPending();
            if (translationPanel != null) {
                translationPanel.setModelStatus("", false, false);
            }
            translationResult = "";
            translationResultSource = "";
            translationConfirmPending = false;
            clearTranslationPreview();
            return;
        }
        requestLiveTranslation();
    }

    private void requestLiveTranslation() {
        if (!translationMode || translationManager == null || translationPanel == null) return;
        final String source = translationPanel.getSourceText();
        if (source.trim().isEmpty()) {
            clearTranslationPreview();
            return;
        }
        final long generation = translationSourceGeneration;
        translationManager.translate(source, new OnDeviceTranslationManager.Callback() {
            @Override public void onStatus(String message, boolean busy, boolean retryable) {
                if (translationMode && generation == translationSourceGeneration
                        && translationPanel != null) {
                    translationPanel.setModelStatus(message, busy, retryable);
                }
            }

            @Override public void onTranslated(String translated) {
                if (!translationMode || generation != translationSourceGeneration
                        || translationPanel == null
                        || !source.equals(translationPanel.getSourceText())) return;
                translationPanel.setModelStatus("", false, false);
                translationResult = translated == null ? "" : translated;
                translationResultSource = source;
                InputConnection ic = getCurrentInputConnection();
                if (ic != null) {
                    if (translationResult.isEmpty()) {
                        if (translationComposing) ic.commitText("", 1);
                        translationComposing = false;
                    } else {
                        ic.setComposingText(translationResult, 1);
                        translationComposing = true;
                    }
                }
                if (translationConfirmPending) finishTranslationConfirmation();
            }

            @Override public void onFailure(Exception error) {
                if (!translationMode || generation != translationSourceGeneration) return;
                translationConfirmPending = false;
                android.widget.Toast.makeText(SimeService.this,
                        "翻译失败，请检查网络连接后重试", android.widget.Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void clearTranslationPreview() {
        if (!translationComposing) return;
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) ic.commitText("", 1);
        translationComposing = false;
    }

    private void confirmTranslation() {
        if (translationPanel == null || translationPanel.getSourceText().trim().isEmpty()) {
            exitTranslationMode(false);
            InputConnection ic = getCurrentInputConnection();
            if (ic != null) {
                ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER));
                ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER));
            }
            return;
        }
        if (translationResult.isEmpty()
                || !translationPanel.getSourceText().equals(translationResultSource)) {
            translationConfirmPending = true;
            scheduleLiveTranslation();
            return;
        }
        finishTranslationConfirmation();
    }

    private void finishTranslationConfirmation() {
        if (!translationMode) return;
        InputConnection ic = getCurrentInputConnection();
        if (ic != null && !translationResult.isEmpty()) {
            // commitText replaces the active composing span in place.
            ic.commitText(translationResult, 1);
        }
        translationComposing = false;
        translationMode = false;
        if (kernel != null) {
            kernel.setTranslationMode(false);
            kernel.clearInputComposition();
        }
        translationConfirmPending = false;
        translationResult = "";
        translationResultSource = "";
        translationSourceGeneration++;
        if (translationManager != null) translationManager.releaseTranslator();
        if (translationPanel != null) translationPanel.setSourceText("", 0);
        if (inputView != null) inputView.setTranslationMode(false);
        setCandidatesViewShown(false);
    }

    @Override
    public void onEditAction(String action) {
        if (action == null) return;
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        boolean select = action.endsWith("+s");
        String a = select ? action.substring(0, action.length() - 2) : action;
        switch (a) {
            case "select_on":
            case "select_off":
                selAnchor = -1; // re-anchor at the cursor on the next move
                return;
            case "cancel_selection": {
                CharSequence selected = ic.getSelectedText(0);
                if (selected != null && selected.length() > 0) {
                    // Collapse the active selection at its right edge.
                    sendCursorKey(ic, KeyEvent.KEYCODE_DPAD_RIGHT, false);
                }
                selAnchor = -1;
                return;
            }
            case "left": case "right": case "up": case "down":
            case "home": case "end":
                if (select) moveSelecting(ic, a);
                else sendCursorKey(ic, cursorKeyCode(a), false);
                return;
            case "selectall": ic.performContextMenuAction(android.R.id.selectAll); break;
            case "cut":   ic.performContextMenuAction(android.R.id.cut); break;
            case "copy":  ic.performContextMenuAction(android.R.id.copy); break;
            case "paste": ic.performContextMenuAction(android.R.id.paste); break;
            case "undo":  sendCtrlKey(ic, KeyEvent.KEYCODE_Z, false); break;
            case "redo":  sendCtrlKey(ic, KeyEvent.KEYCODE_Z, true); break;
            case "backspace": {
                // Let the target editor handle selected-text deletion as a
                // native delete-key event. Some WebView/Chrome editors lose
                // focus when an empty commitText replaces the selection.
                CharSequence selected = ic.getSelectedText(0);
                if (selected != null && selected.length() > 0) {
                    sendCursorKey(ic, KeyEvent.KEYCODE_DEL, false);
                } else {
                    ic.deleteSurroundingText(graphemeUnitsBefore(ic, 1), 0);
                }
                break;
            }
            default: break;
        }
    }

    /** Fixed end of the selection being extended in 选择 mode (-1 = unset). */
    private int selAnchor = -1;

    private static int cursorKeyCode(String a) {
        switch (a) {
            case "left":  return KeyEvent.KEYCODE_DPAD_LEFT;
            case "right": return KeyEvent.KEYCODE_DPAD_RIGHT;
            case "up":    return KeyEvent.KEYCODE_DPAD_UP;
            case "down":  return KeyEvent.KEYCODE_DPAD_DOWN;
            case "home":  return KeyEvent.KEYCODE_MOVE_HOME;
            default:      return KeyEvent.KEYCODE_MOVE_END;
        }
    }

    /**
     * 选择 mode, like Gboard: the selection starts where the cursor was
     * and grows/shrinks as the cursor keys move. Left/right/home/end are
     * computed from the editor's text and applied with setSelection, which
     * is exact in every editor that exposes its text. Up/down (which need
     * the editor's line layout) and editors that expose no text fall back
     * to a real Shift+key press.
     */
    private void moveSelecting(InputConnection ic, String a) {
        if (!a.equals("up") && !a.equals("down")) {
            ExtractedTextRequest req = new ExtractedTextRequest();
            req.hintMaxChars = 100000;
            req.hintMaxLines = 10000;
            ExtractedText et = ic.getExtractedText(req, 0);
            if (et != null && et.text != null && et.selectionStart >= 0
                    && et.selectionEnd >= 0) {
                int off = et.startOffset;
                int s = et.selectionStart + off;
                int e = et.selectionEnd + off;
                if (selAnchor < 0 || (selAnchor != s && selAnchor != e)) selAnchor = s;
                int active = (selAnchor == s) ? e : s;
                CharSequence t = et.text;
                int rel = Math.max(0, Math.min(t.length(), active - off));
                int next;
                switch (a) {
                    case "left":
                        next = rel > 0 ? Character.offsetByCodePoints(t, rel, -1) : 0;
                        break;
                    case "right":
                        next = rel < t.length()
                                ? Character.offsetByCodePoints(t, rel, 1) : t.length();
                        break;
                    case "home":
                        next = rel;
                        while (next > 0 && t.charAt(next - 1) != '\n') next--;
                        break;
                    default: // "end"
                        next = rel;
                        while (next < t.length() && t.charAt(next) != '\n') next++;
                        break;
                }
                ic.setSelection(selAnchor, next + off);
                return;
            }
        }
        shiftKeyMove(ic, cursorKeyCode(a));
    }

    /** Hardware-style Shift+key: press Shift, press the key, release both. */
    private static void shiftKeyMove(InputConnection ic, int keyCode) {
        int meta = KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
        long now = android.os.SystemClock.uptimeMillis();
        ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_SHIFT_LEFT, 0, meta));
        ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta));
        ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, meta));
        ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_SHIFT_LEFT, 0, 0));
    }

    private static void sendCursorKey(InputConnection ic, int keyCode, boolean shift) {
        int meta = shift ? (KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON) : 0;
        long now = android.os.SystemClock.uptimeMillis();
        ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta));
        ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, meta));
    }

    private static void sendCtrlKey(InputConnection ic, int keyCode, boolean shift) {
        int meta = KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON
                | (shift ? (KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON) : 0);
        long now = android.os.SystemClock.uptimeMillis();
        ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta));
        ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, meta));
    }
}
