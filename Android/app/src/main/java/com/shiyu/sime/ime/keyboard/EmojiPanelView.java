package com.shiyu.sime.ime.keyboard;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.shiyu.sime.ime.data.EmojiStore;
import com.shiyu.sime.ime.feedback.InputFeedbacks;
import com.shiyu.sime.ime.theme.Typography;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Full emoji picker (one list, no category tabs) and compact frequently-used emoji picker. */
public final class EmojiPanelView extends KeyboardView {

    public interface Listener {
        void onPick(String emoji);
        void onBack();
    }

    private static final int COLUMNS = 8;
    private final boolean commonOnly;
    private final Map<String, List<String>> groups;
    private LinearLayout grid;
    private ScrollView emojiScroll;
    private Listener listener;

    /**
     * Twemoji (the emoji set X / Twitter uses) as a bundled COLR color font. Android only
     * draws such fonts reliably from Android 13 (API 33); older versions would show blanks,
     * so they keep the system emoji. Emoji the font does not have fall back to the system.
     */
    private static Typeface twemoji;
    private static boolean twemojiTried;

    private static synchronized Typeface twemoji(Context context) {
        if (!twemojiTried) {
            twemojiTried = true;
            if (Build.VERSION.SDK_INT >= 33) {
                try {
                    twemoji = Typeface.createFromAsset(
                            context.getApplicationContext().getAssets(),
                            "fonts/TwemojiCOLRv0.ttf");
                } catch (RuntimeException e) {
                    twemoji = null;
                }
            }
        }
        return twemoji;
    }

    public EmojiPanelView(Context context, boolean commonOnly) {
        super(context);
        this.commonOnly = commonOnly;
        this.groups = commonOnly ? null : EmojiStore.getGroups(context);
        build();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    private void build() {
        if (commonOnly) {
            buildQuickEmojiRow();
            return;
        }

        // No category tabs: only the back button on the right, then one scrolling list
        // (recently used first, then every category in order).
        LinearLayout header = new LinearLayout(getContext());
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(4), 0, dp(4), 0);
        addView(header, new LayoutParams(LayoutParams.MATCH_PARENT, dp(44)));
        header.addView(new View(getContext()), new LinearLayout.LayoutParams(0, 1, 1f));
        addBackButton(header, 54, 40, 27f); // [PD-V24] 1.5x of the original (was 2x)

        emojiScroll = new ScrollView(getContext());
        emojiScroll.setFillViewport(false);
        emojiScroll.setVerticalScrollBarEnabled(false);
        LayoutParams scrollLp = new LayoutParams(LayoutParams.MATCH_PARENT, 0);
        scrollLp.weight = 1f;
        addView(emojiScroll, scrollLp);

        grid = new LinearLayout(getContext());
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setPadding(dp(3), dp(2), dp(3), dp(3));
        emojiScroll.addView(grid, new ScrollView.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        renderGrid();
    }

    /** Compact one-row quick emoji strip; no category title is shown. */
    private void buildQuickEmojiRow() {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(2), 0, dp(3), 0);
        addView(row, new LayoutParams(LayoutParams.MATCH_PARENT, dp(46)));

        List<String> quick = EmojiStore.getQuickAccess(getContext());
        for (int i = 0; i < 7; i++) {
            final String emoji = i < quick.size() ? quick.get(i) : "";
            TextView cell = new TextView(getContext());
            cell.setText(emoji);
            cell.setTextSize(25);
            Typeface tw = twemoji(getContext());
            if (tw != null) cell.setTypeface(tw);
            cell.setGravity(Gravity.CENTER);
            cell.setSingleLine(true);
            cell.setBackground(makeKeySelector(
                    Color.TRANSPARENT, theme.functionKeyBackgroundPressed));
            row.addView(cell, new LinearLayout.LayoutParams(
                    0, LayoutParams.MATCH_PARENT, 1f));
            if (!emoji.isEmpty()) {
                InputFeedbacks.wireClick(cell, () -> {
                    EmojiStore.recordUse(getContext(), emoji);
                    if (listener != null) listener.onPick(emoji);
                });
            }
        }
        addBackButton(row, 48, 42, 27f); // [PD-V24] 1.5x of the original (was 2x)
    }

    private void addBackButton(LinearLayout parent, int widthDp, int heightDp,
                               float textSizeSp) {
        // [PD-V24] Drawn by hand so the ink of the arrow, not the font's line box, is centred.
        CenteredGlyphView back = new CenteredGlyphView(getContext(), "←", textSizeSp, theme.keyText);
        back.setBackground(makeKeySelector(
                theme.functionKeyBackground, theme.functionKeyBackgroundPressed));
        parent.addView(back, new LinearLayout.LayoutParams(dp(widthDp), dp(heightDp)));
        InputFeedbacks.wireClick(back, () -> {
            if (listener != null) listener.onBack();
        });
    }

    /** A single glyph centred exactly (horizontally and vertically) by its drawn bounds. */
    private static final class CenteredGlyphView extends View {
        private final String glyph;
        private final android.graphics.Paint paint = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Rect bounds = new android.graphics.Rect();

        CenteredGlyphView(Context context, String glyph, float textSizeSp, int color) {
            super(context);
            this.glyph = glyph;
            paint.setColor(color);
            paint.setTextAlign(android.graphics.Paint.Align.LEFT);
            paint.setTextSize(android.util.TypedValue.applyDimension(
                    android.util.TypedValue.COMPLEX_UNIT_SP, textSizeSp,
                    context.getResources().getDisplayMetrics()));
            setClickable(true);
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            super.onDraw(canvas);
            paint.getTextBounds(glyph, 0, glyph.length(), bounds);
            float x = getWidth() / 2f - bounds.exactCenterX();
            float y = getHeight() / 2f - bounds.exactCenterY();
            canvas.drawText(glyph, x, y, paint);
        }
    }

    private void renderGrid() {
        grid.removeAllViews();
        if (emojiScroll != null) emojiScroll.scrollTo(0, 0);
        List<String> emojis = new ArrayList<>(EmojiStore.getRecent(getContext()));
        if (groups != null) {
            for (List<String> group : groups.values()) {
                if (group != null) emojis.addAll(group);
            }
        }
        if (emojis.isEmpty()) {
            TextView empty = new TextView(getContext());
            empty.setText("暂无表情");
            empty.setTextColor(theme.hintLabelColor);
            empty.setTextSize(Typography.CAPTION);
            empty.setGravity(Gravity.CENTER);
            grid.addView(empty, new LayoutParams(
                    LayoutParams.MATCH_PARENT, dp(72)));
            return;
        }
        // One self-drawn view for the whole list. Roughly 1,600 emoji as individual
        // TextViews (each with its own background drawables and click listener) would cost
        // far more memory than the single view below.
        grid.addView(new EmojiGridView(getContext(), emojis, emoji -> {
            EmojiStore.recordUse(getContext(), emoji);
            if (listener != null) listener.onPick(emoji);
        }), new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
    }

    private interface OnEmojiClick { void onClick(String emoji); }

    /** Draws the whole emoji list in {@link #COLUMNS} columns; no child views. */
    private final class EmojiGridView extends View {
        private final List<String> items;
        private final OnEmojiClick click;
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF cellRect = new RectF();
        private final int rowHeight = dp(42);
        private final float radius = dp(8);
        private final int touchSlop;
        private int pressedIndex = -1;
        private float downX, downY;

        EmojiGridView(Context context, List<String> items, OnEmojiClick click) {
            super(context);
            this.items = items;
            this.click = click;
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTextSize(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, 25f,
                    context.getResources().getDisplayMetrics()));
            Typeface tw = twemoji(context);
            if (tw != null) textPaint.setTypeface(tw);
            pressPaint.setColor(theme.functionKeyBackgroundPressed);
            touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
            setClickable(true);
            setSoundEffectsEnabled(false);
        }

        private int rows() {
            return (items.size() + COLUMNS - 1) / COLUMNS;
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            setMeasuredDimension(
                    View.resolveSize(getSuggestedMinimumWidth(), widthSpec),
                    rows() * rowHeight);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            final int w = getWidth();
            if (w <= 0) return;
            final float cellW = w / (float) COLUMNS;
            Rect clip = new Rect();
            if (!canvas.getClipBounds(clip)) return;
            int firstRow = Math.max(0, clip.top / rowHeight);
            int lastRow = Math.min(rows() - 1, clip.bottom / rowHeight);
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            float baselineOffset = -(fm.ascent + fm.descent) / 2f;
            for (int row = firstRow; row <= lastRow; row++) {
                for (int col = 0; col < COLUMNS; col++) {
                    int index = row * COLUMNS + col;
                    if (index >= items.size()) break;
                    float left = col * cellW;
                    float top = row * rowHeight;
                    if (index == pressedIndex) {
                        cellRect.set(left, top, left + cellW, top + rowHeight);
                        canvas.drawRoundRect(cellRect, radius, radius, pressPaint);
                    }
                    canvas.drawText(items.get(index), left + cellW / 2f,
                            top + rowHeight / 2f + baselineOffset, textPaint);
                }
            }
        }

        private int hit(float x, float y) {
            if (getWidth() <= 0 || x < 0 || y < 0 || x >= getWidth()) return -1;
            int col = (int) (x * COLUMNS / getWidth());
            int row = (int) (y / rowHeight);
            int index = row * COLUMNS + col;
            return index >= 0 && index < items.size() ? index : -1;
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = event.getX();
                    downY = event.getY();
                    pressedIndex = hit(downX, downY);
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (pressedIndex >= 0
                            && (Math.abs(event.getX() - downX) > touchSlop
                                || Math.abs(event.getY() - downY) > touchSlop)) {
                        pressedIndex = -1;  // treated as a scroll
                        invalidate();
                    }
                    return true;
                case MotionEvent.ACTION_UP: {
                    int picked = pressedIndex;
                    pressedIndex = -1;
                    invalidate();
                    if (picked >= 0 && picked < items.size()) {
                        InputFeedbacks.onKeyPress(this);
                        click.onClick(items.get(picked));
                        performClick();
                    }
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    pressedIndex = -1;
                    invalidate();
                    return true;
                default:
                    return super.onTouchEvent(event);
            }
        }

        @Override
        public boolean performClick() {
            return super.performClick();
        }
    }
}
