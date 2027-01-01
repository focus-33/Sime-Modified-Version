package com.shiyu.sime.ime;

import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.util.AttributeSet;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupWindow;

import com.shiyu.sime.ime.candidates.CandidatesBar;
import com.shiyu.sime.ime.candidates.ExpandedCandidatesView;
import com.shiyu.sime.ime.engine.DecodeResult;
import com.shiyu.sime.ime.keyboard.KeyboardView;
import com.shiyu.sime.ime.keyboard.NumberKeyboardView;
import com.shiyu.sime.ime.keyboard.PickerPanelView;
import com.shiyu.sime.ime.keyboard.SimeKey;
import com.shiyu.sime.ime.keyboard.QwertyKeyboardView;
import com.shiyu.sime.ime.keyboard.SettingsKeyboardView;
import com.shiyu.sime.ime.keyboard.SymbolKeyboardView;
import com.shiyu.sime.ime.keyboard.T9KeyboardView;
import com.shiyu.sime.ime.theme.SimeTheme;
import com.shiyu.sime.ime.keyboard.FuzzyPinyinSettingsActivity;

import java.util.List;

/**
 * Top-level IME view: candidates bar + a single keyboard child that is
 * swapped whenever the keyboard mode changes. Observes kernel state and
 * renders it.
 */
public class InputView extends FrameLayout implements InputKernel.StateObserver {

    public interface TranslationListener {
        void onToggleRequested();
    }

    private LinearLayout keyboardContainer;
    private CandidatesBar candidatesBar;
    private TranslationListener translationListener;
    private KeyboardView currentKeyboard;
    private ExpandedCandidatesView expandedView;
    private InputKernel kernel;
    private com.shiyu.sime.ime.translation.LanguageModelManagerActivity modelManagerView;
    private FuzzyPinyinSettingsActivity fuzzyPinyinSettingsView;
    private PopupWindow settingsPagePopup;

    /** Selects the compact common-emoji panel for the next EMOJI mode build. */
    private boolean emojiCommonOnlyForNextBuild = false;
    /** [PD-V24] The candidate bar currently shows the quick emoji strip (opened by long-press 1). */
    private boolean quickEmojiPicker = false;
    private boolean lastPickerShown = false;

    /** Count a pick from the quick emoji strip so the strip stays ordered by use. */
    private void recordQuickEmojiUse(int idx) {
        if (!quickEmojiPicker || lastSnapshot == null || !lastSnapshot.inPunctuationPicker
                || lastSnapshot.candidates == null || idx < 0
                || idx >= lastSnapshot.candidates.size()) return;
        com.shiyu.sime.ime.data.EmojiStore.recordUse(
                getContext(), lastSnapshot.candidates.get(idx).text);
    }

    private KeyboardMode shownMode = null;
    private ChineseLayout shownLayout = null;
    private InputKernel.Snapshot lastSnapshot = null;
    /** When true, the keyboard slot is occupied by {@link #expandedView}. */
    private boolean expanded = false;
    /** [PD-V14] Delay between picking in the "more candidates" panel and closing it. */
    private static final long EXPANDED_CLOSE_DELAY_MS = 50;
    private boolean expandedCloseScheduled = false;
    private final Runnable expandedCloseRunnable = new Runnable() {
        @Override public void run() {
            expandedCloseScheduled = false;
            setExpanded(false);
        }
    };

    private void cancelExpandedClose() {
        expandedCloseScheduled = false;
        removeCallbacks(expandedCloseRunnable);
    }
    /** Service-supplied hide callback. The bar's ∨ idle button routes here. */
    private Runnable onHideRequest = () -> {};

    public InputView(Context context) {
        super(context);
        init();
    }

    public InputView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        SimeTheme theme = SimeTheme.fromContext(getContext());
        setBackgroundColor(theme.keyboardBackground);

        // Keep the keyboard's measured layout independent from the translation
        // overlay. Showing the overlay must not reduce or reposition the keys.
        keyboardContainer = new LinearLayout(getContext());
        keyboardContainer.setOrientation(LinearLayout.VERTICAL);
        // Preserve the historical bottom inset below the lowest key.
        keyboardContainer.setPadding(0, 0, 0, dp(28));
        addView(keyboardContainer, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP));

        candidatesBar = new CandidatesBar(getContext());
        // Tall enough to host the active 2-row layout (preedit on top
        // of the candidates row). Idle / settings modes use the same
        // height with center-vertical icons.
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, dp(52));
        keyboardContainer.addView(candidatesBar, cbLp);
    }

    public CandidatesBar getCandidatesBar() {
        return candidatesBar;
    }

    /** Show the settings page in the same full-screen floating window style. */
    private void showSettingsPage() {
        if (settingsPagePopup != null || !isAttachedToWindow()) return;

        SettingsKeyboardView settings = new SettingsKeyboardView(getContext());
        configureSettingsKeyboard(settings);

        DisplayMetrics display = getResources().getDisplayMetrics();
        settings.setTranslationX(display.widthPixels);
        PopupWindow popup = new PopupWindow(
                settings, display.widthPixels, display.heightPixels, true);
        popup.setBackgroundDrawable(new ColorDrawable(
                SimeTheme.fromContext(getContext()).keyboardBackground));
        popup.setOutsideTouchable(false);
        popup.setTouchable(true);
        popup.setClippingEnabled(false);
        popup.setOnDismissListener(() -> {
            if (settingsPagePopup == popup) settingsPagePopup = null;
            candidatesBar.setSettingsMode(false);
            if (getContext() instanceof com.shiyu.sime.SimeService) {
                ((com.shiyu.sime.SimeService) getContext())
                        .setSettingsWindowExpanded(false);
            }
            setVisibility(View.VISIBLE);
        });

        settingsPagePopup = popup;
        candidatesBar.setSettingsMode(true);
        Runnable showSettingsPopup = () -> {
            if (settingsPagePopup != popup || !isAttachedToWindow()) return;
            // Set the starting offset after the IME has expanded and immediately
            // before attaching the popup, so its first visible frame is off-screen.
            settings.setTranslationX(display.widthPixels);
            popup.showAtLocation(this, Gravity.TOP | Gravity.START, 0, 0);
            settings.postOnAnimation(() -> {
                if (settingsPagePopup == popup && popup.isShowing()) {
                    settings.animate().translationX(0f).setDuration(300L)
                            .setInterpolator(new android.view.animation.DecelerateInterpolator())
                            .start();
                }
            });
        };
        if (getContext() instanceof com.shiyu.sime.SimeService) {
            // Hide the keyboard panel before changing the IME window to full-screen.
            setVisibility(View.INVISIBLE);
            ((com.shiyu.sime.SimeService) getContext())
                    .setSettingsWindowExpanded(true, showSettingsPopup);
        } else {
            showSettingsPopup.run();
        }
    }

    private void closeSettingsPage() {
        PopupWindow popup = settingsPagePopup;
        if (popup != null && popup.isShowing()) {
            popup.dismiss();
        } else {
            settingsPagePopup = null;
            candidatesBar.setSettingsMode(false);
            if (getContext() instanceof com.shiyu.sime.SimeService) {
                ((com.shiyu.sime.SimeService) getContext())
                        .setSettingsWindowExpanded(false);
            }
            setVisibility(View.VISIBLE);
        }
    }

    private void configureSettingsKeyboard(SettingsKeyboardView settings) {
        settings.setOnLayoutChangedListener(picked -> kernel.setChineseLayout(picked));
        settings.setOnExitListener(this::closeSettingsPage);
        settings.setOnTraditionalChangedListener(enabled -> {
            kernel.setTraditionalEnabled(enabled);
            candidatesBar.setTraditionalActive(enabled);
        });
        settings.setOnOpenPanelListener(panelKey -> {
            if (SettingsKeyboardView.PANEL_TEXT_EDIT.equals(panelKey)) {
                closeSettingsPage();
                kernel.switchMode(KeyboardMode.TEXT_EDIT);
            } else if (SettingsKeyboardView.PANEL_LANGUAGE_MODELS.equals(panelKey)) {
                showLanguageModelManager();
            } else if (SettingsKeyboardView.PANEL_FUZZY_PINYIN_SETTINGS.equals(panelKey)) {
                showFuzzyPinyinSettings();
            }
        });
    }

    /** Show the fuzzy-pinyin settings in the same full-screen floating window style. */
    private void showFuzzyPinyinSettings() {
        if (fuzzyPinyinSettingsView != null) return;
        fuzzyPinyinSettingsView = new FuzzyPinyinSettingsActivity(
                getContext(), this, () -> fuzzyPinyinSettingsView = null);
        fuzzyPinyinSettingsView.start();
    }

    /** Show the language model manager in a floating window attached to the IME view. */
    private void showLanguageModelManager() {
        if (modelManagerView != null) return;
        modelManagerView = new com.shiyu.sime.ime.translation.LanguageModelManagerActivity(
                getContext(), this, () -> modelManagerView = null);
        modelManagerView.start();
    }

    /** [PD-V18] Connects candidate dragging to the bar, the panel and the kernel. */
    private final com.shiyu.sime.ime.candidates.CandidateDrag.Host dragHost =
            new com.shiyu.sime.ime.candidates.CandidateDrag.Host() {
        @Override public boolean canDrag() {
            return kernel != null && kernel.canTuneCandidates();
        }
        @Override public int indexAt(float x, float y) {
            int i = candidatesBar.indexAtRawPoint(x, y);
            if (i < 0 && expanded && expandedView != null) i = expandedView.indexAtRawPoint(x, y);
            return i;
        }
        @Override public boolean overExpandButton(float x, float y) {
            return !expanded && candidatesBar.isOverExpandButton(x, y);
        }
        @Override public void expandPanel() {
            if (!expanded) toggleExpanded();
        }
        @Override public int edgeDirection(float x, float y) {
            return (expanded && expandedView != null) ? expandedView.edgeDirection(x, y) : 0;
        }
        @Override public void pageScroll(int direction) {
            if (expanded && expandedView != null) expandedView.autoPage(direction);
        }
        @Override public void onMove(int from, int to) {
            if (kernel != null) kernel.onCandidateMove(from, to);
        }
        @Override public void previewMove(int from, int to) { showMovePreview(from, to); }
        @Override public void clearPreview() { resetMovePreview(); }
    };

    // ----- [PD-V18] live preview while a candidate is dragged -----

    private final java.util.List<View> previewViews = new java.util.ArrayList<>();

    private View candidateCell(int idx) {
        View v = candidatesBar.cellForIndex(idx);
        if (v == null && expandedView != null) v = expandedView.cellForIndex(idx);
        return v;
    }

    private void resetMovePreview() {
        for (View v : previewViews) {
            v.animate().cancel();
            v.setTranslationX(0f);
            v.setTranslationY(0f);
            v.setAlpha(1f);
        }
        previewViews.clear();
    }

    /**
     * No movement: the dragged candidate's own slot is dimmed, and the candidate under the finger
     * is blanked so the floating chip sits over an empty spot that shows where it would land.
     */
    private void showMovePreview(int from, int to) {
        resetMovePreview();
        View src = candidateCell(from);
        if (src != null) {
            src.setAlpha(0.25f);
            previewViews.add(src);
        }
        if (to < 0 || to == from) return;
        View target = candidateCell(to);
        if (target != null) {
            target.setAlpha(0f);
            previewViews.add(target);
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        com.shiyu.sime.ime.candidates.CandidateDrag.setHost(dragHost);
    }

    @Override protected void onDetachedFromWindow() {
        resetMovePreview();
        com.shiyu.sime.ime.candidates.CandidateDrag.clearHost(dragHost);
        super.onDetachedFromWindow();
    }

    public void attach(InputKernel kernel, InputKernel.Snapshot initialSnapshot) {
        this.kernel = kernel;
        com.shiyu.sime.ime.candidates.CandidateDrag.setHost(dragHost);
        this.lastSnapshot = initialSnapshot;
        candidatesBar.setListener(new CandidatesBar.Listener() {
            @Override public void onCandidateWordToChar(int idx) {
                kernel.onWordToCharCandidatePick(idx);
            }
            @Override public void onCandidateLongPress(int idx, View anchor) {
                showCandidateMenu(idx, anchor);
            }
            @Override public void onCandidatePick(int idx) {
                recordQuickEmojiUse(idx); // [PD-V24]
                kernel.onCandidatePick(idx);
            }
            @Override public void onEnglishLiteralCommit() { kernel.onEnglishLiteralCommit(); }
            @Override public void onSettingsClick() {
                showSettingsPage();
            }
            @Override public void onShortcutClick(String key) { handleShortcut(key); }
            @Override public void onTranslationClick() {
                if (translationListener != null) translationListener.onToggleRequested();
            }
            @Override public void onHideClick() { onHideRequest.run(); }
            @Override public void onExpandToggle() { toggleExpanded(); }
            @Override public void onSettingsBackClick() { onSettingsBack(); }
        });
        // Install initial keyboard.
        swapKeyboardIfNeeded(initialSnapshot);
    }

    public void setTranslationListener(TranslationListener listener) {
        translationListener = listener;
    }

    public void setTranslationMode(boolean active) {
        if (candidatesBar != null) candidatesBar.setTranslationActive(active);
    }

    public void setOnHideRequest(Runnable r) {
        this.onHideRequest = (r != null) ? r : () -> {};
    }

    /** Consume the hardware/system Back key while a temporary keyboard panel is open. */
    public boolean handleSystemBack() {
        if (fuzzyPinyinSettingsView != null) {
            fuzzyPinyinSettingsView.close();
            return true;
        }
        if (modelManagerView != null) {
            modelManagerView.close();
            return true;
        }
        if (settingsPagePopup != null) {
            closeSettingsPage();
            return true;
        }
        if (kernel == null) return false;
        // Back cancels either way of entering the temporary 以词定字 state.
        // Keep the decoded candidate list intact so the original first candidate is restored.
        if (lastSnapshot != null && lastSnapshot.wordToCharCandidateIndex >= 0) {
            kernel.cancelWordToCharSelection();
            return true;
        }
        // The idle-state 1 key can show either quick punctuation or quick emoji
        // candidates in the candidate bar. Dismiss the active picker without changing modes.
        if (lastSnapshot != null && lastSnapshot.inPunctuationPicker) {
            kernel.dismissPunctuationPickerPublic();
            return true;
        }
        if (currentKeyboard instanceof PickerPanelView) {
            return ((PickerPanelView) currentKeyboard).handleSystemBack();
        }
        if (!(currentKeyboard instanceof SettingsKeyboardView)
                && !isTemporaryBackPanel(currentKeyboard)) {
            return false;
        }
        if (currentKeyboard instanceof SettingsKeyboardView) {
            // Floating settings pages are handled above; Back here exits settings.
            onSettingsBack();
        } else {
            kernel.onKey(SimeKey.toBack());
        }
        return true;
    }

    /**
     * Clear view-local panels when the IME window returns from the background.
     * The kernel publishes the default Chinese snapshot separately; forcing
     * a keyboard rebuild here also discards nested settings/picker UI state.
     */
    public void resetTransientPanels() {
        cancelExpandedClose(); // [PD-V14]
        expanded = false;
        candidatesBar.setExpanded(false);
        removeExpandedView();
        if (expandedView != null) expandedView.resetMainScrollToTop();

        shownMode = null;
        shownLayout = null;
    }

    /**
     * Called when the user taps the ← icon on the candidates bar
     * while settings mode is active. The settings page exits to the previous keyboard.
     */
    private void onSettingsBack() {
        if (settingsPagePopup != null) {
            closeSettingsPage();
        } else if (currentKeyboard instanceof SettingsKeyboardView) {
            ((SettingsKeyboardView) currentKeyboard).goBack();
        } else if (isTemporaryBackPanel(currentKeyboard)) {
            // Sub-panel back: return to whatever the user came from
            // (typically CHINESE) by routing through TO_BACK like the
            // settings exit does.
            kernel.onKey(SimeKey.toBack());
        }
    }

    /** Panels that leave through the shared TO_BACK path (excluding settings navigation). */
    private boolean isTemporaryBackPanel(KeyboardView keyboard) {
        return keyboard instanceof NumberKeyboardView
                || keyboard instanceof SymbolKeyboardView
                || keyboard instanceof com.shiyu.sime.ime.keyboard.EmojiPanelView
                || keyboard instanceof com.shiyu.sime.ime.keyboard.TextEditKeyboardView
                || keyboard instanceof PickerPanelView;
    }

    @Override
    public void onStateChanged(InputKernel.Snapshot snap) {
        if (kernel == null) return;
        lastSnapshot = snap;
        // [PD-V24] forget the quick-emoji flag once the strip has closed
        if (lastPickerShown && !snap.inPunctuationPicker) quickEmojiPicker = false;
        lastPickerShown = snap.inPunctuationPicker;

        InputState state = snap.state;

        // If the buffer cleared (e.g., the user committed) while the
        // expanded grid was open, collapse back to the keyboard before
        // re-rendering anything.
        if (expanded && (state == null || state.isEmpty()) && !expandedCloseScheduled) { // [PD-V14]
            setExpanded(false);
        }

        candidatesBar.setQuickEmojiPickerMode(quickEmojiPicker);
        candidatesBar.render(snap);
        // Keep the translation shortcut available on every keyboard/picker panel.
        candidatesBar.setTranslationAvailable(true);

        if (expanded) {
            if (expandedView != null) {
                renderExpandedCandidates(snap);
                // CandidatesBar.render() posts its expanded clipping pass.
                // Refresh the grid after that pass so both surfaces use the
                // same first overflow index after every candidate-list update.
                post(() -> {
                    if (expanded && expandedView != null && lastSnapshot == snap) {
                        renderExpandedCandidates(snap);
                    }
                });
            }
            return;
        }

        swapKeyboardIfNeeded(snap);
        pushSnapshotIntoKeyboard(snap);
    }

    private void toggleExpanded() {
        if (kernel == null) return;
        // Don't expand into nothing.
        if (!expanded && (lastSnapshot == null
                || lastSnapshot.candidates == null
                || lastSnapshot.candidates.isEmpty())) {
            return;
        }
        setExpanded(!expanded);
    }

    private void setExpanded(boolean want) {
        cancelExpandedClose(); // [PD-V14]
        if (want == expanded) return;
        expanded = want;
        candidatesBar.setExpanded(expanded);
        if (expanded) {
            installExpandedView();
        } else {
            removeExpandedView();
            if (expandedView != null) expandedView.resetMainScrollToTop();
            // Force keyboard rebuild on the next swapKeyboardIfNeeded.
            shownMode = null;
            shownLayout = null;
            if (lastSnapshot != null) {
                candidatesBar.render(lastSnapshot);
                swapKeyboardIfNeeded(lastSnapshot);
                // The fresh keyboard (esp. T9's left strip) needs the
                // current pinyin-alt / mode state pushed into it — those
                // updates normally only happen inside onStateChanged, but
                // no state change has fired between expand and collapse.
                pushSnapshotIntoKeyboard(lastSnapshot);
            }
        }
    }

    private void pushSnapshotIntoKeyboard(InputKernel.Snapshot snap) {
        InputState state = snap.state;
        boolean stateActive = state != null && !state.isEmpty();
        if (currentKeyboard instanceof T9KeyboardView) {
            T9KeyboardView t9 = (T9KeyboardView) currentKeyboard;
            t9.setActive(stateActive, snap.pinyinAlts, firstDigitLetters(state));
            t9.setQuickPickerVisible(snap.inPunctuationPicker);
        }
        if (currentKeyboard instanceof QwertyKeyboardView) {
            QwertyKeyboardView qw = (QwertyKeyboardView) currentKeyboard;
            qw.setMode(snap.mode);
            qw.setActive(stateActive || !snap.englishBuffer.isEmpty());
        }
    }

    private void renderExpandedCandidates(InputKernel.Snapshot snap) {
        if (!expanded || expandedView == null || snap == null) return;
        expandedView.render(snap.candidates,
                snap.pinyinAlts,
                firstDigitLetters(snap.state),
                candidatesBar.getVisibleCandidateCount(),
                snap.wordToCharCandidateIndex);
    }

    private void installExpandedView() {
        if (currentKeyboard != null) {
            keyboardContainer.removeView(currentKeyboard);
            currentKeyboard = null;
        }
        if (expandedView == null) {
            expandedView = new ExpandedCandidatesView(getContext());
            expandedView.setListener(new ExpandedCandidatesView.Listener() {
                @Override public void onCandidatePick(int idx) {
                    // A manually selected word advances the composition to
                    // the next syllable. Its new candidate list must start at
                    // the top, regardless of the page viewed in the old list.
                    expandedView.resetMainScrollOnNextRender();
                    recordQuickEmojiUse(idx); // [PD-V24]
                    kernel.onCandidatePick(idx);
                    // [PD-V14] Close the panel 250 ms after the pick so the choice is seen.
                    cancelExpandedClose();
                    expandedCloseScheduled = true;
                    postDelayed(expandedCloseRunnable, EXPANDED_CLOSE_DELAY_MS);
                }
                @Override public void onCandidateWordToChar(int idx) {
                    kernel.onWordToCharCandidatePick(idx);
                }
                @Override public void onCandidateLongPress(int idx, View anchor) {
                    showCandidateMenu(idx, anchor);
                }
                @Override public void onPinyinAltPick(int idx) { kernel.onPinyinAltPick(idx); }
                @Override public void onBackspace() { kernel.onKey(SimeKey.backspace()); }
                @Override public void onFallbackLetter(char letter) { kernel.onFallbackLetterPick(letter); }
                @Override public void onCollapse() { setExpanded(false); }
            });
        }
        renderExpandedCandidates(lastSnapshot);
        // setExpanded(true) schedules the bar's clipping pass before this
        // callback; refresh the grid afterwards to align its starting index.
        post(() -> {
            if (expanded && expandedView != null) {
                renderExpandedCandidates(lastSnapshot);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, getKeyboardHeightPx());
        keyboardContainer.addView(expandedView, lp);
    }

    /** Toolbar shortcut: open (or leave, if already open) a panel / toggle 简繁. */
    private void handleShortcut(String key) {
        if (kernel == null) return;
        if ("language".equals(key)) {
            kernel.onKey(SimeKey.toggleLang());
            return;
        }
        if ("traditional".equals(key)) {
            com.shiyu.sime.ime.prefs.SimePrefs prefs =
                    new com.shiyu.sime.ime.prefs.SimePrefs(getContext());
            boolean next = !prefs.getTraditionalEnabled();
            prefs.setTraditionalEnabled(next);
            kernel.setTraditionalEnabled(next);
            candidatesBar.setTraditionalActive(next);
            return;
        }
        KeyboardMode target;
        switch (key) {
            case "clipboard": target = KeyboardMode.CLIPBOARD; break;
            case "textedit":  target = KeyboardMode.TEXT_EDIT; break;
            default: return;
        }
        if (shownMode == target) kernel.onKey(SimeKey.toBack());
        else kernel.switchMode(target);
    }

    /** Long-press menu on a candidate (升序/降序/屏蔽/更多). */
    private void showCandidateMenu(int idx, View anchor) {
        if (kernel == null || !kernel.canTuneCandidates()) return;
        com.shiyu.sime.ime.candidates.CandidateMenu.show(anchor,
                SimeTheme.fromContext(getContext()),
                action -> kernel.onCandidateAction(idx, action));
    }

    /**
     * Idle-time memory trim: drop the expanded candidate panel and its pooled cells / rows
     * (they only ever grow to the longest candidate list that was shown). It is rebuilt
     * on the next expansion. Does nothing while the panel is open.
     */
    public void releaseTransientViews() {
        if (expanded) return;
        if (expandedView != null) {
            if (expandedView.getParent() == keyboardContainer) keyboardContainer.removeView(expandedView);
            expandedView = null;
        }
        if (candidatesBar != null) candidatesBar.releaseTransientViews();
    }

    private void removeExpandedView() {
        if (expandedView != null && expandedView.getParent() == keyboardContainer) {
            keyboardContainer.removeView(expandedView);
        }
    }

    private String firstDigitLetters(InputState state) {
        if (state == null) return "";
        int i = state.lettersEnd;
        if (i >= state.buffer.length()) return "";
        return T9KeyboardView.lettersForDigit(state.buffer.charAt(i));
    }

    private void swapKeyboardIfNeeded(InputKernel.Snapshot snap) {
        if (kernel == null) return;
        KeyboardMode mode = snap.mode;
        ChineseLayout layout = snap.chineseLayout;
        if (mode == shownMode && layout == shownLayout && currentKeyboard != null) {
            return;
        }
        KeyboardView next = buildKeyboard(mode, layout);
        if (next == null) return;
        next.setOnKeyListener(kernel::onKey);
        // On the nine-key the expand (more) button sits over the centre of the
        // delete key: the right column is 0.9 of 5.0 width units, so its
        // centre is 9% of the width from the right edge.
        candidatesBar.setExpandAlignFraction(next instanceof T9KeyboardView ? 0.09f : 0f);
        if (next instanceof T9KeyboardView) {
            ((T9KeyboardView) next).setOnLeftStripListener(
                    new T9KeyboardView.OnLeftStripListener() {
                        @Override public void onPinyinAltPick(int index) {
                            kernel.onPinyinAltPick(index);
                        }
                        @Override public void onFallbackLetter(char letter) {
                            kernel.onFallbackLetterPick(letter);
                        }
                    });
            ((T9KeyboardView) next).setOnQuickPickerDismissListener(
                    kernel::dismissPunctuationPickerPublic);
            ((T9KeyboardView) next).setOnEmojiRequestListener(commonOnly -> {
                if (commonOnly) {
                    // [PD-V24] Long-press 1: the frequently used emoji appear in the candidate
                    // bar, like the short-press 1 punctuation strip, not as a whole panel.
                    quickEmojiPicker = true;
                    kernel.showQuickEmojiPicker(
                            com.shiyu.sime.ime.data.EmojiStore.getQuickAccess(getContext()));
                    return;
                }
                // The categorized emoji panel has been removed; only the T9 quick strip remains.
            });
        }
        if (next instanceof QwertyKeyboardView) {
            ((QwertyKeyboardView) next).setMode(mode);
        }
        if (next instanceof SettingsKeyboardView) {
            configureSettingsKeyboard((SettingsKeyboardView) next);
        }
        if (next instanceof PickerPanelView) {
            PickerPanelView pp = (PickerPanelView) next;
            pp.setListener(new PickerPanelView.Listener() {
                @Override public void onPick(String text) {
                    kernel.commitPanelText(text);
                }
                @Override public void onBack() {
                    kernel.onKey(SimeKey.toBack());
                }
            });
        }
        if (next instanceof com.shiyu.sime.ime.keyboard.EmojiPanelView) {
            com.shiyu.sime.ime.keyboard.EmojiPanelView emojiPanel =
                    (com.shiyu.sime.ime.keyboard.EmojiPanelView) next;
            emojiPanel.setListener(new com.shiyu.sime.ime.keyboard.EmojiPanelView.Listener() {
                @Override public void onPick(String emoji) {
                    kernel.commitPanelText(emoji);
                }
                @Override public void onBack() {
                    kernel.onKey(SimeKey.toBack());
                }
            });
        }
        if (currentKeyboard != null) {
            keyboardContainer.removeView(currentKeyboard);
        }
        currentKeyboard = next;
        LayoutParams lp = new LayoutParams(
                LayoutParams.MATCH_PARENT, getKeyboardHeightPx());
        keyboardContainer.addView(currentKeyboard, lp);
        shownMode = mode;
        shownLayout = layout;

        // All utility panels place Back in the rightmost (normally Hide) slot,
        // leaving the settings gear available on the left.
        candidatesBar.setSettingsMode(false);
        candidatesBar.setPanelBackAtRight(
                next instanceof SettingsKeyboardView || isTemporaryBackPanel(next));
        candidatesBar.setActiveShortcut(
                mode == KeyboardMode.CLIPBOARD ? "clipboard"
                : mode == KeyboardMode.TEXT_EDIT ? "textedit" : null);
        candidatesBar.setTraditionalActive(
                new com.shiyu.sime.ime.prefs.SimePrefs(getContext()).getTraditionalEnabled());
    }

    private KeyboardView buildKeyboard(KeyboardMode mode, ChineseLayout layout) {
        Context ctx = getContext();
        switch (mode) {
            case CHINESE:
                return (layout == ChineseLayout.T9)
                        ? new T9KeyboardView(ctx)
                        : new QwertyKeyboardView(ctx);
            case ENGLISH:  return new QwertyKeyboardView(ctx);
            case NUMBER:   return new NumberKeyboardView(ctx);
            case SYMBOL:   return new SymbolKeyboardView(ctx);
            case EMOJI: {
                boolean commonOnly = emojiCommonOnlyForNextBuild;
                emojiCommonOnlyForNextBuild = false;
                return new com.shiyu.sime.ime.keyboard.EmojiPanelView(ctx, commonOnly);
            }
            case SETTINGS: return new SettingsKeyboardView(ctx);
            case TEXT_EDIT: return new com.shiyu.sime.ime.keyboard.TextEditKeyboardView(ctx);
            case CLIPBOARD:
                return new PickerPanelView(ctx, PickerPanelView.Tab.CLIPBOARD);
        }
        return null;
    }

    private int dp(int v) {
        return (int) android.util.TypedValue.applyDimension(
                android.util.TypedValue.COMPLEX_UNIT_DIP,
                v, getResources().getDisplayMetrics());
    }

    /**
     * Keyboard area height (the part below the candidates bar).
     * Portrait keeps the historical 240dp baseline so the keys stay
     * the same size users are used to. Landscape caps at ~half the
     * screen height so the IME doesn't eat the visible content.
     */
    private int getKeyboardHeightPx() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int screenH = dm.heightPixels;
        int screenW = dm.widthPixels;
        boolean landscape = screenW > screenH;
        if (landscape) {
            return Math.min(dp(236), Math.round(screenH * 0.55f));
        }
        return dp(236);
    }
}
