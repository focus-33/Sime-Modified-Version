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
    }

    private final Tab activeTab;
    private final ClipboardStore clipboardStore;
    private LinearLayout listContainer;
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

    private void build() {
        // === Header row: import | tabs | export ===
        LinearLayout header = new LinearLayout(getContext());
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(6), dp(2), dp(6), dp(2));
        LayoutParams headerLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, dp(40));
        addView(header, headerLp);

        View leftSpacer = new View(getContext());
        header.addView(leftSpacer, new LinearLayout.LayoutParams(0, 1, 1f));

        // Keep the tab pill centered in both panels.
        LinearLayout tabPill = new LinearLayout(getContext());
        tabPill.setOrientation(LinearLayout.HORIZONTAL);
        tabPill.setBackground(roundedRect(theme.functionKeyBackground, dp(16)));
        tabPill.setPadding(dp(2), dp(2), dp(2), dp(2));
        header.addView(tabPill, new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        tabPill.addView(buildTab("剪切板", Tab.CLIPBOARD));

        // The clipboard tab keeps its clear action; the personal dictionary
        // uses an empty balancing slot so the centered tabs do not shift.
        LinearLayout rightSlot = new LinearLayout(getContext());
        rightSlot.setGravity(Gravity.CENTER);
        header.addView(rightSlot, new LinearLayout.LayoutParams(0,
                LayoutParams.MATCH_PARENT, 1f));
        if (activeTab == Tab.CLIPBOARD) {
            TextView clearBtn = new TextView(getContext());
            clearBtn.setText("🗑");
            clearBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, Typography.CALLOUT);
            clearBtn.setTextColor(0xFFE53935);
            clearBtn.setGravity(Gravity.CENTER);
            clearBtn.setBackground(makeCircleBg(
                    theme.functionKeyBackground, theme.functionKeyBackgroundPressed));
            InputFeedbacks.wireClick(clearBtn, () -> {
                clipboardStore.clearAll();
                renderList();
            });
            rightSlot.addView(clearBtn, new LinearLayout.LayoutParams(dp(36), dp(36)));
        }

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
        // Outer row holds: card (text) | edit button | delete button.
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, dp(48));
        rowLp.bottomMargin = dp(6);
        row.setLayoutParams(rowLp);

        // Card body: tappable to commit.
        TextView body = new TextView(getContext());
        body.setText(text);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, Typography.BODY);
        body.setTextColor(theme.keyText);
        body.setMaxLines(1);
        body.setEllipsize(android.text.TextUtils.TruncateAt.END);
        body.setPadding(dp(12), 0, dp(12), 0);
        body.setGravity(Gravity.CENTER_VERTICAL);
        body.setBackground(makeRowBg(theme.keyBackground, theme.keyBackgroundPressed));
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                0, LayoutParams.MATCH_PARENT, 1f);
        body.setLayoutParams(bodyLp);
        body.setClickable(true);
        body.setFocusable(true);
        InputFeedbacks.wireClick(body, () -> {
            if (listener != null) listener.onPick(text);
        });
        row.addView(body);

        // Delete button.
        TextView del = new TextView(getContext());
        del.setText("🗑");
        del.setTextSize(TypedValue.COMPLEX_UNIT_SP, Typography.CALLOUT);
        del.setTextColor(0xFFE53935);  // red 600 — matches the reference
        del.setGravity(Gravity.CENTER);
        del.setBackground(makeCircleBg(
                theme.functionKeyBackground, theme.functionKeyBackgroundPressed));
        LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(
                dp(36), dp(36));
        delLp.leftMargin = dp(6);
        del.setLayoutParams(delLp);
        del.setClickable(true);
        del.setFocusable(true);
        InputFeedbacks.wireClick(del, () -> {
            clipboardStore.removeAt(idx);
            renderList();
        });
        row.addView(del);

        return row;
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
