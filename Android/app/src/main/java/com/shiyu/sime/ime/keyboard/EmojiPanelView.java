package com.shiyu.sime.ime.keyboard;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Full categorized emoji picker and compact frequently-used emoji picker. */
public final class EmojiPanelView extends KeyboardView {

    public interface Listener {
        void onPick(String emoji);
        void onBack();
    }

    private static final int COLUMNS = 8;
    private final boolean commonOnly;
    private final Map<String, List<String>> groups;
    private final List<String> groupNames = new ArrayList<>();
    private LinearLayout tabs;
    private final Map<String, TextView> tabViews = new LinkedHashMap<>();
    private final Map<String, Drawable[]> tabBackgrounds = new LinkedHashMap<>();
    private LinearLayout grid;
    private ScrollView emojiScroll;
    private EmojiGridView emojiGridView;
    private String selectedGroup = "常用";
    private Listener listener;

    public EmojiPanelView(Context context, boolean commonOnly) {
        super(context);
        this.commonOnly = commonOnly;
        this.groups = commonOnly ? null : EmojiStore.getGroups(context);
        if (!commonOnly) {
            groupNames.add("常用");
            groupNames.addAll(groups.keySet());
        }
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

        LinearLayout header = new LinearLayout(getContext());
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(4), 0, dp(4), 0);
        addView(header, new LayoutParams(LayoutParams.MATCH_PARENT, dp(44)));

        android.widget.HorizontalScrollView horizontal = new android.widget.HorizontalScrollView(getContext());
        horizontal.setHorizontalScrollBarEnabled(false);
        horizontal.setOverScrollMode(View.OVER_SCROLL_NEVER);
        header.addView(horizontal, new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
        tabs = new LinearLayout(getContext());
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        horizontal.addView(tabs, new android.widget.HorizontalScrollView.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));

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

        buildTabs();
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

    /** Build category tabs once; switching categories only updates their visual state. */
    private void buildTabs() {
        tabs.removeAllViews();
        for (String group : groupNames) {
            TextView tab = new TextView(getContext());
            tab.setText(group);
            tab.setTextSize(Typography.CAPTION * 1.5f);
            tab.setGravity(Gravity.CENTER);
            tab.setSingleLine(true);
            tab.setPadding(dp(9), 0, dp(9), 0);
            tabBackgrounds.put(group, new Drawable[]{
                    transparentSelector(), roundedRect(theme.keyBackground, dp(12))});
            InputFeedbacks.wireClick(tab, () -> {
                if (group.equals(selectedGroup)) return;
                selectedGroup = group;
                updateTabStyles();
                renderGrid();
            });
            tabViews.put(group, tab);
            tabs.addView(tab, new LinearLayout.LayoutParams(
                    LayoutParams.WRAP_CONTENT, dp(40)));
        }
        updateTabStyles();
    }

    /** Update existing tab views instead of allocating a new tab row on every switch. */
    private void updateTabStyles() {
        for (Map.Entry<String, TextView> entry : tabViews.entrySet()) {
            boolean selected = entry.getKey().equals(selectedGroup);
            TextView tab = entry.getValue();
            tab.setTextColor(selected ? theme.keyText : theme.hintLabelColor);
            Drawable[] backgrounds = tabBackgrounds.get(entry.getKey());
            tab.setBackground(backgrounds[selected ? 1 : 0]);
        }
    }

    private void renderGrid() {
        if (emojiScroll != null) emojiScroll.scrollTo(0, 0);
        List<String> emojis;
        if ("常用".equals(selectedGroup)) {
            emojis = EmojiStore.getRecent(getContext());
        } else {
            emojis = groups.get(selectedGroup);
        }
        if (emojis == null || emojis.isEmpty()) {
            TextView empty = new TextView(getContext());
            empty.setText("暂无表情");
            empty.setTextColor(theme.hintLabelColor);
            empty.setTextSize(Typography.CAPTION);
            empty.setGravity(Gravity.CENTER);
            grid.removeAllViews();
            grid.addView(empty, new LayoutParams(
                    LayoutParams.MATCH_PARENT, dp(72)));
            return;
        }
        // One self-drawn view for the whole list. Roughly 1,600 emoji as individual
        // TextViews (each with its own background drawables and click listener) would cost
        // far more memory than the single view below.
        if (emojiGridView == null) {
            emojiGridView = new EmojiGridView(getContext(), emojis, emoji -> {
                EmojiStore.recordUse(getContext(), emoji);
                if (listener != null) listener.onPick(emoji);
            });
            grid.addView(emojiGridView,
                    new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        } else {
            emojiGridView.setItems(emojis);
            if (emojiGridView.getParent() != grid) {
                grid.removeAllViews();
                grid.addView(emojiGridView,
                        new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
            }
        }
    }

    private StateListDrawable transparentSelector() {
        StateListDrawable selector = new StateListDrawable();
        selector.addState(new int[]{android.R.attr.state_pressed},
                roundedRect(theme.functionKeyBackgroundPressed, dp(12)));
        selector.addState(new int[]{}, roundedRect(Color.TRANSPARENT, dp(12)));
        return selector;
    }

    private GradientDrawable roundedRect(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setCornerRadius(radius);
        drawable.setColor(color);
        return drawable;
    }

    private interface OnEmojiClick { void onClick(String emoji); }

    /** Draws the whole emoji list in {@link #COLUMNS} columns; no child views. */
    private final class EmojiGridView extends View {
        private List<String> items;
        private final OnEmojiClick click;
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF cellRect = new RectF();
        // Reuse draw-time scratch objects; onDraw() can run frequently while scrolling.
        private final Rect clipRect = new Rect();
        private final Paint.FontMetrics fontMetrics = new Paint.FontMetrics();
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
            pressPaint.setColor(theme.functionKeyBackgroundPressed);
            touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
            setClickable(true);
            setSoundEffectsEnabled(false);
        }

        void setItems(List<String> items) {
            this.items = items;
            requestLayout();
            invalidate();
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
            if (!canvas.getClipBounds(clipRect)) return;
            int firstRow = Math.max(0, clipRect.top / rowHeight);
            int lastRow = Math.min(rows() - 1, clipRect.bottom / rowHeight);
            textPaint.getFontMetrics(fontMetrics);
            float baselineOffset = -(fontMetrics.ascent + fontMetrics.descent) / 2f;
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
