package com.shiyu.sime.ime.translation;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.shiyu.sime.ime.theme.SimeTheme;

import java.util.ArrayList;
import java.util.List;

/** Compact Gboard-style source-language and target-language row for live translation. */
public final class LiveTranslationPanel extends LinearLayout {

    public interface Listener {
        void onSourceTextChanged(String text);
        void onLanguagesChanged(String source, String target);
    }

    private final SimeTheme theme;
    private final TextView sourceLanguageView;
    private final TextView targetLanguageView;
    private final TextView sourceTextView;
    private final TextView swapView;

    private List<String> languages = new ArrayList<>();
    private String sourceLanguage = "zh";
    private String targetLanguage = "en";
    private String sourceText = "";
    private Listener listener;

    public LiveTranslationPanel(Context context) {
        super(context);
        theme = SimeTheme.fromContext(context);
        setOrientation(VERTICAL);
        setBackgroundColor(theme.barBackground);

        LinearLayout languageRow = new LinearLayout(context);
        languageRow.setOrientation(HORIZONTAL);
        languageRow.setGravity(Gravity.CENTER_VERTICAL);
        languageRow.setPadding(dp(12), 0, dp(12), 0);
        addView(languageRow, new LayoutParams(
                LayoutParams.MATCH_PARENT, dp(38)));

        sourceLanguageView = languageCell(context);
        sourceLanguageView.setOnClickListener(v -> showLanguagePicker(true));
        languageRow.addView(sourceLanguageView,
                new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));

        swapView = new TextView(context);
        swapView.setText("⇄");
        swapView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        swapView.setTextColor(theme.accentColor);
        swapView.setGravity(Gravity.CENTER);
        swapView.setContentDescription("交换翻译语言");
        swapView.setOnClickListener(v -> swapLanguages());
        languageRow.addView(swapView, new LayoutParams(dp(44), LayoutParams.MATCH_PARENT));

        targetLanguageView = languageCell(context);
        targetLanguageView.setGravity(Gravity.CENTER);
        targetLanguageView.setOnClickListener(v -> showLanguagePicker(false));
        languageRow.addView(targetLanguageView,
                new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));

        View divider = new View(context);
        divider.setBackgroundColor(theme.dividerColor);
        addView(divider, new LayoutParams(LayoutParams.MATCH_PARENT, dp(1)));

        LinearLayout sourceRow = new LinearLayout(context);
        sourceRow.setOrientation(HORIZONTAL);
        sourceRow.setGravity(Gravity.CENTER_VERTICAL);
        sourceRow.setPadding(dp(12), dp(4), dp(12), dp(4));
        addView(sourceRow, new LayoutParams(
                LayoutParams.MATCH_PARENT, dp(44)));

        sourceTextView = new TextView(context);
        sourceTextView.setSingleLine(true);
        sourceTextView.setEllipsize(TextUtils.TruncateAt.END);
        sourceTextView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        sourceTextView.setTextColor(theme.candidateText);
        sourceTextView.setHintTextColor(theme.hintLabelColor);
        sourceTextView.setGravity(Gravity.CENTER_VERTICAL);
        sourceTextView.setHint("在这里输入要翻译的内容");
        sourceTextView.setPadding(dp(10), 0, dp(10), 0);
        GradientDrawable fieldBackground = new GradientDrawable();
        fieldBackground.setColor(theme.keyboardBackground);
        fieldBackground.setCornerRadius(dp(7));
        fieldBackground.setStroke(dp(1), theme.dividerColor);
        sourceTextView.setBackground(fieldBackground);
        sourceRow.addView(sourceTextView, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        refreshLanguageLabels();
    }

    private TextView languageCell(Context context) {
        TextView view = new TextView(context);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        view.setTextColor(theme.barForeground);
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setTypeface(null, Typeface.BOLD);
        view.setFocusable(true);
        view.setClickable(true);
        return view;
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setSupportedLanguages(List<String> languages) {
        this.languages = languages == null
                ? new ArrayList<>() : new ArrayList<>(languages);
        refreshLanguageLabels();
    }

    public void setLanguages(String source, String target) {
        if (TextUtils.isEmpty(source) || TextUtils.isEmpty(target)
                || source.equals(target)) return;
        sourceLanguage = source;
        targetLanguage = target;
        refreshLanguageLabels();
    }

    public String getSourceLanguage() {
        return sourceLanguage;
    }

    public String getTargetLanguage() {
        return targetLanguage;
    }

    public String getSourceText() {
        return sourceText;
    }

    public void setSourceText(String text) {
        sourceText = text == null ? "" : text;
        sourceTextView.setText(sourceText);
    }

    private void refreshLanguageLabels() {
        sourceLanguageView.setText(OnDeviceTranslationManager.languageName(sourceLanguage));
        targetLanguageView.setText(OnDeviceTranslationManager.languageName(targetLanguage));
    }

    private void swapLanguages() {
        String oldSource = sourceLanguage;
        sourceLanguage = targetLanguage;
        targetLanguage = oldSource;
        refreshLanguageLabels();
        if (listener != null) listener.onLanguagesChanged(sourceLanguage, targetLanguage);
    }

    private void showLanguagePicker(boolean source) {
        if (languages.isEmpty()) return;
        String[] labels = new String[languages.size()];
        int selected = -1;
        String current = source ? sourceLanguage : targetLanguage;
        for (int i = 0; i < languages.size(); i++) {
            labels[i] = OnDeviceTranslationManager.languageName(languages.get(i));
            if (languages.get(i).equals(current)) selected = i;
        }
        new AlertDialog.Builder(getContext())
                .setTitle(source ? "选择源语言" : "选择目标语言")
                .setSingleChoiceItems(labels, selected, (dialog, which) -> {
                    String picked = languages.get(which);
                    if (source) {
                        if (picked.equals(targetLanguage)) {
                            dialog.dismiss();
                            return;
                        }
                        sourceLanguage = picked;
                    } else {
                        if (picked.equals(sourceLanguage)) {
                            dialog.dismiss();
                            return;
                        }
                        targetLanguage = picked;
                    }
                    refreshLanguageLabels();
                    dialog.dismiss();
                    if (listener != null) {
                        listener.onLanguagesChanged(sourceLanguage, targetLanguage);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics());
    }
}
