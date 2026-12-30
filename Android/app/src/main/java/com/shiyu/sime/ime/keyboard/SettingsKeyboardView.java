package com.shiyu.sime.ime.keyboard;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import com.shiyu.sime.SimeEngine;
import com.shiyu.sime.ime.ChineseLayout;
import com.shiyu.sime.ime.engine.FuzzyPinyinEngine;
import com.shiyu.sime.ime.engine.FuzzyPinyinRules;
import com.shiyu.sime.ime.data.ClipboardStore;
import com.shiyu.sime.ime.prefs.SimePrefs;

import java.util.ArrayList;
import java.util.List;

/**
 * Flat settings list with persistent switches and existing panel actions.
 * Back is provided by the candidates bar and exits settings.
 */
public class SettingsKeyboardView extends KeyboardView {

    public interface OnLayoutChangedListener {
        void onLayoutChanged(ChineseLayout layout);
    }

    public interface OnExitListener {
        void onExitSettings();
    }

    public interface OnTraditionalChangedListener {
        void onTraditionalChanged(boolean enabled);
    }

    public interface OnOpenPanelListener {
        void onOpenPanel(String panelKey);
    }

    public static final String PANEL_CLIPBOARD = "clipboard";
    public static final String PANEL_TEXT_EDIT = "textedit";

    private OnLayoutChangedListener layoutListener;
    private OnExitListener exitListener;
    private OnTraditionalChangedListener traditionalListener;
    private OnOpenPanelListener openPanelListener;

    private final SimePrefs prefs;
    private final List<SettingItem> settings = new ArrayList<>();
    private boolean fuzzySettingsPage;

    private static final class SettingItem {
        final String label;
        final Runnable action;
        final boolean switchSetting;
        final int fuzzyCategory;

        SettingItem(String label, Runnable action, boolean switchSetting) {
            this(label, action, switchSetting, -1);
        }

        SettingItem(String label, Runnable action, boolean switchSetting,
                    int fuzzyCategory) {
            this.label = label;
            this.action = action;
            this.switchSetting = switchSetting;
            this.fuzzyCategory = fuzzyCategory;
        }
    }

    public SettingsKeyboardView(Context context) {
        super(context);
        this.prefs = new SimePrefs(context);
        FuzzyPinyinEngine.setEnabled(prefs.getFuzzyPinyinEnabled());
        FuzzyPinyinEngine.setCategoryMask(prefs.getFuzzyPinyinCategoryMask());
        SimeEngine.setFuzzyPinyinEnabled(prefs.getFuzzyPinyinEnabled());
        SimeEngine.setFuzzyPinyinCategoryMask(prefs.getFuzzyPinyinCategoryMask());
        build();
    }

    public void setOnLayoutChangedListener(OnLayoutChangedListener l) {
        this.layoutListener = l;
    }

    public void setOnExitListener(OnExitListener l) {
        this.exitListener = l;
    }

    public void setOnTraditionalChangedListener(OnTraditionalChangedListener l) {
        this.traditionalListener = l;
    }

    public void setOnOpenPanelListener(OnOpenPanelListener l) {
        this.openPanelListener = l;
    }

    private void build() {
        setPadding(0, 0, 0, 0);
        settings.add(new SettingItem("全键模式", null, true));
        settings.add(new SettingItem("剪切板", null, true));
        settings.add(new SettingItem("繁体中文", null, true));
        settings.add(new SettingItem("模糊拼音", null, true));
        settings.add(new SettingItem("模糊拼音设置", this::renderFuzzyPinyinSettings, false));
        renderTop();
    }

    /** Back returns from the fuzzy-pinyin subpage, otherwise exits settings. */
    public void goBack() {
        if (fuzzySettingsPage) {
            renderTop();
        } else if (exitListener != null) {
            exitListener.onExitSettings();
        }
    }

    private void renderTop() {
        fuzzySettingsPage = false;
        renderPage("设置", settings);
    }

    private void renderFuzzyPinyinSettings() {
        fuzzySettingsPage = true;
        List<SettingItem> categories = new ArrayList<>();
        categories.add(new SettingItem("en=eng", null, true,
                FuzzyPinyinRules.CATEGORY_EN_ENG));
        categories.add(new SettingItem("yin=ying", null, true,
                FuzzyPinyinRules.CATEGORY_IN_ING));
        categories.add(new SettingItem("ong=iong", null, true,
                FuzzyPinyinRules.CATEGORY_ONG_IONG));
        categories.add(new SettingItem("xiong→xun", null, true,
                FuzzyPinyinRules.CATEGORY_XIONG_XUN));
        categories.add(new SettingItem("ong=un", null, true,
                FuzzyPinyinRules.CATEGORY_ONG_UN));
        categories.add(new SettingItem("xie=xue", null, true,
                FuzzyPinyinRules.CATEGORY_XIE_XUE));
        renderPage("模糊拼音设置", categories);
    }

    private void renderPage(String pageTitle, List<SettingItem> items) {
        removeAllViews();
        setOrientation(VERTICAL);

        TextView heading = new TextView(getContext());
        heading.setText(pageTitle);
        heading.setTextColor(theme.barForeground);
        heading.setTextSize(18f);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setPadding(dp(20), 0, dp(20), 0);
        addView(heading, new LayoutParams(
                LayoutParams.MATCH_PARENT, dp(48)));

        addDivider(this, dp(20));

        ScrollView scroll = new ScrollView(getContext());
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        LinearLayout rows = new LinearLayout(getContext());
        rows.setOrientation(VERTICAL);
        rows.setPadding(0, dp(4), 0, dp(8));
        scroll.addView(rows, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));

        for (SettingItem item : items) {
            addSettingRow(rows, item);
        }

        addView(scroll, new LayoutParams(
                LayoutParams.MATCH_PARENT, 0, 1f));
    }

    private void addSettingRow(LinearLayout parent, SettingItem node) {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), 0, dp(20), 0);
        row.setMinimumHeight(dp(56));
        row.setClickable(true);
        row.setFocusable(true);

        TextView title = new TextView(getContext());
        title.setText(node.label);
        title.setTextColor(theme.barForeground);
        title.setTextSize(16f);
        title.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(title, new LayoutParams(0,
                LayoutParams.MATCH_PARENT, 1f));

        Switch settingSwitch = null;
        if (node.switchSetting) {
            settingSwitch = new Switch(getContext());
            settingSwitch.setChecked(isSwitchChecked(node));
            int[][] switchStates = new int[][] {
                    new int[] { android.R.attr.state_checked }, new int[] {}
            };
            int activeTrack = Color.argb(102,
                    Color.red(theme.accentColor),
                    Color.green(theme.accentColor),
                    Color.blue(theme.accentColor));
            settingSwitch.setThumbTintList(new ColorStateList(switchStates,
                    new int[] { theme.accentColor, theme.hintLabelColor }));
            settingSwitch.setTrackTintList(new ColorStateList(switchStates,
                    new int[] { activeTrack, theme.dividerColor }));
            Switch switchView = settingSwitch;
            switchView.setOnCheckedChangeListener((buttonView, checked) ->
                    onSwitchSettingChanged(node, checked));
            row.addView(switchView, new LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));
        } else {
            TextView trailing = new TextView(getContext());
            trailing.setText("›");
            trailing.setTextColor(theme.preeditText);
            trailing.setTextSize(22f);
            trailing.setGravity(Gravity.CENTER);
            row.addView(trailing, new LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));
        }

        Switch rowSwitch = settingSwitch;
        row.setOnClickListener(v -> {
            if (rowSwitch != null) rowSwitch.toggle();
            else if (node.action != null) node.action.run();
        });
        parent.addView(row, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        addDivider(parent, dp(20));
    }

    private boolean isSwitchChecked(SettingItem node) {
        if (node.fuzzyCategory >= 0) {
            return (prefs.getFuzzyPinyinCategoryMask()
                    & (1 << node.fuzzyCategory)) != 0;
        }
        if ("全键模式".equals(node.label)) {
            return prefs.getChineseLayout() == ChineseLayout.QWERTY;
        }
        if ("剪切板".equals(node.label)) return prefs.getClipboardEnabled();
        if ("繁体中文".equals(node.label)) return prefs.getTraditionalEnabled();
        return prefs.getFuzzyPinyinEnabled();
    }

    private void onSwitchSettingChanged(SettingItem node, boolean enabled) {
        if (node.fuzzyCategory >= 0) {
            prefs.setFuzzyPinyinCategoryEnabled(node.fuzzyCategory, enabled);
            applyFuzzyPinyinCategoryMask();
        } else if ("全键模式".equals(node.label)) {
            pickLayout(enabled ? ChineseLayout.QWERTY : ChineseLayout.T9);
        } else if ("剪切板".equals(node.label)) {
            onClipboardSwitchChanged(enabled);
        } else if ("繁体中文".equals(node.label)) {
            onTraditionalSwitchChanged(enabled);
        } else {
            onFuzzyPinyinSwitchChanged(enabled);
        }
    }

    private void addDivider(LinearLayout parent, int horizontalInset) {
        View divider = new View(getContext());
        divider.setBackgroundColor(theme.dividerColor);
        LayoutParams lp = new LayoutParams(
                LayoutParams.MATCH_PARENT, dp(1));
        lp.leftMargin = horizontalInset;
        lp.rightMargin = horizontalInset;
        parent.addView(divider, lp);
    }

    private void pickLayout(ChineseLayout layout) {
        prefs.setChineseLayout(layout);
        if (layoutListener != null) layoutListener.onLayoutChanged(layout);
    }

    private void onClipboardSwitchChanged(boolean enabled) {
        setClipboardEnabled(enabled);
    }

    private void setClipboardEnabled(boolean enabled) {
        prefs.setClipboardEnabled(enabled);
        if (!enabled) {
            // Immediately discard older history entries when switching to single-item mode.
            new ClipboardStore(getContext()).getAll();
        }
    }

    private void onTraditionalSwitchChanged(boolean enabled) {
        setTraditionalEnabled(enabled);
    }

    private void setTraditionalEnabled(boolean enabled) {
        prefs.setTraditionalEnabled(enabled);
        if (traditionalListener != null) traditionalListener.onTraditionalChanged(enabled);
    }

    private void onFuzzyPinyinSwitchChanged(boolean enabled) {
        prefs.setFuzzyPinyinEnabled(enabled);
        FuzzyPinyinEngine.setEnabled(enabled);
        SimeEngine.setFuzzyPinyinEnabled(enabled);
        applyFuzzyPinyinCategoryMask();
    }

    private void applyFuzzyPinyinCategoryMask() {
        int mask = prefs.getFuzzyPinyinCategoryMask();
        FuzzyPinyinEngine.setCategoryMask(mask);
        SimeEngine.setFuzzyPinyinCategoryMask(mask);
    }

    private void openPanel(String panelKey) {
        if (openPanelListener != null) openPanelListener.onOpenPanel(panelKey);
    }
}
