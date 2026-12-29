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

import com.shiyu.sime.ime.ChineseLayout;
import com.shiyu.sime.ime.keyboard.layouts.SettingsNode;
import com.shiyu.sime.ime.data.ClipboardStore;
import com.shiyu.sime.ime.prefs.SimePrefs;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Page-based settings UI. Categories open their own titled pages;
 * leaf actions retain the existing settings callbacks and exit behavior.
 * Back is provided by the candidates bar and routed to {@link #goBack()}.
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
    private final Deque<SettingsNode> stack = new ArrayDeque<>();

    public SettingsKeyboardView(Context context) {
        super(context);
        this.prefs = new SimePrefs(context);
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
        push(buildRoot());
    }

    private SettingsNode buildRoot() {
        SettingsNode qwerty = SettingsNode.leaf("全键盘",
                () -> pickLayout(ChineseLayout.QWERTY),
                () -> prefs.getChineseLayout() == ChineseLayout.QWERTY);
        SettingsNode t9 = SettingsNode.leaf("九宫格",
                () -> pickLayout(ChineseLayout.T9),
                () -> prefs.getChineseLayout() == ChineseLayout.T9);
        SettingsNode keyboardCat = SettingsNode.category("键盘", qwerty, t9);

        SettingsNode clipboard = SettingsNode.toggle("剪切板",
                () -> toggleClipboard(), () -> prefs.getClipboardEnabled());
        SettingsNode textEdit = SettingsNode.toggle("文本编辑",
                () -> openPanel(PANEL_TEXT_EDIT), () -> false);
        SettingsNode traditional = SettingsNode.toggle("繁体",
                () -> toggleTraditional(), () -> prefs.getTraditionalEnabled());

        return SettingsNode.category("设置",
                keyboardCat, clipboard, textEdit, traditional);
    }

    private void push(SettingsNode node) {
        stack.push(node);
        renderTop();
    }

    /** Pop one settings page; leaving the root exits settings. */
    public void goBack() {
        if (stack.size() <= 1) {
            if (exitListener != null) exitListener.onExitSettings();
            return;
        }
        stack.pop();
        renderTop();
    }

    private void renderTop() {
        renderTop(0);
    }

    private void renderTop(int restoreScrollY) {
        SettingsNode current = stack.peek();
        if (current == null) return;

        removeAllViews();
        setOrientation(VERTICAL);

        TextView heading = new TextView(getContext());
        heading.setText(current.label);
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

        for (SettingsNode child : current.children) {
            addSettingRow(rows, child);
        }

        addView(scroll, new LayoutParams(
                LayoutParams.MATCH_PARENT, 0, 1f));
        if (restoreScrollY > 0) {
            scroll.post(() -> scroll.scrollTo(0, restoreScrollY));
        }
    }

    private void addSettingRow(LinearLayout parent, SettingsNode node) {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(9), dp(20), dp(9));
        row.setMinimumHeight(dp(64));
        row.setClickable(true);
        row.setFocusable(true);

        LinearLayout textColumn = new LinearLayout(getContext());
        textColumn.setOrientation(VERTICAL);
        textColumn.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(getContext());
        title.setText(node.label);
        title.setTextColor(theme.barForeground);
        title.setTextSize(16f);
        textColumn.addView(title, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        String summary = summaryFor(node);
        if (!summary.isEmpty()) {
            TextView detail = new TextView(getContext());
            detail.setText(summary);
            detail.setTextColor(theme.preeditText);
            detail.setTextSize(12f);
            detail.setPadding(0, dp(3), 0, 0);
            textColumn.addView(detail, new LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        }

        row.addView(textColumn, new LayoutParams(0,
                LayoutParams.WRAP_CONTENT, 1f));

        Switch traditionalSwitch = null;
        if (isSwitchSetting(node)) {
            traditionalSwitch = new Switch(getContext());
            traditionalSwitch.setChecked(isSwitchChecked(node));
            int[][] switchStates = new int[][] {
                    new int[] { android.R.attr.state_checked }, new int[] {}
            };
            int activeTrack = Color.argb(102,
                    Color.red(theme.accentColor),
                    Color.green(theme.accentColor),
                    Color.blue(theme.accentColor));
            traditionalSwitch.setThumbTintList(new ColorStateList(switchStates,
                    new int[] { theme.accentColor, theme.hintLabelColor }));
            traditionalSwitch.setTrackTintList(new ColorStateList(switchStates,
                    new int[] { activeTrack, theme.dividerColor }));
            Switch switchView = traditionalSwitch;
            switchView.setOnCheckedChangeListener((buttonView, checked) ->
                    onSwitchSettingChanged(node, checked));
            row.addView(switchView, new LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));
        } else {
            TextView trailing = new TextView(getContext());
            trailing.setText(trailingFor(node));
            trailing.setTextColor(trailingColor(node));
            trailing.setTextSize(node.isLeaf() && node.toggle ? 13f : 22f);
            trailing.setGravity(Gravity.CENTER);
            row.addView(trailing, new LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));
        }

        Switch rowSwitch = traditionalSwitch;
        row.setOnClickListener(v -> {
            if (rowSwitch != null) rowSwitch.toggle();
            else onNodeClicked(node);
        });
        parent.addView(row, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        addDivider(parent, dp(20));
    }

    private String summaryFor(SettingsNode node) {
        if ("键盘".equals(node.label)) {
            return prefs.getChineseLayout() == ChineseLayout.T9
                    ? "当前使用九宫格" : "当前使用全键盘";
        }
        if ("剪切板".equals(node.label)) return "控制剪贴板历史记录数量";
        if ("文本编辑".equals(node.label)) return "移动光标、选择和编辑文本";
        if ("繁体".equals(node.label)) {
            return "控制繁体中文输出";
        }
        return "";
    }

    private boolean isSwitchSetting(SettingsNode node) {
        return node.isLeaf() && node.toggle
                && ("繁体".equals(node.label) || "剪切板".equals(node.label));
    }

    private boolean isSwitchChecked(SettingsNode node) {
        return "剪切板".equals(node.label)
                ? prefs.getClipboardEnabled() : prefs.getTraditionalEnabled();
    }

    private void onSwitchSettingChanged(SettingsNode node, boolean enabled) {
        if ("剪切板".equals(node.label)) onClipboardSwitchChanged(enabled);
        else onTraditionalSwitchChanged(enabled);
    }

    private String trailingFor(SettingsNode node) {
        if (!node.isLeaf()) return "›";
        if (node.toggle) {
            if ("繁体".equals(node.label)) {
                return prefs.getTraditionalEnabled() ? "开启" : "关闭";
            }
            if ("剪切板".equals(node.label)) {
                return prefs.getClipboardEnabled() ? "开启" : "关闭";
            }
            return "›";
        }
        return node.isSelected != null && node.isSelected.getAsBoolean()
                ? "✓" : "";
    }

    private int trailingColor(SettingsNode node) {
        if (node.isLeaf() && node.toggle
                && (("繁体".equals(node.label) && prefs.getTraditionalEnabled())
                || ("剪切板".equals(node.label) && prefs.getClipboardEnabled()))) {
            return theme.accentColor;
        }
        if (node.isLeaf() && node.isSelected != null
                && node.isSelected.getAsBoolean()) {
            return theme.accentColor;
        }
        return theme.preeditText;
    }

    private void onNodeClicked(SettingsNode node) {
        if (!node.isLeaf()) {
            push(node);
            return;
        }
        if (node.action != null) node.action.run();
        if (node.toggle) {
            renderTop();
        } else if (exitListener != null) {
            exitListener.onExitSettings();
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

    private void toggleClipboard() {
        setClipboardEnabled(!prefs.getClipboardEnabled());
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

    private void toggleTraditional() {
        setTraditionalEnabled(!prefs.getTraditionalEnabled());
    }

    private void onTraditionalSwitchChanged(boolean enabled) {
        setTraditionalEnabled(enabled);
    }

    private void setTraditionalEnabled(boolean enabled) {
        prefs.setTraditionalEnabled(enabled);
        if (traditionalListener != null) traditionalListener.onTraditionalChanged(enabled);
    }

    private void openPanel(String panelKey) {
        if (openPanelListener != null) openPanelListener.onOpenPanel(panelKey);
    }
}
