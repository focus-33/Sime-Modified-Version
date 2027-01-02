package com.shiyu.sime.ime.candidates;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.style.BackgroundColorSpan;
import android.util.AttributeSet;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.shiyu.sime.ime.ChineseLayout;
import com.shiyu.sime.ime.InputKernel;
import com.shiyu.sime.ime.InputState;
import com.shiyu.sime.ime.KeyboardMode;
import com.shiyu.sime.ime.PinyinUtil;
import com.shiyu.sime.ime.engine.DecodeResult;
import com.shiyu.sime.ime.feedback.InputFeedbacks;
import com.shiyu.sime.ime.theme.SimeTheme;
import com.shiyu.sime.ime.theme.Typography;

import java.util.List;

/**
 * Candidate bar with two states.
 *
 * <p>Idle: {@code ⚙ ... ∨}. Active: {@code [preedit]  hanzi hanzi ...  ∨}.
 */
public class CandidatesBar extends FrameLayout {
    /**
     * Keep the horizontally scrolling strip bounded. The decoder can return
     * close to 200 T9 Layer-2 alternatives; binding all of them on every key
     * delays the next frame even though only a handful fit on screen. The
     * expanded candidate grid still receives the complete list.
     */
    private static final int MAX_STRIP_CANDIDATES = 24;
    /** Single-syllable T9 input uses the same bounded strip limit. */
    private static final int MAX_SINGLE_SYLLABLE_CANDIDATES = 24;

    /**
     * Single listener for all bar events. Default no-op methods so each
     * caller only overrides what it needs.
     */
    public interface Listener {
        default void onCandidatePick(int index) {}
        /** Candidate held for the T9 long-press interval, then released. */
        default void onCandidateWordToChar(int index) {}
        /** Candidate held for 800 ms; {@code anchor} is the cell view. */
        default void onCandidateLongPress(int index, View anchor) {}
        default void onSettingsClick() {}
        /** Toolbar shortcut: "traditional", "clipboard", "textedit", "language". */
        default void onShortcutClick(String key) {}
        default void onTranslationClick() {}
        default void onHideClick() {}
        default void onExpandToggle() {}
        default void onSettingsBackClick() {}
        /** English mode: tap on the highlighted "current word" cell —
         *  commits the English buffer literally. */
        default void onEnglishLiteralCommit() {}
    }

    private final SimeTheme theme;

    private LinearLayout idleView;
    private LinearLayout activeView;
    private TextView preeditView;
    private LinearLayout candidateContainer;
    private LockableHorizontalScrollView candidateScroll;
    private boolean expanded = false;

    /** HorizontalScrollView whose horizontal scrolling can be disabled
     *  per state. Children still receive touches (so candidate taps
     *  still register), only the scroll behavior is suppressed. */
    private static class LockableHorizontalScrollView extends HorizontalScrollView {
        boolean scrollLocked = false;
        LockableHorizontalScrollView(Context ctx) { super(ctx); }
        @Override
        public boolean onInterceptTouchEvent(android.view.MotionEvent ev) {
            if (scrollLocked) return false;
            return super.onInterceptTouchEvent(ev);
        }
        @Override
        public boolean onTouchEvent(android.view.MotionEvent ev) {
            if (scrollLocked) return false;
            return super.onTouchEvent(ev);
        }
    }
    private TextView expandToggleButton;
    /** Opaque backing layer that hides candidate text beneath the more button. */
    private View expandToggleBacking;
    /** Left settings shortcut; becomes Back only on the settings root/navigation stack. */
    private ImageView idleLeftButton;
    /** Rightmost idle toolbar button; becomes Back in clipboard/text-edit panels. */
    private ImageView idleRightButton;
    private final java.util.Map<String, View> shortcuts = new java.util.HashMap<>();
    private TextView languageShortcut;
    private TextView traditionalShortcut;
    private ImageView translationShortcut;
    /** Share of the bar width, measured from the right edge, where the expand button is centred (0 = at the edge). */
    private float expandAlignFraction = 0f;
    /**
     * 1-key symbol list: move all symbols this many dp to the left. The gap on
     * the left shrinks by this amount and the gap on the right grows by it, so
     * the symbols end up 2x this value closer to the left than before. Raise
     * it if "@" is still too far from the left border (keep it between 0 and 8).
     */
    private static final int PICKER_SHIFT_LEFT_DP = 4;
    /**
     * 1-key symbol list: while it is shown the (empty) pinyin line above it is
     * still there, which pushes the symbols towards the bottom. Move the
     * symbols up by this fraction of that empty line's height: 0 = unchanged,
     * 0.33 = one third (default), 0.5 = halfway, 1 = all the way up.
     */
    private static final float PICKER_RAISE_FRACTION = 0.42f;
    /** True while the 1-key symbol list is shown: spread the symbols evenly. */
    private boolean pickerMode = false;
    /** True when the shared picker strip is showing quick emojis rather than symbols. */
    private boolean quickEmojiPickerMode = false;
    private boolean languageEnglish = false;
    private String activeShortcut = null;
    private boolean traditionalOn = false;
    private boolean settingsMode = false;
    private boolean panelBackAtRight = false;

    private Listener listener = new Listener() {};

    /** Cached count of active candidates from the last render — used to
     *  restore visibility when collapsing the expanded grid (since the
     *  bar hides truncated cells while expanded, and no re-render
     *  happens on the collapse-only state change). */
    private int activeCandidateCount = 0;

    public CandidatesBar(Context context) {
        super(context);
        theme = SimeTheme.fromContext(context);
        init();
    }

    public CandidatesBar(Context context, AttributeSet attrs) {
        super(context, attrs);
        theme = SimeTheme.fromContext(context);
        init();
    }

    private void init() {
        setBackgroundColor(theme.barBackground);
        buildIdle();
        buildActive();
        showIdle();
    }

    private void buildIdle() {
        idleView = new LinearLayout(getContext());
        idleView.setOrientation(LinearLayout.HORIZONTAL);
        idleView.setGravity(Gravity.CENTER_VERTICAL);
        idleView.setPadding(dp(4), 0, dp(4), 0);

        idleLeftButton = iconImage(com.shiyu.sime.R.drawable.ic_toolbar_gear);
        InputFeedbacks.wireClick(idleLeftButton, () -> {
            if (settingsMode) listener.onSettingsBackClick();
            else listener.onSettingsClick();
        });
        addToIdle(idleLeftButton);

        // Shortcuts, in order, right after the settings gear.
        // The translation icon takes the former clipboard slot.
        addTraditionalShortcut();
        addTranslationShortcut();
        addShortcut("textedit", com.shiyu.sime.R.drawable.ic_toolbar_textedit);
        addLanguageShortcut();

        idleRightButton = iconImage(com.shiyu.sime.R.drawable.ic_toolbar_hide);
        InputFeedbacks.wireClick(idleRightButton, () -> {
            if (panelBackAtRight) listener.onSettingsBackClick();
            else listener.onHideClick();
        });
        addToIdle(idleRightButton);
        // Closing spacer so the space left over is shared evenly everywhere.
        idleView.addView(new View(getContext()), new LinearLayout.LayoutParams(0, 1, 1f));

        addView(idleView, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
    }

    private void buildActive() {
        // Two-row stack: a slim preedit row on top of the candidates
        // row. This way long pinyin no longer pushes the hanzi off the
        // visible bar — they live on independent rows.
        activeView = new LinearLayout(getContext());
        activeView.setOrientation(LinearLayout.VERTICAL);
        activeView.setPadding(dp(8), 0, dp(8), 0);

        // ===== Top row: preedit pinyin (left-aligned, small) =====
        preeditView = new TextView(getContext());
        preeditView.setTextSize(TypedValue.COMPLEX_UNIT_SP, Typography.BODY);
        preeditView.setTextColor(theme.preeditText);
        preeditView.setSingleLine(true);
        preeditView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        preeditView.setPadding(dp(4), dp(2), dp(8), 0);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        preeditView.setLayoutParams(pLp);
        activeView.addView(preeditView);

        // ===== Bottom row: full-width candidate viewport + overlay toggle =====
        // The toggle overlays the rightmost 18% in T9 mode. Candidate cells keep
        // their original horizontal positions underneath it; the first-character
        // boundary determines the final strip entry without shrinking/reflowing.
        FrameLayout bottomRow = new FrameLayout(getContext());
        LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        bottomRow.setLayoutParams(brLp);
        // [PD-V25] The symbol strip (1 key / long-press 1) is lifted by applyPickerRaise().
        // A parent clips its children to its own bounds by default, so the lifted part
        // above the row was cut off. Let the row (and the stack above it) draw outside.
        bottomRow.setClipChildren(false);
        bottomRow.setClipToPadding(false);
        activeView.setClipChildren(false);
        activeView.setClipToPadding(false);

        candidateScroll = new LockableHorizontalScrollView(getContext());
        candidateScroll.setHorizontalScrollBarEnabled(false);
        // The scroll view occupies the complete row. Its clip bounds preserve the
        // T9 3-key boundary while the overlay button remains above candidate text.
        candidateScroll.addOnLayoutChangeListener(
                (v, l, t, r, b, ol, ot, or, ob) -> updateCandidateClip());
        FrameLayout.LayoutParams sLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT);
        candidateScroll.setLayoutParams(sLp);
        candidateContainer = new LinearLayout(getContext());
        candidateContainer.setOrientation(LinearLayout.HORIZONTAL);
        // Pin candidates to the top of the bottom row so they hug the
        // preedit instead of vertically centering with a gap below it.
        candidateContainer.setGravity(Gravity.TOP);
        candidateScroll.addView(candidateContainer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT));
        bottomRow.addView(candidateScroll);

        FrameLayout.LayoutParams toggleLp = new FrameLayout.LayoutParams(
                dp(32), FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        // Cover candidate text beneath the more button without changing the
        // button itself or any function-key backgrounds in the expanded panel.
        expandToggleBacking = new View(getContext());
        expandToggleBacking.setBackgroundColor(theme.barBackground);
        bottomRow.addView(expandToggleBacking, new FrameLayout.LayoutParams(toggleLp));

        expandToggleButton = iconButton("∨");
        InputFeedbacks.wireClick(expandToggleButton, () -> listener.onExpandToggle());
        bottomRow.addView(expandToggleButton, toggleLp);

        activeView.addView(bottomRow);

        addView(activeView, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
    }

    /** Height of every toolbar glyph, and the touch padding around it. */
    private static final int BAR_ICON_DP = 28;
    private static final int BAR_TOUCH_PAD_DP = 11;

    /**
     * Toolbar icon. The icon drawables have a tight horizontal viewport, so
     * the view is exactly as wide as the glyph plus the touch padding. With
     * equal-weight spacers between all items (see {@link #addToIdle}) the
     * gap between neighbouring glyphs is the same everywhere, whatever the
     * glyph widths are.
     */
    private ImageView iconImage(int resId) {
        ImageView iv = new ImageView(getContext());
        iv.setColorFilter(theme.barForeground);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setClickable(true);
        iv.setFocusable(true);
        setIcon(iv, resId);
        return iv;
    }

    /** Set the drawable and size the view to the glyph's own width. */
    private void setIcon(ImageView iv, int resId) {
        iv.setImageResource(resId);
        android.graphics.drawable.Drawable d = iv.getDrawable();
        float aspect = (d != null && d.getIntrinsicHeight() > 0)
                ? (float) d.getIntrinsicWidth() / d.getIntrinsicHeight() : 1f;
        int pad = dp(BAR_TOUCH_PAD_DP);
        int vpad = Math.max(0, (dp(52) - dp(BAR_ICON_DP)) / 2);
        iv.setPadding(pad, vpad, pad, vpad);
        // Keep the button's width from its initial icon. Replacing Hide with
        // Back (or the settings gear with Back) must not resize this toolbar slot:
        // the weighted spacers would otherwise redistribute and shift every shortcut.
        android.view.ViewGroup.LayoutParams current = iv.getLayoutParams();
        int width = current != null
                ? current.width
                : Math.round(dp(BAR_ICON_DP) * aspect) + 2 * pad;
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                width, LinearLayout.LayoutParams.MATCH_PARENT);
        iv.setLayoutParams(lp);
    }

    /** Add an item to the idle row, preceded by a stretchy spacer. */
    private void addToIdle(View v) {
        View spacer = new View(getContext());
        idleView.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        idleView.addView(v);
    }

    private void addShortcut(final String key, int resId) {
        ImageView iv = iconImage(resId);
        InputFeedbacks.wireClick(iv, () -> listener.onShortcutClick(key));
        shortcuts.put(key, iv);
        addToIdle(iv);
    }

    /** Text-style toolbar cell (like 中/EN), sized to its text. */
    private TextView pairCell(final String key) {
        TextView tv = new TextView(getContext());
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        tv.setGravity(Gravity.CENTER);
        tv.setTextColor(theme.barForeground);
        tv.setIncludeFontPadding(false);
        tv.setClickable(true);
        tv.setFocusable(true);
        int pad = dp(BAR_TOUCH_PAD_DP);
        tv.setPadding(pad, 0, pad, 0);
        tv.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT));
        InputFeedbacks.wireClick(tv, () -> listener.onShortcutClick(key));
        addToIdle(tv);
        return tv;
    }

    /**
     * "left/right" with the active half in bold and the other half in
     * regular weight, so the cell shows which function is on.
     */
    private static void showPair(TextView tv, String left, String right, boolean leftActive) {
        String text = left + "/" + right;
        SpannableString ss = new SpannableString(text);
        int from = leftActive ? 0 : left.length() + 1;
        int to = leftActive ? left.length() : text.length();
        ss.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), from, to,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        tv.setText(ss);
    }

    private void addTraditionalShortcut() {
        traditionalShortcut = pairCell("traditional");
        showPair(traditionalShortcut, "简", "繁", !traditionalOn);
    }

    private void addTranslationShortcut() {
        translationShortcut = iconImage(com.shiyu.sime.R.drawable.ic_toolbar_translate);
        // This drawable is intentionally two-tone: keep the white G visible
        // on its dark tile and the dark translation glyph on the rear sheet.
        translationShortcut.setColorFilter(null);
        translationShortcut.setContentDescription("Translate with Google");
        InputFeedbacks.wireClick(translationShortcut,
                () -> listener.onTranslationClick());
        addToIdle(translationShortcut);
    }

    public void setTranslationActive(boolean active) {
        if (translationShortcut != null) {
            // Do not tint this two-tone icon; use opacity for active feedback.
            translationShortcut.setAlpha(active ? 0.72f : 1.0f);
        }
    }

    public void setTranslationAvailable(boolean available) {
        if (translationShortcut != null) {
            translationShortcut.setVisibility(available ? VISIBLE : GONE);
        }
    }

    private void addLanguageShortcut() {
        languageShortcut = pairCell("language");
        showPair(languageShortcut, "中", "EN", !languageEnglish);
    }

    private void refreshShortcutTints() {
        for (java.util.Map.Entry<String, View> e : shortcuts.entrySet()) {
            boolean on = e.getKey().equals(activeShortcut);
            View view = e.getValue();
            if (view instanceof ImageView) {
                ((ImageView) view).setColorFilter(
                        on ? theme.accentColor : theme.barForeground);
            }
        }
    }

    public void setLanguageMode(KeyboardMode mode) {
        // Utility panels are not language modes. Preserve the last real
        // Chinese/English input mode while one of those panels is displayed.
        if (mode != KeyboardMode.CHINESE && mode != KeyboardMode.ENGLISH) return;
        languageEnglish = (mode == KeyboardMode.ENGLISH);
        if (languageShortcut != null) {
            showPair(languageShortcut, "中", "EN", !languageEnglish);
        }
    }

    /** Keep quick emoji centered; the left shift is specific to the 1-key symbol strip. */
    public void setQuickEmojiPickerMode(boolean quickEmojiPickerMode) {
        if (this.quickEmojiPickerMode == quickEmojiPickerMode) return;
        this.quickEmojiPickerMode = quickEmojiPickerMode;
        applyPickerShift();
    }

    /** Highlight the shortcut whose panel is currently shown (or null). */
    public void setActiveShortcut(String key) {
        this.activeShortcut = key;
        refreshShortcutTints();
    }

    /** Reflect the simplified/traditional state on its shortcut. */
    public void setTraditionalActive(boolean on) {
        this.traditionalOn = on;
        if (traditionalShortcut != null) {
            showPair(traditionalShortcut, "简", "繁", !on);
        }
        refreshShortcutTints();
    }

    private TextView iconButton(String glyph) {
        TextView tv = new TextView(getContext());
        tv.setText(glyph);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, Typography.TITLE);
        tv.setTextColor(theme.barForeground);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(4), 0, dp(4), 0);
        tv.setClickable(true);
        tv.setFocusable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                dp(32), LinearLayout.LayoutParams.MATCH_PARENT);
        tv.setLayoutParams(lp);
        return tv;
    }

    public void render(InputKernel.Snapshot snap) {
        boolean pickerModeChanged = this.pickerMode != snap.inPunctuationPicker;
        boolean candidateListChanged = snap.candidates != lastRenderedCandidates;
        this.pickerMode = snap.inPunctuationPicker;
        applyPickerShift();
        InputState state = snap.state;
        List<DecodeResult> candidates = snap.candidates;
        boolean stateActive = (state != null) && !state.isEmpty();
        boolean hasCandidates = (candidates != null) && !candidates.isEmpty();
        if (state != null && state.buffer.length() >= 30
                && snap.mode == KeyboardMode.CHINESE) {
            int causeIndex = -1;
            StringBuilder sample = new StringBuilder();
            if (candidates != null) {
                for (int i = 0; i < candidates.size(); i++) {
                    DecodeResult r = candidates.get(i);
                    if ("原因".equals(r.text)) causeIndex = i;
                    if (i < 18) {
                        if (sample.length() > 0) sample.append(" | ");
                        sample.append(i).append(':').append(r.text);
                    }
                }
            }
            Log.d("SIME_DIAG_BAR", "buffer=" + state.buffer
                    + " count=" + (candidates == null ? 0 : candidates.size())
                    + " stripLimit=" + MAX_STRIP_CANDIDATES
                    + " causeIndex=" + causeIndex + " first=" + sample);
        }
        boolean hasEnglishInput = !snap.englishBuffer.isEmpty();
        boolean englishMode = snap.mode == KeyboardMode.ENGLISH;
        // Keep the right-edge button visible while composing T9 pinyin.
        // The weighted candidate scroll view is measured only up to the
        // button, with an additional end margin to prevent visual overlap.
        // Preserve the punctuation-picker and expanded-grid behavior.
        boolean showExpandToggle = !snap.inPunctuationPicker && !expanded;
        expandToggleButton.setVisibility(showExpandToggle ? VISIBLE : GONE);
        // The backing covers candidate text beneath the toggle in normal T9 mode.
        // It must disappear with the toggle so quick punctuation / emoji strips
        // can use the full candidate-bar width.
        if (expandToggleBacking != null) {
            expandToggleBacking.setVisibility(showExpandToggle ? VISIBLE : GONE);
        }
        setLanguageMode(snap.mode);
        if (stateActive || hasCandidates || hasEnglishInput) {
            showActive();
            if (englishMode) {
                // English mode: collapse into a single row. The typed
                // buffer (if any) becomes the highlighted first cell;
                // completion list uses the same single-row layout
                // but keeps the same single-row no-first-highlight style
                // for visual consistency. With preedit hidden, the
                // candidate row is the only row — vertically center it
                // instead of pinning to the top.
                preeditView.setVisibility(GONE);
                candidateContainer.setGravity(Gravity.CENTER_VERTICAL);
                populateCandidates(candidates, /*englishStyle=*/true,
                        hasEnglishInput ? snap.englishBuffer : null,
                        MAX_STRIP_CANDIDATES, -1);
            } else {
                preeditView.setVisibility(VISIBLE);
                if (snap.strokeInputMode) {
                    preeditView.setSingleLine(false);
                    preeditView.setEllipsize(null);
                    preeditView.setMaxLines(Integer.MAX_VALUE);
                } else {
                    preeditView.setSingleLine(true);
                    preeditView.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    preeditView.setMaxLines(1);
                }
                preeditView.setText(stateActive ? buildPreedit(snap, state) : "");
                // CN: pin candidates to top so they hug the preedit row.
                candidateContainer.setGravity(Gravity.TOP);
                populateCandidates(candidates, /*englishStyle=*/false, null,
                        isSingleT9Syllable(snap)
                                ? MAX_SINGLE_SYLLABLE_CANDIDATES
                                : MAX_STRIP_CANDIDATES,
                        snap.wordToCharCandidateIndex);
            }
        } else {
            showIdle();
        }
        if (pickerMode && (pickerModeChanged || candidateListChanged)) {
            post(this::layoutPickerCells);
        }
        if (pickerModeChanged) post(this::applyPickerRaise);
        // Re-rendering candidate cells makes recycled views visible again.
        // While expanded, retain only entries whose first character begins
        // within the fixed T9 boundary; the last retained word may extend right.
        if (expanded) {
            candidateScroll.post(this::hideCandidatesAfterFirstCharBoundary);
        }
    }

    private void showIdle() {
        idleView.setVisibility(VISIBLE);
        activeView.setVisibility(GONE);
    }

    private void showActive() {
        idleView.setVisibility(GONE);
        activeView.setVisibility(VISIBLE);
    }

    /**
     * Build the preedit display: committed hanzi (from selections) +
     * space + annotated remaining buffer. The "confirmed" prefix —
     * committed hanzi plus the buffer's already-picked pinyin region
     * (bufferLetters) — is wrapped in a {@link BackgroundColorSpan} so
     * the user can see what's been locked in vs what's still tentative.
     */
    private CharSequence buildPreedit(InputKernel.Snapshot snap, InputState state) {
        StringBuilder sb = new StringBuilder();
        String committed = state.committedText();
        if (!committed.isEmpty()) {
            sb.append(committed).append(' ');
        }
        // Stroke mode: show all frequency-ordered strokes mapped to the last key.
        // Keep committed text visible and retain the legacy key labels until the
        // stroke index has finished loading.
        if (snap.strokeInputMode) {
            if (snap.strokeKeyOptions != null && !snap.strokeKeyOptions.isEmpty()) {
                sb.append(snap.strokeKeyOptions);
            } else {
                final String legacyStrokeNames = "点横撇竖捺折提钩";
                for (int i = 0; i < state.buffer.length(); i++) {
                    char code = state.buffer.charAt(i);
                    if (code == '1') {
                        sb.append(' ').append('？');
                    } else {
                        int key = code - '2';
                        if (key >= 0 && key < legacyStrokeNames.length()) {
                            sb.append(legacyStrokeNames.charAt(key));
                        }
                    }
                }
            }
            return sb.toString();
        }
        int annotStart = sb.length();
        String units = snap.topUnits != null ? snap.topUnits : "";
        sb.append(annotateRemaining(state.remaining(),
                units != null ? units : ""));

        // Compute the highlight end index in the assembled string.
        // Two cases:
        //   - bufferLetters region is non-empty (user picked pinyin alts):
        //     extend the highlight from 0 through the committed hanzi,
        //     through the separator space, into the annotated portion
        //     until we've covered as many real chars as bufferLetters has,
        //     plus a trailing `'` if the next char is one.
        //   - bufferLetters is empty but committed is non-empty (only
        //     hanzi picks): highlight just the committed hanzi (no
        //     trailing space — avoids an isolated highlighted gap).
        int sel = state.selectedLength();
        int lettersEnd = state.lettersEnd;
        int bufferRealChars = 0;
        if (lettersEnd > sel) {
            bufferRealChars = PinyinUtil.countRealChars(
                    state.buffer.substring(sel, lettersEnd));
        }

        int hiEnd = 0;
        if (bufferRealChars > 0) {
            int realSeen = 0;
            int idx = annotStart;
            while (idx < sb.length() && realSeen < bufferRealChars) {
                if (sb.charAt(idx) != '\'') realSeen++;
                idx++;
            }
            // Pull a trailing '\'' into the highlight so the boundary
            // marker visually belongs to the locked-in region.
            if (idx < sb.length() && sb.charAt(idx) == '\'') idx++;
            hiEnd = idx;
        } else if (!committed.isEmpty()) {
            hiEnd = committed.length();
        }

        SpannableString out = new SpannableString(sb.toString());
        if (hiEnd > 0) {
            int bg = (theme.accentColor & 0x00FFFFFF) | 0x40000000;  // ~25% alpha
            out.setSpan(new BackgroundColorSpan(bg),
                    0, hiEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return out;
    }

    /**
     * Zip the raw remaining buffer with the decoder-returned pinyin
     * segmentation so that user-typed {@code '} boundaries stay visible
     * while T9 digits are replaced by their decoded pinyin letters.
     *
     * <p>For T9 input ({@code r} is a digit) the visible char comes
     * from {@code units} so the user sees pinyin instead of digits.
     * For QWERTY ({@code r} is already a letter) the user's typed
     * letter is preserved verbatim — units is only consulted for
     * separator insertions. This avoids cases like typing "hi" in
     * Qwerty getting rendered as "he" because the decoder happened
     * to return units = "he" for an unparseable input.
     *
     * <p>If {@code units} covers fewer real chars than {@code rem}
     * (legitimate partial decode, e.g. T9 input "7457" → top candidate
     * units "pi" only covers digits 7+4), the zip walks as far as
     * units allows and then falls through to append the leftover raw
     * chars verbatim. So "7457" with units "pi" renders as "pi57",
     * making it visually obvious which prefix the engine matched and
     * which suffix was unprocessable.
     */
    private static String annotateRemaining(String rem, String units) {
        if (units.isEmpty()) return rem;
        StringBuilder sb = new StringBuilder(rem.length() + units.length());
        int ri = 0;
        int ui = 0;
        while (ri < rem.length() && ui < units.length()) {
            char r = rem.charAt(ri);
            char u = units.charAt(ui);
            if (u == '\'' && r == '\'') {
                sb.append('\'');
                ri++;
                ui++;
            } else if (u == '\'') {
                sb.append('\'');
                ui++;
            } else if (r == '\'') {
                sb.append('\'');
                ri++;
            } else {
                // T9: r is a digit, u is the decoded letter — show u.
                // Qwerty: r is already a letter — preserve r as typed.
                sb.append(Character.isDigit(r) ? u : r);
                ri++;
                ui++;
            }
        }
        while (ri < rem.length()) sb.append(rem.charAt(ri++));
        while (ui < units.length()) sb.append(units.charAt(ui++));
        return sb.toString();
    }

    /**
     * Recycled view slots — each slot is a (candidate TextView, divider
     * View) pair appended in interleaved order so {@code candidateContainer}'s
     * child sequence stays {@code [cand0, div0, cand1, div1, …]}.
     * Shrinking just hides extra slots; growing appends new pairs at
     * the end. Avoids allocating ~20 views on every keystroke.
     */
    private final java.util.List<TextView> candidatePool = new java.util.ArrayList<>();
    private final java.util.List<View> dividerPool = new java.util.ArrayList<>();
    /** Encodes the click/long-press binding currently installed in each pooled cell. */
    private final java.util.List<Integer> boundClickTargets = new java.util.ArrayList<>();
    private List<DecodeResult> lastRenderedCandidates;
    private boolean lastRenderedPickerMode;

    private static boolean isSingleT9Syllable(InputKernel.Snapshot snap) {
        if (snap == null || snap.chineseLayout != ChineseLayout.T9
                || snap.state == null || !snap.state.selections.isEmpty()
                || snap.state.lettersEnd != 0 || snap.state.buffer.isEmpty()
                || snap.state.buffer.length() > 6
                || snap.state.buffer.indexOf('\'') >= 0) {
            return false;
        }
        for (InputKernel.PinyinAlt alt : snap.pinyinAlts) {
            if (alt != null && alt.digitCount == snap.state.buffer.length()
                    && alt.units != null && alt.units.indexOf('\'') < 0) {
                return true;
            }
        }
        return false;
    }

    private static void setPaddingIfChanged(View view, int left, int top, int right, int bottom) {
        if (view.getPaddingLeft() != left || view.getPaddingTop() != top
                || view.getPaddingRight() != right || view.getPaddingBottom() != bottom) {
            view.setPadding(left, top, right, bottom);
        }
    }

    /**
     * @param englishStyle when true, render with English-style fonts and
     *     suppress the Chinese first-cell bold-accent highlight. Used for
     *     both active English input (with {@code englishBuffer} set) and
     *     English completion candidates so the strip looks
     *     consistent.
     * @param englishBuffer when non-null and {@code englishStyle} is true,
     *     render a "current word" cell at index 0 (filled accent
     *     background) showing the buffer text; subsequent cells render
     *     the {@code candidates} list. Tap on cell 0 fires
     *     {@link Listener#onEnglishLiteralCommit()}; other cells fire
     *     {@link Listener#onCandidatePick} with the candidate index
     *     (offset adjusted).
     */
    private void populateCandidates(List<DecodeResult> candidates,
                                    boolean englishStyle,
                                    String englishBuffer,
                                    int stripLimit,
                                    int selectedCandidateIndex) {
        boolean hasBufferCell = englishStyle && englishBuffer != null
                && !englishBuffer.isEmpty();
        int candCount = candidates == null
                ? 0 : Math.min(candidates.size(), stripLimit);
        int totalCells = candCount + (hasBufferCell ? 1 : 0);
        this.activeCandidateCount = totalCells;
        // Symbol list (1 key): spread the symbols over the whole row so the
        // gaps to the left and right borders are equal.
        if (candidateScroll.isFillViewport() != pickerMode) {
            candidateScroll.setFillViewport(pickerMode);
        }
        android.view.ViewGroup.LayoutParams cLp = candidateContainer.getLayoutParams();
        int desiredWidth = pickerMode ? LinearLayout.LayoutParams.MATCH_PARENT
                : LinearLayout.LayoutParams.WRAP_CONTENT;
        if (cLp != null && cLp.width != desiredWidth) {
            cLp.width = desiredWidth;
            candidateContainer.setLayoutParams(cLp);
        }
        for (int i = 0; i < candidateContainer.getChildCount(); i++) {
            View child = candidateContainer.getChildAt(i);
            android.view.ViewGroup.LayoutParams cl = child.getLayoutParams();
            if (cl instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams ll = (LinearLayout.LayoutParams) cl;
                float w = (pickerMode && child instanceof TextView) ? 1f : 0f;
                if (ll.weight != w) { ll.weight = w; child.setLayoutParams(ll); }
            }
        }
        // A genuinely new candidate list starts from the first item. Repeated
        // state publishes that reuse the same list do not force the strip back
        // to the beginning while the user is scrolling it.
        if (candidates != lastRenderedCandidates || pickerMode != lastRenderedPickerMode) {
            resetCandidateScroll();
        }
        lastRenderedCandidates = candidates;
        lastRenderedPickerMode = pickerMode;

        // Grow the pool to cover the current candidate count. New
        // entries are appended in pair order (candidate then divider)
        // so the container's child order remains interleaved.
        while (candidatePool.size() < totalCells) {
            TextView tv = new TextView(getContext());
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, Typography.TITLE);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(12), dp(1), dp(12), dp(1));
            tv.setClickable(true);
            tv.setFocusable(true);
            // New cells must receive picker weight on their first render too.
            // The existing-cell weight pass above runs before this pool grows.
            LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    pickerMode ? 1f : 0f);
            candidateContainer.addView(tv, tvLp);
            candidatePool.add(tv);
            boundClickTargets.add(Integer.MIN_VALUE);

            View divider = new View(getContext());
            divider.setBackgroundColor(Color.argb(40,
                    Color.red(theme.dividerColor),
                    Color.green(theme.dividerColor),
                    Color.blue(theme.dividerColor)));
            LinearLayout.LayoutParams dLp =
                    new LinearLayout.LayoutParams(dp(1), dp(22));
            dLp.gravity = Gravity.CENTER_VERTICAL;
            candidateContainer.addView(divider, dLp);
            dividerPool.add(divider);
        }

        // Bind visible slots; hide extras from previous longer renders.
        for (int i = 0; i < candidatePool.size(); i++) {
            TextView tv = candidatePool.get(i);
            View div = dividerPool.get(i);
            if (i < totalCells) {
                if (hasBufferCell && i == 0) {
                    // Synthetic "current word" cell: inline text-only
                    // BackgroundColorSpan (~25% alpha accent), matching
                    // the pinyin-segment highlight style in buildPreedit.
                    // Tapping commits the literal buffer.
                    int tint = (theme.accentColor & 0x00FFFFFF) | 0x40000000;
                    if (boundClickTargets.get(i) != -2
                            || !android.text.TextUtils.equals(tv.getText(), englishBuffer)) {
                        SpannableString span = new SpannableString(englishBuffer);
                        span.setSpan(new BackgroundColorSpan(tint),
                                0, span.length(),
                                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                        tv.setText(span);
                    }
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, Typography.TITLE);
                    tv.setTextColor(theme.candidateText);
                    tv.setTypeface(null, Typeface.NORMAL);
                    if (!pickerMode) {
                        setPaddingIfChanged(tv, dp(12), dp(1), dp(12), dp(1));
                    }
                    tv.setBackground(null);
                    tv.setTag(null); // [PD-V18] not a draggable candidate
                    if (boundClickTargets.get(i) != -2) {
                        InputFeedbacks.wireClick(tv,
                                () -> listener.onEnglishLiteralCommit());
                        tv.setOnTouchListener(null);
                        boundClickTargets.set(i, -2);
                    }
                } else {
                    int candIdx = hasBufferCell ? (i - 1) : i;
                    final int idx = candIdx;
                    DecodeResult c = candidates.get(candIdx);
                    tv.setTag(englishStyle ? null : Integer.valueOf(idx)); // [PD-V18]
                    int clickTarget = englishStyle ? -100000 - idx : idx;
                    boolean bindingChanged = boundClickTargets.get(i) != clickTarget;
                    if (bindingChanged || !android.text.TextUtils.equals(tv.getText(), c.text)) {
                        tv.setText(c.text);
                    }
                    tv.setBackground(null);
                    // Keep the computed even spacing while the symbol picker
                    // is active; normal candidates use the standard padding.
                    if (!pickerMode) {
                        setPaddingIfChanged(tv, dp(12), dp(1), dp(12), dp(1));
                    }
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, Typography.TITLE);
                    if (englishStyle) {
                        // English completion candidates: no first-cell
                        // bold-accent highlight (no "selected suggestion"
                        // pattern in English IME convention).
                        tv.setTextColor(theme.candidateText);
                        tv.setTypeface(null, Typeface.NORMAL);
                    } else {
                        if (candIdx == selectedCandidateIndex ||
                                (selectedCandidateIndex < 0 && candIdx == 0)) {
                            tv.setTextColor(theme.candidateHighlight);
                            tv.setTypeface(null, Typeface.BOLD);
                        } else {
                            tv.setTextColor(theme.candidateText);
                            tv.setTypeface(null, Typeface.NORMAL);
                        }
                    }
                    if (bindingChanged) {
                        InputFeedbacks.wireClick(tv, () -> listener.onCandidatePick(idx));
                        if (englishStyle) {
                            tv.setOnTouchListener(null);
                        } else {
                            // [PD-V18] hold to drag, or keep holding for the menu
                            CandidateDrag.attach(tv, idx,
                                    () -> listener.onCandidateWordToChar(idx),
                                    () -> listener.onCandidateLongPress(idx, tv));
                        }
                        boundClickTargets.set(i, clickTarget);
                    }
                }
                tv.setVisibility(VISIBLE);
                // Last visible slot hides its trailing divider so the
                // bar doesn't end with a stray vertical line.
                div.setVisibility(i < totalCells - 1 ? VISIBLE : GONE);
            } else {
                tv.setVisibility(GONE);
                div.setVisibility(GONE);
            }
        }
    }

    /**
     * Drop the candidate strip's grow-only recycled cells during idle memory trim.
     * The container itself remains attached; the next render recreates only the
     * cells needed for the current candidate list.
     */
    public void releaseTransientViews() {
        if (candidateContainer == null) return;
        candidateContainer.removeAllViews();
        candidatePool.clear();
        dividerPool.clear();
        boundClickTargets.clear();
        lastRenderedCandidates = null;
        lastRenderedPickerMode = false;
        activeCandidateCount = 0;
        if (candidateScroll != null) candidateScroll.scrollTo(0, 0);
    }

    /** [PD-V18] Candidate index under a screen point, or -1. */
    public int indexAtRawPoint(float x, float y) {
        for (TextView tv : candidatePool) {
            if (tv.getVisibility() != VISIBLE || !(tv.getTag() instanceof Integer)) continue;
            if (CandidateDrag.containsRaw(tv, x, y)) return (Integer) tv.getTag();
        }
        return -1;
    }

    /** [PD-V18] The visible cell showing candidate {@code idx}, or null. */
    public View cellForIndex(int idx) {
        for (TextView tv : candidatePool) {
            if (tv.getVisibility() == VISIBLE && tv.getTag() instanceof Integer
                    && (Integer) tv.getTag() == idx) return tv;
        }
        return null;
    }

    /** [PD-V18] True when the point is over the visible ∨ (more candidates) button. */
    public boolean isOverExpandButton(float x, float y) {
        return expandToggleButton != null
                && expandToggleButton.getVisibility() == VISIBLE
                && CandidateDrag.containsRaw(expandToggleButton, x, y);
    }

    public void setListener(Listener l) {
        this.listener = (l != null) ? l : new Listener() {};
    }

    /**
     * Toggle the bar between normal mode (left icon = ⚙ → opens
     * settings) and settings mode (left icon = ← → pops one settings
     * layer / exits). Forces idle layout because the active candidate
     * view is meaningless inside settings.
     */
    public void setSettingsMode(boolean inSettings) {
        if (this.settingsMode == inSettings) return;
        this.settingsMode = inSettings;
        if (idleLeftButton != null) {
            setIcon(idleLeftButton, inSettings
                    ? com.shiyu.sime.R.drawable.ic_toolbar_back
                    : com.shiyu.sime.R.drawable.ic_toolbar_gear);
        }
    }

    /**
     * In clipboard and text-edit panels, move Back to the rightmost toolbar slot
     * (normally Hide) and restore the settings gear at the left.
     */
    public void setPanelBackAtRight(boolean enabled) {
        if (this.panelBackAtRight == enabled) return;
        this.panelBackAtRight = enabled;
        if (idleRightButton != null) {
            setIcon(idleRightButton, enabled
                    ? com.shiyu.sime.R.drawable.ic_toolbar_back
                    : com.shiyu.sime.R.drawable.ic_toolbar_hide);
        }
    }

    /**
     * Centre the expand (more) button over a keyboard column: its centre is
     * {@code fraction} of the bar width away from the right edge. The nine-key
     * keyboard passes the centre of its delete key; 0 keeps it at the edge.
     */
    public void setExpandAlignFraction(float fraction) {
        this.expandAlignFraction = fraction;
        applyExpandAlignment();
    }

    private void applyExpandAlignment() {
        if (expandToggleButton == null || expandToggleBacking == null || getWidth() <= 0) return;
        android.view.ViewGroup.LayoutParams raw = expandToggleButton.getLayoutParams();
        android.view.ViewGroup.LayoutParams backingRaw = expandToggleBacking.getLayoutParams();
        if (!(raw instanceof FrameLayout.LayoutParams)
                || !(backingRaw instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) raw;
        FrameLayout.LayoutParams backingLp = (FrameLayout.LayoutParams) backingRaw;
        // The button overlays the candidate viewport; a negative right margin
        // reaches the bar's outer edge despite activeView's horizontal padding.
        int inset = activeView != null ? activeView.getPaddingRight() : 0;
        int width = expandAlignFraction > 0f
                ? Math.round(getWidth() * expandAlignFraction * 2f) : dp(32);
        int margin = expandAlignFraction > 0f ? -inset : 0;
        if (lp.rightMargin != margin || lp.width != width) {
            lp.rightMargin = margin;
            lp.width = width;
            expandToggleButton.setLayoutParams(lp);
        }
        if (backingLp.rightMargin != margin || backingLp.width != width) {
            backingLp.rightMargin = margin;
            backingLp.width = width;
            expandToggleBacking.setLayoutParams(backingLp);
        }
        updateCandidateClip();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        applyExpandAlignment();
        post(this::layoutPickerCells);
        post(this::applyPickerRaise);
    }

    /** Lift the symbol list into the empty pinyin line above it (see PICKER_RAISE_FRACTION). */
    private void applyPickerRaise() {
        if (candidateScroll == null || preeditView == null) return;
        float rise = pickerMode ? preeditView.getHeight() * PICKER_RAISE_FRACTION : 0f;
        if (candidateScroll.getTranslationY() != -rise) {
            candidateScroll.setTranslationY(-rise);
        }
        updateCandidateClip();
    }

    /**
     * Clip the candidate scroll view to its full viewport and allow it to draw upward
     * by the lifted height, so the raised symbol strip is not cut off at the top.
     * In T9 mode the overlay button, not this clip, obscures the right-hand area.
     */
    private void updateCandidateClip() {
        if (candidateScroll == null || candidateScroll.getWidth() <= 0) return;
        int up = pickerMode ? (int) Math.ceil(Math.abs(candidateScroll.getTranslationY())) : 0;
        // Keep the full viewport drawable: in collapsed T9 mode the overlay button
        // itself hides the right-hand portion. In expanded mode that same portion
        // becomes available to reveal the retained final candidate while scrolling.
        candidateScroll.setClipBounds(new android.graphics.Rect(
                0, -up, candidateScroll.getWidth(), candidateScroll.getHeight()));
    }

    /** First-character boundary at the right edge of the 3 key (DEF). */
    private int candidateBoundaryRight() {
        if (candidateScroll == null || candidateScroll.getWidth() <= 0) return 0;
        if (pickerMode || expandAlignFraction <= 0f || getWidth() <= 0) {
            return candidateScroll.getWidth();
        }
        int[] barLoc = new int[2];
        int[] scrollLoc = new int[2];
        getLocationOnScreen(barLoc);
        candidateScroll.getLocationOnScreen(scrollLoc);
        int threeKeyRight = Math.round(getWidth() * (1f - 2f * expandAlignFraction));
        return Math.max(0, Math.min(candidateScroll.getWidth(),
                threeKeyRight - (scrollLoc[0] - barLoc[0])));
    }

    private void applyPickerShift() {
        if (activeView == null) return;
        int shift = pickerMode && !quickEmojiPickerMode
                ? Math.min(dp(8), dp(PICKER_SHIFT_LEFT_DP)) : 0;
        int left = dp(8) - shift;
        int right = dp(8) + shift;
        if (activeView.getPaddingLeft() != left || activeView.getPaddingRight() != right) {
            activeView.setPadding(left, 0, right, 0);
            applyExpandAlignment(); // [PD-V26] padding changed: keep the button edge-aligned
        }
    }

    /**
     * Symbol list (1 key): the symbols have 12dp of padding on each side by
     * default, which makes ten of them wider than the screen, so the list
     * starts far from the left edge but its last symbol ends up against the
     * right edge. Shrink the side padding just enough for all symbols to fit,
     * then the weights spread what is left evenly: the first and the last
     * symbol end up the same distance from their borders.
     */
    private void layoutPickerCells() {
        if (!pickerMode || candidateContainer == null) return;
        int avail = getWidth() - dp(16); // activeView has 8dp on each side
        if (avail <= 0) return;
        int cellCount = 0;
        int dividers = 0;
        float textSum = 0f;
        for (int i = 0; i < candidateContainer.getChildCount(); i++) {
            View child = candidateContainer.getChildAt(i);
            if (child.getVisibility() == GONE) continue;
            if (child instanceof TextView) {
                TextView tv = (TextView) child;
                cellCount++;
                textSum += tv.getPaint().measureText(tv.getText().toString());
            } else {
                dividers += Math.max(1, child.getLayoutParams() != null
                        && child.getLayoutParams().width > 0
                        ? child.getLayoutParams().width : dp(1));
            }
        }
        if (cellCount == 0) return;
        float pad = (avail - textSum - dividers) / (2f * cellCount);
        int p = Math.round(Math.max(dp(2), Math.min(dp(12), pad)));
        for (int i = 0; i < candidateContainer.getChildCount(); i++) {
            View child = candidateContainer.getChildAt(i);
            if (child instanceof TextView && child.getVisibility() != GONE) {
                TextView tv = (TextView) child;
                if (tv.getPaddingLeft() != p || tv.getPaddingRight() != p) {
                    tv.setPadding(p, tv.getPaddingTop(), p, tv.getPaddingBottom());
                }
            }
        }
    }

    /** Scroll the candidate strip back to its first candidate. */
    private void resetCandidateScroll() {
        if (candidateScroll == null) return;
        candidateScroll.scrollTo(0, 0);
        // Again after layout: the container was just re-bound and the
        // scroll view may clamp or keep the previous offset until then.
        candidateScroll.post(() -> candidateScroll.scrollTo(0, 0));
    }

    /**
     * Reflect the expanded/collapsed state. The bar keeps showing
     * preedit + hanzi candidates in both states — the user can quick-
     * pick from the bar while also browsing the full grid below.
     * The toggle button (∨) is hidden when expanded because the
     * ExpandedCandidatesView's right column has its own 返回 button.
     */
    public void setExpanded(boolean expanded) {
        this.expanded = expanded;
        // Keep the original strip layout and allow horizontal scrolling while
        // expanded. Only candidates whose first character starts to the right
        // of the 3-key boundary move to the grid; the final in-strip word may
        // extend underneath the overlay and can be scrolled fully into view.
        if (candidateScroll != null) {
            candidateScroll.scrollLocked = false;
            if (expanded) {
                candidateScroll.scrollTo(0, 0);
                candidateScroll.post(this::hideCandidatesAfterFirstCharBoundary);
            } else {
                restoreCandidateVisibility();
            }
        }
        if (expandToggleButton == null) return;
        expandToggleButton.setText(expanded ? "∧" : "∨");
        expandToggleButton.setVisibility(expanded ? GONE : VISIBLE);
        if (expandToggleBacking != null) {
            expandToggleBacking.setVisibility(expanded ? GONE : VISIBLE);
        }
    }

    /** Re-show all strip cells that were active in the last render. */
    private void restoreCandidateVisibility() {
        int n = activeCandidateCount;
        for (int i = 0; i < candidatePool.size(); i++) {
            TextView tv = candidatePool.get(i);
            tv.setVisibility(i < n ? VISIBLE : GONE);
            if (i < dividerPool.size()) {
                View div = dividerPool.get(i);
                // Trailing divider on the last visible cell stays GONE.
                div.setVisibility(i < n - 1 ? VISIBLE : GONE);
            }
        }
    }

    /** Hide strip entries whose first text character starts beyond the T9
     *  3-key right edge. The last retained cell is deliberately not clipped
     *  at its own right edge, so it can extend under the overlay and scroll. */
    private void hideCandidatesAfterFirstCharBoundary() {
        if (candidateScroll == null || candidateContainer == null) return;
        int clipRight = candidateBoundaryRight();
        if (clipRight <= 0) return;
        int lastVisible = -1;
        for (int i = 0; i < candidatePool.size(); i++) {
            TextView tv = candidatePool.get(i);
            boolean keep = i < activeCandidateCount
                    && tv.getLeft() + tv.getPaddingLeft() <= clipRight;
            tv.setVisibility(keep ? VISIBLE : GONE);
            if (i < dividerPool.size()) {
                dividerPool.get(i).setVisibility(keep ? VISIBLE : GONE);
            }
            if (keep) lastVisible = i;
        }
        if (lastVisible >= 0 && lastVisible < dividerPool.size()) {
            dividerPool.get(lastVisible).setVisibility(GONE);
        }
    }

    /** Number of leading candidates whose first text character starts no farther
     *  right than the 3-key boundary. Their full cells remain in the bar strip. */
    public int getVisibleCandidateCount() {
        if (candidateScroll == null || candidateContainer == null) return 0;
        int clipRight = candidateBoundaryRight();
        if (clipRight <= 0) return 0;
        int count = 0;
        for (int i = 0; i < candidatePool.size() && i < activeCandidateCount; i++) {
            TextView tv = candidatePool.get(i);
            if (tv.getLeft() + tv.getPaddingLeft() > clipRight) break;
            count++;
        }
        return count;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }
}
