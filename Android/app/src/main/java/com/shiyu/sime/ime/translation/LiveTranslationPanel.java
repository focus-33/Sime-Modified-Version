package com.shiyu.sime.ime.translation;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.shiyu.sime.ime.theme.SimeTheme;

import java.util.ArrayList;
import java.util.List;

/** Compact Gboard-style language selector and editable source-text row. */
public final class LiveTranslationPanel extends LinearLayout {

    public interface Listener {
        void onSourceTextChanged(String text, int selectionStart, int selectionEnd);
        void onSourceSelectionChanged(int selectionStart, int selectionEnd);
        void onLanguagesChanged(String source, String target);
    }

    private final SimeTheme theme;
    private final TextView sourceLanguageView;
    private final TextView targetLanguageView;
    private final SelectionEditText sourceTextView;

    private List<String> languages = new ArrayList<>();
    private String sourceLanguage = "zh";
    private String targetLanguage = "en";
    private Listener listener;
    private boolean updatingText;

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

        TextView swapView = new TextView(context);
        swapView.setText("⇄");
        swapView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        swapView.setTextColor(theme.accentColor);
        swapView.setGravity(Gravity.CENTER);
        swapView.setContentDescription("交换翻译语言");
        swapView.setOnClickListener(v -> swapLanguages());
        languageRow.addView(swapView,
                new LayoutParams(dp(44), LayoutParams.MATCH_PARENT));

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

        sourceTextView = new SelectionEditText(context);
        sourceTextView.setSingleLine(true);
        sourceTextView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        sourceTextView.setTextColor(theme.candidateText);
        sourceTextView.setHintTextColor(theme.hintLabelColor);
        sourceTextView.setGravity(Gravity.CENTER_VERTICAL);
        sourceTextView.setHint("在这里输入要翻译的内容");
        sourceTextView.setPadding(dp(10), 0, dp(10), 0);
        sourceTextView.setShowSoftInputOnFocus(false);
        sourceTextView.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        sourceTextView.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_NONE);
        GradientDrawable fieldBackground = new GradientDrawable();
        fieldBackground.setColor(theme.keyboardBackground);
        fieldBackground.setCornerRadius(dp(7));
        fieldBackground.setStroke(dp(1), theme.dividerColor);
        sourceTextView.setBackground(fieldBackground);
        sourceRow.addView(sourceTextView, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        sourceTextView.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start,
                    int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start,
                    int before, int count) {
                if (!updatingText && listener != null) {
                    listener.onSourceTextChanged(s.toString(),
                            sourceTextView.getSelectionStart(),
                            sourceTextView.getSelectionEnd());
                }
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        sourceTextView.setOnSelectionChangedListener((start, end) -> {
            if (!updatingText && listener != null) {
                listener.onSourceSelectionChanged(start, end);
            }
        });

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

    public String getSourceLanguage() { return sourceLanguage; }
    public String getTargetLanguage() { return targetLanguage; }
    public String getSourceText() { return sourceTextView.getText().toString(); }
    public int getSelectionStart() { return Math.max(0, sourceTextView.getSelectionStart()); }
    public int getSelectionEnd() { return Math.max(0, sourceTextView.getSelectionEnd()); }

    public void setSourceText(String text, int selection) {
        String value = text == null ? "" : text;
        updatingText = true;
        try {
            if (!TextUtils.equals(sourceTextView.getText(), value)) {
                sourceTextView.setText(value);
            }
            int position = Math.max(0, Math.min(selection, value.length()));
            sourceTextView.setSelection(position);
        } finally {
            updatingText = false;
        }
    }

    public void insertAtSelection(String text) {
        if (text == null || text.isEmpty()) return;
        int start = getSelectionStart();
        int end = getSelectionEnd();
        if (end < start) { int swap = start; start = end; end = swap; }
        Editable editable = sourceTextView.getText();
        editable.replace(start, end, text);
        int cursor = start + text.length();
        sourceTextView.setSelection(cursor);
    }

    public void deleteBeforeSelection() {
        int start = getSelectionStart();
        int end = getSelectionEnd();
        Editable editable = sourceTextView.getText();
        if (start != end) {
            editable.delete(Math.min(start, end), Math.max(start, end));
            sourceTextView.setSelection(Math.min(start, end));
        } else if (start > 0) {
            int previous = Character.offsetByCodePoints(editable, start, -1);
            editable.delete(previous, start);
            sourceTextView.setSelection(previous);
        }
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
                    if (picked.equals(source ? targetLanguage : sourceLanguage)) {
                        dialog.dismiss();
                        return;
                    }
                    if (source) sourceLanguage = picked;
                    else targetLanguage = picked;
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

    /** EditText subclass that reports cursor movement without showing Android's keyboard. */
    private static final class SelectionEditText extends EditText {
        interface SelectionListener { void onChanged(int start, int end); }
        private SelectionListener selectionListener;
        SelectionEditText(Context context) { super(context); }
        void setOnSelectionChangedListener(SelectionListener listener) {
            selectionListener = listener;
        }
        @Override protected void onSelectionChanged(int selStart, int selEnd) {
            super.onSelectionChanged(selStart, selEnd);
            if (selectionListener != null) selectionListener.onChanged(selStart, selEnd);
        }
    }
}
