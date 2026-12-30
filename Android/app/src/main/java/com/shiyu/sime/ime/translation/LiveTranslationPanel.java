package com.shiyu.sime.ime.translation;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;

/** Compact Gboard-style language selector and editable source-text row. */
public final class LiveTranslationPanel extends LinearLayout {

    public interface Listener {
        void onSourceTextChanged(String text, int selectionStart, int selectionEnd);
        void onSourceSelectionChanged(int selectionStart, int selectionEnd);
        void onLanguagesChanged(String source, String target);
        void onCloseRequested();
    }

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
        setOrientation(VERTICAL);
        setBackgroundColor(Color.parseColor("#F7EAF0"));

        LinearLayout titleRow = new LinearLayout(context);
        titleRow.setOrientation(HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.setPadding(dp(12), 0, dp(12), 0);
        addView(titleRow, new LayoutParams(
                LayoutParams.MATCH_PARENT, dp(42)));

        TextView backView = new TextView(context);
        backView.setText("←");
        backView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        backView.setTextColor(Color.parseColor("#333238"));
        backView.setGravity(Gravity.CENTER);
        backView.setContentDescription("关闭翻译");
        backView.setOnClickListener(v -> {
            if (listener != null) listener.onCloseRequested();
        });
        titleRow.addView(backView, new LayoutParams(dp(42), LayoutParams.MATCH_PARENT));

        TextView titleView = new TextView(context);
        titleView.setText("翻译");
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        titleView.setTextColor(Color.parseColor("#29272C"));
        titleView.setTypeface(null, Typeface.BOLD);
        titleRow.addView(titleView, new LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));

        TextView attributionView = new TextView(context);
        attributionView.setText("Powered by Google Translate");
        attributionView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
        attributionView.setTextColor(Color.parseColor("#777278"));
        attributionView.setGravity(Gravity.CENTER_VERTICAL);
        attributionView.setPadding(dp(8), 0, 0, 0);
        titleRow.addView(attributionView, new LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));

        View titleSpacer = new View(context);
        titleRow.addView(titleSpacer, new LayoutParams(0, 1, 1f));

        TextView moreView = new TextView(context);
        moreView.setText("⋮");
        moreView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        moreView.setTextColor(Color.parseColor("#4A464B"));
        moreView.setGravity(Gravity.CENTER);
        moreView.setContentDescription("翻译服务说明");
        moreView.setOnClickListener(v -> showTranslationInfo());
        titleRow.addView(moreView, new LayoutParams(dp(32), LayoutParams.MATCH_PARENT));

        LinearLayout languageRow = new LinearLayout(context);
        languageRow.setOrientation(HORIZONTAL);
        languageRow.setGravity(Gravity.CENTER_VERTICAL);
        languageRow.setPadding(dp(12), dp(3), dp(12), dp(7));
        addView(languageRow, new LayoutParams(
                LayoutParams.MATCH_PARENT, dp(52)));

        sourceLanguageView = languageCell(context);
        sourceLanguageView.setGravity(Gravity.CENTER);
        sourceLanguageView.setBackground(languagePill());
        sourceLanguageView.setOnClickListener(v -> showLanguagePicker(true));
        languageRow.addView(sourceLanguageView,
                new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));

        TextView swapView = new TextView(context);
        swapView.setText("⇄");
        swapView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 23);
        swapView.setTextColor(Color.parseColor("#4A4A4D"));
        swapView.setGravity(Gravity.CENTER);
        swapView.setContentDescription("交换翻译语言");
        swapView.setOnClickListener(v -> swapLanguages());
        languageRow.addView(swapView,
                new LayoutParams(dp(48), LayoutParams.MATCH_PARENT));

        targetLanguageView = languageCell(context);
        targetLanguageView.setGravity(Gravity.CENTER);
        targetLanguageView.setBackground(languagePill());
        targetLanguageView.setOnClickListener(v -> showLanguagePicker(false));
        languageRow.addView(targetLanguageView,
                new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));

        LinearLayout sourceRow = new LinearLayout(context);
        sourceRow.setOrientation(HORIZONTAL);
        sourceRow.setGravity(Gravity.CENTER_VERTICAL);
        sourceRow.setPadding(dp(12), dp(4), dp(12), dp(10));
        addView(sourceRow, new LayoutParams(
                LayoutParams.MATCH_PARENT, dp(54)));

        FrameLayout sourceFrame = new FrameLayout(context);
        GradientDrawable fieldBackground = new GradientDrawable();
        fieldBackground.setColor(Color.parseColor("#FCF5F8"));
        fieldBackground.setCornerRadius(dp(22));
        fieldBackground.setStroke(dp(1), Color.parseColor("#A7A0A5"));

        sourceTextView = new SelectionEditText(context);
        sourceTextView.setSingleLine(true);
        sourceTextView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        sourceTextView.setTextColor(Color.parseColor("#29272C"));
        sourceTextView.setHintTextColor(Color.parseColor("#777278"));
        sourceTextView.setGravity(Gravity.CENTER_VERTICAL);
        sourceTextView.setHint("在这里输入要翻译的内容");
        sourceTextView.setPadding(dp(16), 0, dp(46), 0);
        sourceTextView.setShowSoftInputOnFocus(false);
        sourceTextView.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        sourceTextView.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_NONE);
        sourceTextView.setBackground(fieldBackground);
        sourceFrame.addView(sourceTextView, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        TextView clearView = new TextView(context);
        clearView.setText("×");
        clearView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        clearView.setTextColor(Color.parseColor("#68636A"));
        clearView.setGravity(Gravity.CENTER);
        clearView.setContentDescription("清空原文");
        clearView.setVisibility(GONE);
        clearView.setOnClickListener(v -> {
            sourceTextView.setText("");
            sourceTextView.setSelection(0);
        });
        FrameLayout.LayoutParams clearLp = new FrameLayout.LayoutParams(
                dp(42), LayoutParams.MATCH_PARENT, Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        sourceFrame.addView(clearView, clearLp);
        sourceRow.addView(sourceFrame, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        sourceTextView.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start,
                    int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start,
                    int before, int count) {
                clearView.setVisibility(s.length() > 0 ? VISIBLE : GONE);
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

    private void showTranslationInfo() {
        new AlertDialog.Builder(getContext())
                .setTitle("翻译服务说明")
                .setMessage("本功能使用 Google ML Kit 设备端翻译。首次使用时需要联网下载语言模型，下载后可离线翻译。"
                        + "\n\n翻译原文和译文在设备本地处理，不会发送到 Google 服务器。ML Kit 可能连接 Google 服务器下载或更新模型，并发送功能使用及性能统计数据。"
                        + "\n\n本服务可能包含由 Google 提供的翻译。Google 不对翻译的准确性、可靠性、适销性、特定用途适用性或不侵权作出任何明示或默示保证。")
                .setPositiveButton("知道了", null)
                .setNeutralButton("Google 翻译网站", (dialog, which) -> {
                    try {
                        getContext().startActivity(new Intent(Intent.ACTION_VIEW,
                                Uri.parse("https://translate.google.com/")));
                    } catch (RuntimeException ignored) {
                        // The attribution remains visible even if no browser can open the link.
                    }
                })
                .show();
    }

    private GradientDrawable languagePill() {
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(Color.parseColor("#B9D0D4"));
        pill.setCornerRadius(dp(28));
        return pill;
    }

    private TextView languageCell(Context context) {
        TextView view = new TextView(context);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        view.setTextColor(Color.parseColor("#29272C"));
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
            String prefix = editable.subSequence(0, start).toString();
            BreakIterator iterator = BreakIterator.getCharacterInstance();
            iterator.setText(prefix);
            int previous = iterator.preceding(prefix.length());
            if (previous == BreakIterator.DONE) previous = start - 1;
            editable.delete(previous, start);
            sourceTextView.setSelection(previous);
        }
    }

    private void refreshLanguageLabels() {
        sourceLanguageView.setText(OnDeviceTranslationManager.languageName(sourceLanguage));
        targetLanguageView.setText(OnDeviceTranslationManager.languageName(targetLanguage) + "  ▾");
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
