package com.shiyu.sime.ime.keyboard;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import com.shiyu.sime.ime.feedback.InputFeedbacks;
import com.shiyu.sime.ime.theme.Typography;

import com.shiyu.sime.ime.InputKernel;
import com.shiyu.sime.ime.engine.StrokeIndex;
import com.shiyu.sime.ime.keyboard.framework.KeyView;
import com.shiyu.sime.ime.keyboard.framework.KeyboardContainer;
import com.shiyu.sime.ime.keyboard.layouts.T9Layout;

import java.util.List;

/**
 * T9 (九宫格) keyboard. Three vertical blocks side by side:
 *
 * <ul>
 *   <li><b>Left block</b> — dynamic strip on top (pinyin alts /
 *       fallback letters / idle punctuation) plus a 符号 cell at the
 *       bottom.
 *   <li><b>Center block</b> — 3×3 digit grid on top, plus a bottom row
 *       (123 | 空格 | 中\n英) sharing the digit grid's width.
 *   <li><b>Right block</b> — ⌫ / 重输 / 换行 with row weights 1, 1, 2
 *       so 换行 is a tall key that extends from row 3 down through the
 *       bottom-row area.
 * </ul>
 *
 * <p>Two keys are dual-state ({@code @# ↔ 分词}, {@code 换行 ↔ 确定});
 * the controller overrides their per-key click listener and label
 * depending on whether the kernel currently has input.
 */
public class T9KeyboardView extends KeyboardView {

    public interface OnEmojiRequestListener {
        /** @param commonOnly true opens the compact frequently-used emoji panel. */
        void onOpenEmoji(boolean commonOnly);
    }

    private OnEmojiRequestListener emojiRequestListener;

    public void setOnEmojiRequestListener(OnEmojiRequestListener listener) {
        this.emojiRequestListener = listener;
    }

    /** The candidate bar currently shows the idle quick punctuation / emoji strip. */
    public void setQuickPickerVisible(boolean visible) {
        this.quickPickerVisible = visible;
    }

    public void setOnQuickPickerDismissListener(Runnable listener) {
        this.onQuickPickerDismiss = listener != null ? listener : () -> {};
    }

    private static final String[] T9_LETTERS = {
            "", "", "abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz"
    };

    /**
     * The pinyin letters mapped to a single T9 digit key. Empty string
     * for non-T9 chars (digits 0/1, separators, anything else). Single
     * source of truth for the T9 keymap.
     */
    public static String lettersForDigit(char digit) {
        int idx = digit - '0';
        if (idx < 0 || idx >= T9_LETTERS.length) return "";
        return T9_LETTERS[idx];
    }

    private static final String[] IDLE_PUNC = {
            "？", "！", "：", "、", "…", "～"
    };

    /** Max items in the left strip (pinyin alts + fallback letters). */
    private static final int MAX_LEFT_ITEMS = 32;
    private static final int LEFT_ITEM_HEIGHT_DP = 42;

    private LinearLayout leftStrip;
    private ScrollView leftScroll;
    private final TextView[] leftItemViews = new TextView[MAX_LEFT_ITEMS];
    private final Runnable[] leftItemActions = new Runnable[MAX_LEFT_ITEMS];
    private KeyboardContainer mainGrid;
    private KeyboardContainer rightCol;
    private boolean quickPickerVisible;
    private boolean backspaceDismissedPickerThisPress;
    private Runnable onQuickPickerDismiss = () -> {};

    private boolean active = false;
    private final boolean strokeMode;
    private List<InputKernel.PinyinAlt> pinyinAlts = java.util.Collections.emptyList();
    private String firstDigitLetters = "";
    private List<StrokeIndex.StrokeOption> strokeOptions = java.util.Collections.emptyList();
    private boolean shiftLocked;
    private KeyView activeLetterKey;
    private String activeLetters = "";
    private int selectedLetterIndex = 1;
    private float letterTouchStartX;
    private float letterTouchStartY;
    private float letterKeyLeft;
    private float letterKeyRight;
    private char activeLetterDigit;
    private PopupWindow letterPopup;
    private LetterPopupView letterPopupView;

    public interface OnLeftStripListener {
        void onPinyinAltPick(int index);
        void onFallbackLetter(char letter);
        void onStrokePick(int strokeId);
    }

    private OnLeftStripListener leftListener;

    public T9KeyboardView(Context context) { this(context, false); }

    public T9KeyboardView(Context context, boolean strokeMode) {
        super(context);
        this.strokeMode = strokeMode;
        // Override the base class's VERTICAL orientation — this view's
        // top-level layout is three columns side by side.
        setOrientation(HORIZONTAL);
        build();
    }

    public void setOnLeftStripListener(OnLeftStripListener l) {
        this.leftListener = l;
    }

    public void setActive(boolean active,
                           List<InputKernel.PinyinAlt> alts,
                           String firstDigitLetters,
                           List<StrokeIndex.StrokeOption> strokeOptions) {
        this.active = active;
        this.pinyinAlts = alts != null ? alts
                : java.util.Collections.<InputKernel.PinyinAlt>emptyList();
        this.firstDigitLetters = firstDigitLetters != null ? firstDigitLetters : "";
        this.strokeOptions = strokeOptions != null ? strokeOptions
                : java.util.Collections.<StrokeIndex.StrokeOption>emptyList();
        refreshDualStateKeys();
        populateLeftStrip();
    }

    private void build() {
        // ===== Left block: dynamic strip on top (3f) + 符号 (1f) =====
        // Width weights symmetric around the center digit grid:
        //   left 0.9 : center 3.2 : right 0.9  (was 1:3:1).
        // Wider center, equally narrowed sides.
        LinearLayout leftBlock = new LinearLayout(getContext());
        leftBlock.setOrientation(VERTICAL);
        addView(leftBlock, new LayoutParams(0, LayoutParams.MATCH_PARENT, 0.9f));

        leftScroll = new ScrollView(getContext());
        leftScroll.setVerticalScrollBarEnabled(false);
        leftScroll.setFillViewport(true);
        leftBlock.addView(leftScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 3f));

        leftStrip = new LinearLayout(getContext());
        leftStrip.setOrientation(VERTICAL);
        leftScroll.addView(leftStrip, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));
        // Reuse a fixed pool of cells; state updates only change their content.
        for (int i = 0; i < MAX_LEFT_ITEMS; i++) {
            leftItemViews[i] = makeLeftItem(i);
            leftItemViews[i].setVisibility(View.GONE);
            leftStrip.addView(leftItemViews[i]);
        }

        KeyboardContainer fuhao = new KeyboardContainer(getContext(), theme);
        fuhao.setOnKeyEmitListener(this::emit);
        fuhao.setLayout(T9Layout.buildFuhaoCell());
        KeyView fuhaoKey = fuhao.findKeyById(T9Layout.ID_FUHAO);
        if (fuhaoKey != null) {
            fuhaoKey.setLongPressDelayMs(KeyView.LONG_PRESS_DELAY_MS);
            fuhaoKey.setListener((def, action) -> {
                if (action == KeyView.KeyAction.CLICK && def.clickAction != null) {
                    emit(def.clickAction);
                }
            });
        }
        leftBlock.addView(fuhao, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // ===== Center block: 3×3 digit grid (3f) + center bottom row (1f) =====
        LinearLayout centerBlock = new LinearLayout(getContext());
        centerBlock.setOrientation(VERTICAL);
        addView(centerBlock, new LayoutParams(0, LayoutParams.MATCH_PARENT, 3.2f));

        mainGrid = new KeyboardContainer(getContext(), theme);
        mainGrid.setOnKeyEmitListener(this::emit);
        mainGrid.setLayout(T9Layout.buildMainGrid(strokeMode));
        centerBlock.addView(mainGrid, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 3f));

        KeyboardContainer centerBottom = new KeyboardContainer(getContext(), theme);
        centerBottom.setOnKeyEmitListener(this::emit);
        centerBottom.setLayout(T9Layout.buildCenterBottomRow());
        // [PD-V17] The ， key's long press (。) uses the same shared hold time as the digit keys.
        KeyView commaKey = centerBottom.findKeyById(T9Layout.ID_COMMA);
        if (commaKey != null) commaKey.setLongPressDelayMs(KeyView.LONG_PRESS_DELAY_MS);
        centerBlock.addView(centerBottom, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // ===== Right block: ⌫ / 重输 / 换行(2 rows tall) =====
        rightCol = new KeyboardContainer(getContext(), theme);
        rightCol.setOnKeyEmitListener(this::emit);
        rightCol.setLayout(T9Layout.buildRightColumn());
        addView(rightCol, new LayoutParams(0, LayoutParams.MATCH_PARENT, 0.9f));
        installBackspaceHandler();

        installDualStateHandlers();
        if (!strokeMode) installDirectLetterGestures();
        refreshDualStateKeys();
        populateLeftStrip();
    }

    /**
     * While an idle quick picker is visible, the delete key acts as Back.
     * Suppress repeat events for the rest of that same press so holding the
     * key cannot start deleting text immediately after the picker closes.
     */
    private void installBackspaceHandler() {
        KeyView backspace = rightCol.findKeyById(T9Layout.ID_BACKSPACE);
        if (backspace == null) return;
        backspace.setTouchSequenceListener(new KeyView.TouchSequenceListener() {
            @Override public void onStart(float screenX, float screenY) {
                backspaceDismissedPickerThisPress = false;
            }

            @Override public void onMove(float screenX, float screenY) { }

            @Override public void onEnd(float screenX, float screenY, boolean cancelled) {
                backspaceDismissedPickerThisPress = false;
            }
        });
        backspace.setListener((def, action) -> {
            if (action != KeyView.KeyAction.CLICK) return;
            if (quickPickerVisible) {
                backspaceDismissedPickerThisPress = true;
                onQuickPickerDismiss.run();
            } else if (!backspaceDismissedPickerThisPress) {
                emit(SimeKey.backspace());
            }
        });
    }

    /**
     * Override the per-key listener for the {@code @# / 分词} key so it
     * dispatches a different SimeKey depending on {@link #active}. The
     * 换行 key uses the static clickAction (always {@link SimeKey#enter()})
     * — only its label flips between 换行 / 确定.
     */
private void installDualStateHandlers() {
    KeyView topLeft = mainGrid.findKeyById(T9Layout.ID_TOP_LEFT);
    if (topLeft != null) {
        topLeft.setLongPressDelayMs(KeyView.LONG_PRESS_DELAY_MS); // [PD-V16]
        topLeft.setListener((def, action) -> {
            if (strokeMode) {
                if (action == KeyView.KeyAction.CLICK) emit(SimeKey.digit('1'));
                return;
            }
            if (action == KeyView.KeyAction.LONG_PRESS) {
                if (active) {
                    // While pinyin is being composed, preserve the original
                    // long-press behavior: select and commit candidate 1.
                    emit(SimeKey.wordToCharCandidate('1'));
                } else if (emojiRequestListener != null) {
                    // Only when idle, open the frequently-used emoji panel.
                    emojiRequestListener.onOpenEmoji(true);
                }
                return;
            }

            if (action != KeyView.KeyAction.CLICK) return;

            if (active) {
                emit(SimeKey.separator());
            } else {
                // Short press keeps the original 1-key punctuation picker.
                emit(SimeKey.numPunctuation());
            }
        });
    }
}

    private void installDirectLetterGestures() {
        for (char digit = '2'; digit <= '9'; digit++) {
            final char keyDigit = digit;
            KeyView key = mainGrid.findKeyById("t9.digit." + keyDigit);
            if (key == null) continue;
            key.setLongPressDelayMs(KeyView.LONG_PRESS_DELAY_MS); // [PD-V16]
            key.setListener((def, action) -> {
                if (action == KeyView.KeyAction.LONG_PRESS) {
                    if (active) {
                        // During pinyin composition, the same press gesture
                        // selects candidate 2-9; it must not open letter mode.
                        emit(SimeKey.wordToCharCandidate(keyDigit));
                        return;
                    }
                    activeLetterKey = key;
                    activeLetterDigit = keyDigit;
                    activeLetters = lettersForDigit(keyDigit);
                    selectedLetterIndex = Math.min(1, Math.max(0, activeLetters.length() - 1));
                    int[] keyLocation = new int[2];
                    key.getLocationOnScreen(keyLocation);
                    letterKeyLeft = keyLocation[0];
                    letterKeyRight = keyLocation[0] + key.getWidth();
                    showLetterPopup(key);
                    updateLetterPreview();
                } else if (action == KeyView.KeyAction.CLICK) {
                    emit(def.clickAction);
                }
            });
            key.setTouchSequenceListener(new KeyView.TouchSequenceListener() {
                @Override public void onStart(float screenX, float screenY) {
                    letterTouchStartX = screenX;
                    letterTouchStartY = screenY;
                }

                @Override public void onMove(float screenX, float screenY) {
                    if (activeLetterKey != key || activeLetters.isEmpty()) return;
                    selectedLetterIndex = selectLetterAt(screenX, screenY);
                    updateLetterPreview();
                }

                @Override public void onEnd(float screenX, float screenY, boolean cancelled) {
                    if (activeLetterKey != key) return;
                    if (!cancelled && !activeLetters.isEmpty()) {
                        selectedLetterIndex = selectLetterAt(screenX, screenY);
                        updateLetterPreview();
                    }
                    dismissLetterPopup();
                    if (!cancelled && !activeLetters.isEmpty()) {
                        char letter = activeLetters.charAt(selectedLetterIndex);
                        emit(SimeKey.directLetter(Character.toUpperCase(letter)));
                    }
                    activeLetterKey = null;
                    activeLetters = "";
                }
            });
        }
    }

    /**
     * Maps movement within the held key to the popup layout. For 7/9,
     * the fourth letter occupies a small cell directly above the default
     * Q/X cell; a short upward stroke selects it. Horizontal movement still
     * selects P/Q/R or W/X/Y without reaching neighbouring keys.
     */
    private int selectLetterAt(float screenX, float screenY) {
        if (activeLetters.length() == 4
                && (activeLetterDigit == '7' || activeLetterDigit == '9')) {
            float upwardThreshold = letterTouchStartY - dp(22);
            if (screenY < upwardThreshold) {
                return 3; // S above Q; Z above X.
            }
            // Returning below the popup's upper cell restores the lower row.
            return selectLowerRowLetter(screenX);
        }
        return selectLowerRowLetter(screenX);
    }

    private int selectLowerRowLetter(float screenX) {
        int count = activeLetters.length();
        if (count <= 1) return 0;
        float left = letterKeyLeft + dp(2);
        float right = letterKeyRight - dp(2);
        float anchor = Math.max(left, Math.min(right, letterTouchStartX));
        float x = Math.max(left, Math.min(right, screenX));
        int lowerCount = (activeLetterDigit == '7' || activeLetterDigit == '9')
                ? 3 : count;
        int defaultIndex = Math.min(1, lowerCount - 1);
        if (x < anchor) {
            float distance = Math.max(1f, anchor - left);
            float fraction = (anchor - x) / distance;
            return Math.max(0, Math.min(defaultIndex,
                    Math.round(defaultIndex * (1f - fraction))));
        }
        float distance = Math.max(1f, right - anchor);
        float fraction = (x - anchor) / distance;
        return Math.max(defaultIndex, Math.min(lowerCount - 1,
                defaultIndex + Math.round((lowerCount - 1 - defaultIndex) * fraction)));
    }

    private void showLetterPopup(KeyView key) {
        dismissLetterPopup();
        letterPopupView = new LetterPopupView(getContext());
        boolean stackedFourth = activeLetterDigit == '7' || activeLetterDigit == '9';
        int popupWidth = Math.max(key.getWidth(),
                (int) (dp(42) * (stackedFourth ? 3 : activeLetters.length()) + dp(16)));
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        popupWidth = Math.min(popupWidth, Math.max(1, screenWidth - (int) dp(16)));
        int popupHeight = (int) dp(stackedFourth ? 68 : 48);
        letterPopup = new PopupWindow(letterPopupView, popupWidth, popupHeight, false);
        letterPopup.setBackgroundDrawable(new ColorDrawable(android.graphics.Color.TRANSPARENT));
        letterPopup.setTouchable(false);
        letterPopup.setFocusable(false);
        letterPopup.setOutsideTouchable(false);
        letterPopup.setClippingEnabled(false);
        if (android.os.Build.VERSION.SDK_INT >= 21) letterPopup.setElevation(dp(8));

        int[] location = new int[2];
        key.getLocationInWindow(location);
        int x = location[0] + key.getWidth() / 2 - popupWidth / 2;
        int y = location[1] - popupHeight - (int) dp(6);
        x = Math.max(0, Math.min(screenWidth - popupWidth, x));
        try {
            letterPopup.showAtLocation(this, Gravity.TOP | Gravity.LEFT, x, y);
        } catch (RuntimeException ignored) {
            // A transient IME window-token failure must not break key input.
            letterPopup = null;
            letterPopupView = null;
        }
    }

    private void updateLetterPreview() {
        if (letterPopupView != null) {
            letterPopupView.setLetters(activeLetters, selectedLetterIndex, true);
        }
    }

    private void dismissLetterPopup() {
        if (letterPopup != null) {
            try {
                if (letterPopup.isShowing()) letterPopup.dismiss();
            } catch (RuntimeException ignored) { }
        }
        letterPopup = null;
        letterPopupView = null;
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override protected void onDetachedFromWindow() {
        dismissLetterPopup();
        activeLetterKey = null;
        activeLetters = "";
        super.onDetachedFromWindow();
    }

    /** Small non-touchable floating selector displayed above the held key. */
    private final class LetterPopupView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private String letters = "";
        private int selected = 1;
        private boolean uppercase;
        private final float radius = dp(10);

        LetterPopupView(Context context) {
            super(context);
            setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        }

        void setLetters(String value, int index, boolean upper) {
            letters = value != null ? value : "";
            selected = index;
            uppercase = upper;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float inset = dp(2);
            rect.set(inset, inset, getWidth() - inset, getHeight() - inset);
            paint.setColor(theme.functionKeyBackground);
            paint.setStyle(Paint.Style.FILL);
            paint.setShadowLayer(dp(5), 0f, dp(2), 0x66000000);
            canvas.drawRoundRect(rect, radius, radius, paint);
            paint.clearShadowLayer();

            if (letters.isEmpty()) return;
            boolean stackedFourth = (letters.equals("pqrs") || letters.equals("wxyz"));
            if (stackedFourth) {
                float cellWidth = rect.width() / 3f;
                float rowHeight = rect.height() / 2f;
                // P/Q/R or W/X/Y occupy the lower row; S/Z sits above Q/X.
                for (int i = 0; i < 3; i++) {
                    drawLetterCell(canvas, i, rect.left + i * cellWidth,
                            rect.top + rowHeight, cellWidth, rowHeight);
                }
                drawLetterCell(canvas, 3, rect.left + cellWidth,
                        rect.top, cellWidth, rowHeight);
            } else {
                float cellWidth = rect.width() / letters.length();
                for (int i = 0; i < letters.length(); i++) {
                    drawLetterCell(canvas, i, rect.left + i * cellWidth,
                            rect.top, cellWidth, rect.height());
                }
            }
        }

        private void drawLetterCell(Canvas canvas, int index, float left,
                                    float top, float width, float height) {
            if (index == selected) {
                RectF selectedRect = new RectF(left + dp(2), top + dp(2),
                        left + width - dp(2), top + height - dp(2));
                paint.setColor(theme.accentColor);
                canvas.drawRoundRect(selectedRect, dp(7), dp(7), paint);
            }
            char c = letters.charAt(index);
            if (uppercase) c = Character.toUpperCase(c);
            paint.setColor(index == selected ? android.graphics.Color.WHITE : theme.keyText);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(dp(23));
            paint.setTypeface(index == selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            Paint.FontMetrics fm = paint.getFontMetrics();
            float baseline = top + height / 2f - (fm.ascent + fm.descent) / 2f;
            canvas.drawText(String.valueOf(c), left + width / 2f, baseline, paint);
        }
    }

    private void refreshDualStateKeys() {
        if (mainGrid == null) return;
        KeyView topLeft = mainGrid.findKeyById(T9Layout.ID_TOP_LEFT);
        if (topLeft != null) {
            topLeft.setLabel(strokeMode ? "？" : (shiftLocked ? "大写" : (active ? "分词" : "@#")));
            topLeft.setHighlighted(!strokeMode && shiftLocked);
        }
        KeyView enter = rightCol.findKeyById(T9Layout.ID_ENTER);
        if (enter != null) enter.setLabel(active ? "确定" : "换行");
    }

    /** Scroll the left strip (pinyin letters / symbols) back to its top. */
    private void resetLeftScroll() {
        if (leftScroll == null) return;
        leftScroll.scrollTo(0, 0);
        leftScroll.post(() -> leftScroll.scrollTo(0, 0));
    }

    private void populateLeftStrip() {
        populateLeftStripItems();
        // Whatever the strip now shows starts from its first item, instead
        // of staying at the spot the user had scrolled down to.
        resetLeftScroll();
    }

    private void populateLeftStripItems() {
        for (int i = 0; i < MAX_LEFT_ITEMS; i++) {
            leftItemActions[i] = null;
            if (leftItemViews[i].getVisibility() != View.GONE) {
                leftItemViews[i].setVisibility(View.GONE);
            }
        }

        int added = 0;
        if (!active) {
            for (int i = 0; i < IDLE_PUNC.length; i++) {
                final String p = IDLE_PUNC[i];
                setLeftItem(added++, p, () -> emit(SimeKey.punctuation(p)));
            }
            return;
        }

        // Stroke mode: show every stroke mapped to the most recently typed key.
        // The ordered list is supplied from InputState.buffer via the kernel snapshot.
        if (strokeMode) {
            for (StrokeIndex.StrokeOption option : strokeOptions) {
                if (added >= MAX_LEFT_ITEMS) break;
                if (option != null) setStrokeItem(added++, option);
            }
            return;
        }

        // Active: single-syllable pinyin alts first, then fallback letters
        // for the first digit. Track shown labels so the fallback loop
        // doesn't duplicate single-character pinyin alternatives.
        java.util.HashSet<String> shown = new java.util.HashSet<>();
        for (int i = 0; i < pinyinAlts.size() && added < MAX_LEFT_ITEMS; i++) {
            final int idx = i;
            String label = pinyinAlts.get(i).letters;
            setLeftItem(added++, label, () -> {
                if (leftListener != null) leftListener.onPinyinAltPick(idx);
            });
            shown.add(label);
        }
        for (int i = 0; i < firstDigitLetters.length() && added < MAX_LEFT_ITEMS; i++) {
            final char ch = firstDigitLetters.charAt(i);
            String label = String.valueOf(ch);
            if (shown.contains(label)) continue;
            setLeftItem(added++, label, () -> {
                if (leftListener != null) leftListener.onFallbackLetter(ch);
            });
            shown.add(label);
        }
        if (added == 0) {
            // No alts and no letters — fall back to punctuation so the
            // user isn't left with an empty strip.
            for (int i = 0; i < IDLE_PUNC.length; i++) {
                final String p = IDLE_PUNC[i];
                setLeftItem(added++, p, () -> emit(SimeKey.punctuation(p)));
            }
        }
    }

    private void setStrokeItem(int index, StrokeIndex.StrokeOption option) {
        StrokeStripCell item = (StrokeStripCell) leftItemViews[index];
        item.setStrokeId(option.id);
        leftItemActions[index] = () -> {
            if (leftListener != null) leftListener.onStrokePick(option.id);
        };
        if (item.getVisibility() != View.VISIBLE) item.setVisibility(View.VISIBLE);
    }

    private void setLeftItem(int index, String label, Runnable action) {
        TextView item = leftItemViews[index];
        if (item instanceof StrokeStripCell) ((StrokeStripCell) item).setStrokeId(-1);
        if (!label.contentEquals(item.getText())) item.setText(label);
        leftItemActions[index] = action;
        if (item.getVisibility() != View.VISIBLE) item.setVisibility(View.VISIBLE);
    }

    private TextView makeLeftItem(final int index) {
        // The listener is installed once; its action is replaced with each
        // snapshot so a recycled cell can never dispatch a stale candidate.
        StrokeStripCell cell = new StrokeStripCell(getContext());
        cell.setGravity(Gravity.CENTER);
        cell.setTextSize(TypedValue.COMPLEX_UNIT_SP, Typography.SMALL);
        cell.setTextColor(theme.keyTextFunction);
        cell.setBackground(makeStrokeCellBackground());
        cell.setClickable(true);
        cell.setFocusable(true);
        cell.setSingleLine(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(LEFT_ITEM_HEIGHT_DP));
        int margin = dp(2);
        lp.setMargins(margin, margin, margin, margin);
        cell.setLayoutParams(lp);
        InputFeedbacks.wireClick(cell, () -> {
            Runnable action = leftItemActions[index];
            if (action != null) { action.run(); resetLeftScroll(); }
        });
        return cell;
    }

    private StateListDrawable makeStrokeCellBackground() {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed}, strokeCellDrawable(theme.functionKeyBackgroundPressed));
        states.addState(new int[]{}, strokeCellDrawable(theme.functionKeyBackground));
        return states;
    }

    private GradientDrawable strokeCellDrawable(int color) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setCornerRadius(dp(8));
        drawable.setColor(color);
        return drawable;
    }

    private final class StrokeStripCell extends TextView {
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int strokeId = -1;
        StrokeStripCell(Context context) {
            super(context);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeCap(Paint.Cap.ROUND);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);
            strokePaint.setStrokeWidth(dp(2.4f));
        }
        void setStrokeId(int id) {
            strokeId = id;
            if (id >= 0) setText("");
            invalidate();
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (strokeId < 0) return;
            Path path = createStrokePath(strokeId);
            if (path == null) return;
            float w = Math.min(getWidth() * 0.68f, dp(27));
            float h = Math.min(getHeight() * 0.56f, dp(24));
            canvas.save();
            canvas.translate((getWidth() - w) / 2f, (getHeight() - h) / 2f);
            canvas.scale(w / 100f, h / 100f);
            strokePaint.setColor(theme.keyTextFunction);
            canvas.drawPath(path, strokePaint);
            canvas.restore();
        }
    }

    /** Fixed normalized vector paths indexed by source stroke ID (0..31). */
    private Path createStrokePath(int strokeId) {
        Path p = new Path();
        switch (strokeId) {
            case 0: p.moveTo(28,24); p.quadTo(52,48,76,78); break;
            case 1: p.moveTo(12,50); p.lineTo(88,50); break;
            case 2: p.moveTo(50,12); p.lineTo(50,88); break;
            case 3: p.moveTo(82,16); p.quadTo(58,58,18,84); break;
            case 4: p.moveTo(18,18); p.quadTo(48,55,84,82); break;
            case 5: p.moveTo(16,78); p.lineTo(82,22); break;
            case 6: p.moveTo(12,28); p.lineTo(78,28); p.lineTo(78,86); break;
            case 7: p.moveTo(12,28); p.lineTo(80,28); p.lineTo(28,82); break;
            case 8: p.moveTo(12,28); p.lineTo(80,28); p.lineTo(80,70); p.quadTo(80,84,64,76); break;
            case 9: p.moveTo(12,24); p.lineTo(80,24); p.lineTo(80,82); p.quadTo(80,94,62,82); break;
            case 10: p.moveTo(12,24); p.lineTo(78,24); p.lineTo(78,78); p.lineTo(48,54); break;
            case 11: p.moveTo(12,24); p.lineTo(78,24); p.quadTo(88,58,58,82); break;
            case 12: p.moveTo(12,20); p.lineTo(78,20); p.lineTo(78,52); p.lineTo(34,52); p.lineTo(34,86); break;
            case 13: p.moveTo(12,24); p.lineTo(76,24); p.lineTo(48,78); p.quadTo(42,92,26,80); break;
            case 14: p.moveTo(12,20); p.lineTo(78,20); p.quadTo(88,64,56,78); p.quadTo(42,88,30,76); break;
            case 15: p.moveTo(12,20); p.lineTo(82,20); p.lineTo(48,52); p.quadTo(20,72,48,82); p.quadTo(66,88,78,74); break;
            case 16: p.moveTo(12,16); p.lineTo(82,16); p.lineTo(82,46); p.lineTo(42,46); p.lineTo(72,82); break;
            case 17: p.moveTo(10,16); p.lineTo(82,16); p.lineTo(82,42); p.lineTo(42,42); p.lineTo(42,70); p.quadTo(42,90,68,78); break;
            case 18: p.moveTo(10,16); p.lineTo(82,16); p.lineTo(82,42); p.lineTo(42,42); p.lineTo(42,68); p.lineTo(82,68); break;
            case 19: p.moveTo(54,12); p.lineTo(54,72); p.lineTo(20,48); break;
            case 20: p.moveTo(48,12); p.lineTo(48,82); p.lineTo(86,82); break;
            case 21: p.moveTo(48,12); p.lineTo(48,78); p.quadTo(48,94,72,80); break;
            case 22: p.moveTo(48,12); p.lineTo(48,66); p.quadTo(48,84,82,84); break;
            case 23: p.moveTo(42,12); p.lineTo(42,62); p.quadTo(42,84,72,84); p.quadTo(88,84,78,68); break;
            case 24: p.moveTo(42,12); p.lineTo(42,78); p.lineTo(82,78); p.lineTo(58,90); break;
            case 25: p.moveTo(36,12); p.lineTo(36,78); p.lineTo(78,78); p.lineTo(78,48); break;
            case 26: p.moveTo(36,12); p.lineTo(36,78); p.lineTo(78,78); p.lineTo(78,52); p.quadTo(78,38,62,48); break;
            case 27: p.moveTo(78,14); p.lineTo(24,66); p.quadTo(12,80,38,84); break;
            case 28: p.moveTo(80,14); p.lineTo(28,64); p.lineTo(82,82); break;
            case 29: p.moveTo(18,18); p.quadTo(48,56,72,42); p.quadTo(88,34,76,80); break;
            case 30: p.moveTo(42,12); p.quadTo(18,58,52,70); p.quadTo(82,84,72,62); break;
            case 31: p.moveTo(18,56); p.quadTo(48,84,76,56); p.quadTo(88,46,82,68); break;
            default: return null;
        }
        return p;
    }
}
