package com.shiyu.sime;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;

import com.shiyu.sime.ime.keyboard.FuzzyPinyinSettingsActivity;
import com.shiyu.sime.ime.keyboard.SettingsKeyboardView;
import com.shiyu.sime.ime.theme.SimeTheme;
import com.shiyu.sime.ime.translation.LanguageModelManagerActivity;

/** Full-screen settings page presented as an Activity above the host application. */
public final class SettingsPageActivity extends Activity {

    private SettingsKeyboardView settingsView;
    private FuzzyPinyinSettingsActivity fuzzySettings;
    private LanguageModelManagerActivity languageModels;
    private boolean finishing;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        SimeTheme theme = SimeTheme.fromContext(this);
        getWindow().setBackgroundDrawableResource(android.R.color.transparent);
        getWindow().setNavigationBarColor(theme.keyboardBackground);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                        | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);

        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);

        settingsView = new SettingsKeyboardView(this);
        SimeService service = SimeService.getActiveService();
        settingsView.setOnLayoutChangedListener(layout -> {
            if (service != null) service.applySettingsLayout(layout);
        });
        settingsView.setOnTraditionalChangedListener(enabled -> {
            if (service != null) service.applySettingsTraditional(enabled);
        });
        settingsView.setOnExitListener(this::finishSettingsPage);
        settingsView.setOnOpenPanelListener(panelKey -> {
            if (SettingsKeyboardView.PANEL_FUZZY_PINYIN_SETTINGS.equals(panelKey)) {
                showFuzzySettings();
            } else if (SettingsKeyboardView.PANEL_LANGUAGE_MODELS.equals(panelKey)) {
                showLanguageModels();
            }
        });
        setContentView(settingsView);
    }

    private void showFuzzySettings() {
        if (fuzzySettings != null || finishing) return;
        fuzzySettings = new FuzzyPinyinSettingsActivity(
                this, settingsView, () -> fuzzySettings = null);
        fuzzySettings.start();
    }

    private void showLanguageModels() {
        if (languageModels != null || finishing) return;
        languageModels = new LanguageModelManagerActivity(
                this, settingsView, () -> languageModels = null);
        languageModels.start();
    }

    @Override
    protected void onStop() {
        super.onStop();
        SimeService service = SimeService.getActiveService();
        if (service != null) service.onSettingsPageStopped();
    }

    @Override
    public void onBackPressed() {
        if (fuzzySettings != null) {
            fuzzySettings.close();
            return;
        }
        if (languageModels != null) {
            languageModels.close();
            return;
        }
        finishSettingsPage();
    }

    private void finishSettingsPage() {
        if (finishing) return;
        finishing = true;
        if (fuzzySettings != null) fuzzySettings.close();
        if (languageModels != null) languageModels.close();
        finish();
        overridePendingTransition(
                R.anim.settings_pop_enter, R.anim.settings_pop_exit);
        SimeService service = SimeService.getActiveService();
        if (service != null) service.restoreImeAfterSettings();
    }
}
