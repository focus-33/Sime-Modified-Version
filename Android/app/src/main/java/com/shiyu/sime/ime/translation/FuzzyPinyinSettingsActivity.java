package com.shiyu.sime.ime.translation;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.Switch;
import android.widget.TextView;

import com.shiyu.sime.SimeEngine;
import com.shiyu.sime.ime.engine.FuzzyPinyinEngine;
import com.shiyu.sime.ime.engine.FuzzyPinyinRules;
import com.shiyu.sime.ime.prefs.SimePrefs;

/**
 * Fuzzy-pinyin settings shown as a full-screen floating window attached to the IME view.
 */
public final class FuzzyPinyinSettingsActivity {

    private static final int TEXT = 0xFF202124;
    private static final int SECONDARY = 0xFF6B7280;

    private final Context context;
    private final SimePrefs prefs;
    private final Runnable onClose;
    private final PopupWindow popup;
    private final View anchor;
    private boolean closed;

    public FuzzyPinyinSettingsActivity(Context context, View anchor, Runnable onClose) {
        this.context = context;
        this.anchor = anchor;
        this.onClose = onClose;
        this.prefs = new SimePrefs(context);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setPadding(dp(20), dp(24), dp(20), dp(16));

        TextView title = new TextView(context);
        title.setText("模糊拼音设置");
        title.setTextColor(TEXT);
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        root.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView description = new TextView(context);
        description.setText("选择需要启用的模糊拼音规则。关闭某项后，对应的拼音将不再进行模糊匹配。");
        description.setTextColor(SECONDARY);
        description.setTextSize(14);
        LinearLayout.LayoutParams descLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        descLp.topMargin = dp(8);
        root.addView(description, descLp);

        View divider = new View(context);
        divider.setBackgroundColor(0xFFE5E7EB);
        LinearLayout.LayoutParams dividerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        dividerLp.topMargin = dp(20);
        root.addView(divider, dividerLp);

        addRuleRow(root, "eng=en", FuzzyPinyinRules.CATEGORY_EN_ENG);
        addRuleRow(root, "ying=yin", FuzzyPinyinRules.CATEGORY_IN_ING);
        addRuleRow(root, "ong=iong", FuzzyPinyinRules.CATEGORY_ONG_IONG);
        addRuleRow(root, "ong=un", FuzzyPinyinRules.CATEGORY_ONG_UN);

        DisplayMetrics display = context.getResources().getDisplayMetrics();
        popup = new PopupWindow(root, display.widthPixels, display.heightPixels, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.WHITE));
        popup.setOutsideTouchable(false);
        popup.setTouchable(true);
        popup.setClippingEnabled(false);
        popup.setOnDismissListener(() -> {
            closed = true;
            if (this.onClose != null) this.onClose.run();
        });
    }

    public void start() {
        if (!popup.isShowing() && anchor != null && anchor.isAttachedToWindow()) {
            popup.showAtLocation(anchor, Gravity.TOP | Gravity.START, 0, 0);
        }
    }

    public void close() {
        if (closed) return;
        if (popup.isShowing()) {
            popup.dismiss();
        } else {
            closed = true;
            if (onClose != null) onClose.run();
        }
    }

    private void addRuleRow(LinearLayout parent, String label, int category) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(4), 0, dp(4));
        row.setMinimumHeight(dp(56));

        TextView name = new TextView(context);
        name.setText(label);
        name.setTextColor(TEXT);
        name.setTextSize(16);
        name.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(name, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        Switch toggle = new Switch(context);
        toggle.setChecked(isCategoryEnabled(category));
        int[][] states = new int[][] {
                new int[] { android.R.attr.state_checked }, new int[] {}
        };
        toggle.setThumbTintList(new ColorStateList(states,
                new int[] { 0xFF6750A4, 0xFF9E9E9E }));
        toggle.setTrackTintList(new ColorStateList(states,
                new int[] { 0x666750A4, 0xFFE0E0E0 }));
        toggle.setOnCheckedChangeListener((button, enabled) ->
                setCategoryEnabled(category, enabled));
        row.addView(toggle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        row.setOnClickListener(v -> toggle.toggle());

        parent.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View divider = new View(context);
        divider.setBackgroundColor(0xFFE5E7EB);
        parent.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
    }

    private boolean isCategoryEnabled(int category) {
        return (prefs.getFuzzyPinyinCategoryMask() & (1 << category)) != 0;
    }

    private void setCategoryEnabled(int category, boolean enabled) {
        prefs.setFuzzyPinyinCategoryEnabled(category, enabled);
        int mask = prefs.getFuzzyPinyinCategoryMask();
        FuzzyPinyinEngine.setCategoryMask(mask);
        SimeEngine.setFuzzyPinyinCategoryMask(mask);
    }

    private int dp(int value) {
        return (int) (value * context.getResources().getDisplayMetrics().density + 0.5f);
    }
}
