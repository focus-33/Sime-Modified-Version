package com.shiyu.sime.ime.keyboard;

import com.shiyu.sime.ime.theme.Typography;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.shiyu.sime.ime.data.ClipboardStore;
import com.shiyu.sime.ime.feedback.InputFeedbacks;

import java.util.List;

/**
 * Clipboard history picker panel.
 * Tapping an entry commits it; the clear action removes all history.
 */
public class PickerPanelView extends KeyboardView {

    public enum Tab {
        CLIPBOARD
    }

    public interface Listener {
        void onPick(String text);
        default void onBack() {}
    }

    private final Tab activeTab;
    private final ClipboardStore clipboardStore;
    private LinearLayout listContainer;
    private TextView leftAction;
    private TextView rightAction;
    private boolean editMode = false;
    private float touchDownX;
    private float touchDownY;
    private boolean rowDragging = false;
    private Listener listener;

    public PickerPanelView(Context context, Tab tab) {
        super(context);
        this.activeTab = tab;
        this.clipboardStore = new ClipboardStore(context);
        build();
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    /** Handle the device Back key without skipping the clipboard edit state. */
    public boolean handleSystemBack() {
        if (editMode) {
            editMode = false;
            updateHeaderActions();
            renderList();
        } else if (listener != null) {
            listener.onBack();
        }
        return true;
    }

    private void build() {
        // === Header row: import | tabs | export ===
        LinearLayout header = new LinearLayout(getContext());
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(6), dp(2), dp(6), dp(2));
        LayoutParams headerLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, dp(40));
        addView(header, headerLp);

        // Left action: return to the main keyboard, or leave edit mode.
        LinearLayout leftSlot = new LinearLayout(getContext());
        leftSlot.setGravity(Gravity.CENTER_VERTICAL | Gravity.LEFT);
        header.addView(leftSlot, new LinearLayout.LayoutParams(0,
                LayoutParams.MATCH_PARENT, 1f));
        leftAction = new TextView(getContext());
        leftAction.setTextSize(TypedValue.COMPLEX_UNIT_SP, Typography.CALLOUT);
        leftAction.setTextColor(theme.keyText);
        leftAction.setGravity(Gravity.CENTER);
        leftAction.setPadding(dp(8), 0, dp(8), 0);
        leftAction.setMinWidth(dp(40));
        leftAction.setBackground(makeRowBg(
                theme.functionKeyBackground, theme.functionKeyBackgroundPressed));
        leftAction.setOnClickListener(v -> {
            if (editMode) {
                editMode = false;
                updateHeaderActions();
                renderList();
            } else if (listener != null) {
                listener.onBack();
            }
        });
        leftSlot.addView(leftAction, new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, dp(36)));

        // Keep the tab pill centered in both panels.
        LinearLayout tabPill = new LinearLayout(getContext());
        tabPill.setOrientation(LinearLayout.HORIZONTAL);
        tabPill.setBackground(roundedRect(theme.functionKeyBackground, dp(16)));
        tabPill.setPadding(dp(2), dp(2), dp(2), dp(2));
        header.addView(tabPill, new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        tabPill.addView(buildTab("剪切板", Tab.CLIPBOARD));

        // Right action: enter edit mode, or clear the complete history.
        LinearLayout rightSlot = new LinearLayout(getContext());
        rightSlot.setGravity(Gravity.CENTER_VERTICAL | Gravity.RIGHT);
        header.addView(rightSlot, new LinearLayout.LayoutParams(0,
                LayoutParams.MATCH_PARENT, 1f));
        rightAction = new TextView(getContext());
        rightAction.setTextSize(TypedValue.COMPLEX_UNIT_SP, Typography.CALLOUT);
        rightAction.setTextColor(theme.keyText);
        rightAction.setGravity(Gravity.CENTER);
        rightAction.setPadding(dp(8), 0, dp(8), 0);
        rightAction.setMinWidth(dp(48));
        rightAction.setBackground(makeRowBg(
                theme.functionKeyBackground, theme.functionKeyBackgroundPressed));
        rightAction.setOnClickListener(v -> {
            if (editMode) {
                clipboardStore.clearAll();
                renderList();
            } else {
                editMode = true;
                updateHeaderActions();
                renderList();
            }
        });
        rightSlot.addView(rightAction, new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, dp(36)));
        updateHeaderActions();

        // === Body: scrollable list ===
        ScrollView scroll = new ScrollView(getContext());
        LayoutParams scrollLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, 0);
        scrollLp.weight = 1f;
        addView(scroll, scrollLp);

        listContainer = new LinearLayout(getContext());
        listContainer.setOrientation(LinearLayout.VERTICAL);
        listContainer.setPadding(dp(8), dp(4), dp(8), dp(8));
        scroll.addView(listContainer, new ScrollView.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        renderList();
    }

    private View buildTab(String label, Tab tab) {
        TextView tv = new TextView(getContext());
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, Typography.SMALL);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(16), dp(4), dp(16), dp(4));
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(theme.keyText);
        tv.setBackground(roundedRect(theme.keyBackground, dp(14)));
        return tv;
    }

    private void renderList() {
        listContainer.removeAllViews();
        updateHeaderActions();
        List<String> items = clipboardStore.getAll();
        if (items.isEmpty()) {
            TextView empty = new TextView(getContext());
            empty.setText("剪切板暂无记录\\n复制文本后会自动保留最近 "
                    + clipboardStore.getMaxItems() + " 条");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, Typography.CAPTION);
            empty.setTextColor(theme.hintLabelColor);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(12), dp(20), dp(12), dp(20));
            listContainer.addView(empty);
            return;
        }
        for (int i = 0; i < items.size(); i++) {
            listContainer.addView(buildRow(i, items.get(i)));
        }
    }

    private View buildRow(int idx, String text) {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, dp(48));
        rowLp.bottomMargin = dp(6);
        row.setLayoutParams(rowLp);

        TextView body = new TextView(getContext());
        body.setText(text);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, Typography.BODY);
        body.setTextColor(theme.keyText);
        body.setMaxLines(1);
        body.setEllipsize(android.text.TextUtils.TruncateAt.END);
        body.setPadding(dp(12), 0, dp(12), 0);
        body.setGravity(Gravity.CENTER_VERTICAL);
        body.setBackground(makeRowBg(theme.keyBackground, theme.keyBackgroundPressed));
        body.setClickable(true);
        body.setFocusable(true);
        body.setOnClickListener(v -> {
            if (!editMode && listener != null) listener.onPick(text);
        });
        body.setOnTouchListener((v, event) -> {
            switch (event.getAction()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    touchDownX = event.getRawX();
                    touchDownY = event.getRawY();
                    rowDragging = false;
                    body.setPressed(true);
                    return true;
                case android.view.MotionEvent.ACTION_MOVE:
                    float dx = event.getRawX() - touchDownX;
                    float dy = event.getRawY() - touchDownY;
                    if (editMode && dx > dp(12) && dx > Math.abs(dy)) {
                        rowDragging = true;
                        body.setPressed(false);
                        body.setTranslationX(dx);
                        body.setAlpha(Math.max(0.72f,
                                1f - 0.28f * dx / Math.max(1, body.getWidth())));
                    }
                    return true;
                case android.view.MotionEvent.ACTION_UP:
                    body.setPressed(false);
                    if (rowDragging) {
                        float distance = event.getRawX() - touchDownX;
                        if (distance >= dp(48)) {
                            body.setClickable(false);
                            body.animate()
                                    .translationX(body.getWidth())
                                    .alpha(0f)
                                    .setDuration(180)
                                    .withEndAction(() -> {
                                        clipboardStore.removeAt(idx);
                                        renderList();
                                    })
                                    .start();
                        } else {
                            body.animate()
                                    .translationX(0f)
                                    .alpha(1f)
                                    .setDuration(160)
                                    .start();
                        }
                    } else if (!editMode) {
                        body.performClick();
                    }
                    rowDragging = false;
                    return true;
                case android.view.MotionEvent.ACTION_CANCEL:
                    body.setPressed(false);
                    if (rowDragging) {
                        body.animate()
                                .translationX(0f)
                                .alpha(1f)
                                .setDuration(160)
                                .start();
                    }
                    rowDragging = false;
                    return true;
                default:
                    return true;
            }
        });
        row.addView(body, new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        return row;
    }

    private void updateHeaderActions() {
        if (leftAction == null || rightAction == null) return;
        leftAction.setText("←");
        rightAction.setText(editMode ? "全部删除" : "编辑");
    }

    private StateListDrawable makeRowBg(int normal, int pressed) {
        StateListDrawable sl = new StateListDrawable();
        sl.addState(new int[]{android.R.attr.state_pressed},
                roundedRect(pressed, dp(10)));
        sl.addState(new int[]{}, roundedRect(normal, dp(10)));
        return sl;
    }

    private StateListDrawable makeCircleBg(int normal, int pressed) {
        StateListDrawable sl = new StateListDrawable();
        sl.addState(new int[]{android.R.attr.state_pressed},
                circle(pressed));
        sl.addState(new int[]{}, circle(normal));
        return sl;
    }

    private GradientDrawable roundedRect(int color, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(radiusPx);
        d.setColor(color);
        return d;
    }

    private GradientDrawable circle(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }
}
