package com.shiyu.sime.ime.translation;

import android.app.AlertDialog;
import android.content.Context;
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
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListPopupWindow;
import android.widget.ListView;
import android.widget.ProgressBar;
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
        void onRetryRequested();
    }

    private final TextView sourceLanguageView;
    private final TextView targetLanguageView;
    private final SelectionEditText sourceTextView;
    private final LinearLayout modelStatusRow;
    private final TextView modelStatusView;
    private final ProgressBar modelProgressView;

    private List<String> languages = new ArrayList<>();
    private String sourceLanguage = OnDeviceTranslationManager.AUTO_DETECT;
    private String targetLanguage = "en";
    private Listener listener;
    private boolean updatingText;
    private ListPopupWindow activeLanguagePopup;

    public LiveTranslationPanel(Context context) {
        super(context);
        setOrientation(VERTICAL);
        setBackgroundColor(Color.parseColor("#F7EAF0"));

        LinearLayout languageRow = new LinearLayout(context);
        languageRow.setOrientation(HORIZONTAL);
        languageRow.setGravity(Gravity.CENTER_VERTICAL);
        languageRow.setPadding(dp(12), dp(6), dp(12), dp(5));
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
        sourceRow.setPadding(dp(12), dp(7), dp(12), dp(5));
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

        modelStatusRow = new LinearLayout(context);
        modelStatusRow.setOrientation(HORIZONTAL);
        modelStatusRow.setGravity(Gravity.CENTER_VERTICAL);
        modelStatusRow.setPadding(dp(18), 0, dp(18), 0);
        modelStatusRow.setVisibility(GONE);
        addView(modelStatusRow, new LayoutParams(
                LayoutParams.MATCH_PARENT, dp(28)));

        modelStatusView = new TextView(context);
        modelStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        modelStatusView.setTextColor(Color.parseColor("#68636A"));
        modelStatusView.setSingleLine(true);
        modelStatusRow.addView(modelStatusView, new LayoutParams(
                0, LayoutParams.MATCH_PARENT, 1f));

        modelProgressView = new ProgressBar(context, null,
                android.R.attr.progressBarStyleHorizontal);
        modelProgressView.setIndeterminate(true);
        modelProgressView.setVisibility(GONE);
        modelStatusRow.addView(modelProgressView, new LayoutParams(
                dp(42), dp(3)));

        modelStatusRow.setOnClickListener(v -> {
            if (Boolean.TRUE.equals(modelStatusRow.getTag()) && listener != null) {
                listener.onRetryRequested();
            }
        });

        refreshLanguageLabels();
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
                || (!OnDeviceTranslationManager.AUTO_DETECT.equals(source)
                && source.equals(target))) return;
        sourceLanguage = source;
        targetLanguage = target;
        refreshLanguageLabels();
    }

    public String getSourceLanguage() { return sourceLanguage; }
    public String getTargetLanguage() { return targetLanguage; }
    public String getSourceText() { return sourceTextView.getText().toString(); }
    public int getSelectionStart() { return Math.max(0, sourceTextView.getSelectionStart()); }
    public int getSelectionEnd() { return Math.max(0, sourceTextView.getSelectionEnd()); }

    public void setModelStatus(String message, boolean busy, boolean retryable) {
        String value = message == null ? "" : message;
        modelStatusRow.setVisibility(value.isEmpty() ? GONE : VISIBLE);
        modelStatusView.setText(value);
        modelProgressView.setVisibility(busy ? VISIBLE : GONE);
        modelStatusRow.setTag(retryable);
        modelStatusRow.setClickable(retryable);
        modelStatusRow.setFocusable(retryable);
    }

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
        if (OnDeviceTranslationManager.AUTO_DETECT.equals(sourceLanguage)) return;
        String oldSource = sourceLanguage;
        sourceLanguage = targetLanguage;
        targetLanguage = oldSource;
        refreshLanguageLabels();
        if (listener != null) listener.onLanguagesChanged(sourceLanguage, targetLanguage);
    }

    /** Consume Back while a language picker is open, before IME mode handling. */
    public boolean handleSystemBack() {
        ListPopupWindow popup = activeLanguagePopup;
        if (popup == null || !popup.isShowing()) return false;
        popup.dismiss();
        activeLanguagePopup = null;
        return true;
    }

    private void showLanguagePicker(boolean source) {
        if (languages.isEmpty()) return;
        if (activeLanguagePopup != null && activeLanguagePopup.isShowing()) {
            activeLanguagePopup.dismiss();
        }

        List<String> choices = new ArrayList<>();
        if (source) choices.add(OnDeviceTranslationManager.AUTO_DETECT);
        choices.addAll(languages);
        String[] labels = new String[choices.size()];
        int selected = -1;
        String current = source ? sourceLanguage : targetLanguage;
        for (int i = 0; i < choices.size(); i++) {
            labels[i] = OnDeviceTranslationManager.languageName(choices.get(i));
            if (choices.get(i).equals(current)) selected = i;
        }

        // Anchor the picker to the language cell. An AlertDialog created from
        // an InputMethodService context can request a window token that is not
        // valid for the IME window on Android 9; an anchored popup uses the
        // already-attached candidates-view token instead.
        TextView anchor = source ? sourceLanguageView : targetLanguageView;
        ListPopupWindow popup = new ListPopupWindow(getContext());
        popup.setAnchorView(anchor);
        popup.setAdapter(new ArrayAdapter<>(getContext(),
                android.R.layout.simple_list_item_single_choice, labels));
        popup.setModal(true);
        activeLanguagePopup = popup;
        popup.setOnDismissListener(() -> {
            if (activeLanguagePopup == popup) activeLanguagePopup = null;
        });
        popup.setWidth(Math.max(anchor.getWidth(), dp(220)));
        popup.setHeight(LayoutParams.WRAP_CONTENT);
        popup.setOnItemClickListener((parent, view, which, id) -> {
            String picked = choices.get(which);
            popup.dismiss();
            if (picked.equals(source ? targetLanguage : sourceLanguage)) return;

            if (source) sourceLanguage = picked;
            else targetLanguage = picked;
            refreshLanguageLabels();
            if (listener != null) {
                listener.onLanguagesChanged(sourceLanguage, targetLanguage);
            }
        });
        popup.show();

        ListView list = popup.getListView();
        if (list != null && selected >= 0) {
            list.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
            list.setItemChecked(selected, true);
        }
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
