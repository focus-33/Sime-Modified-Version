package com.shiyu.sime.ime.prefs;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;

import com.shiyu.sime.ime.ChineseLayout;

/**
 * Strongly-typed SharedPreferences wrapper. Currently exposes the
 * Chinese layout preference (QWERTY / T9). New settings are added by
 * extending this class — callers never touch string keys directly.
 */
public final class SimePrefs {

    private static final String KEY_CHINESE_LAYOUT = "chinese_layout";
    private static final String KEY_AUTO_SPACE_ENGLISH_WORDS =
            "auto_space_english_words";
    private static final String KEY_TRADITIONAL_ENABLED = "traditional_enabled";
    private static final String KEY_CLIPBOARD_ENABLED = "clipboard_enabled";
    private static final String KEY_FUZZY_PINYIN_ENABLED = "fuzzy_pinyin_enabled";
    private static final String KEY_FUZZY_PINYIN_CATEGORY_MASK =
            "fuzzy_pinyin_category_mask";
    private static final String KEY_FUZZY_PINYIN_CATEGORY_MASK_VERSION =
            "fuzzy_pinyin_category_mask_version";

    private final SharedPreferences sp;

    public SimePrefs(Context ctx) {
        this.sp = PreferenceManager.getDefaultSharedPreferences(ctx);
    }

    public ChineseLayout getChineseLayout() {
        String v = sp.getString(KEY_CHINESE_LAYOUT, ChineseLayout.T9.name());
        try {
            return ChineseLayout.valueOf(v);
        } catch (IllegalArgumentException e) {
            return ChineseLayout.T9;
        }
    }

    public void setChineseLayout(ChineseLayout l) {
        sp.edit().putString(KEY_CHINESE_LAYOUT, l.name()).apply();
    }

    /** Output traditional Chinese (placeholder; no conversion logic yet). */
    public boolean getTraditionalEnabled() {
        return sp.getBoolean(KEY_TRADITIONAL_ENABLED, false);
    }

    public void setTraditionalEnabled(boolean enabled) {
        sp.edit().putBoolean(KEY_TRADITIONAL_ENABLED, enabled).apply();
    }

    /** Whether clipboard history keeps multiple entries (default: disabled). */
    public boolean getClipboardEnabled() {
        return sp.getBoolean(KEY_CLIPBOARD_ENABLED, false);
    }

    public void setClipboardEnabled(boolean enabled) {
        sp.edit().putBoolean(KEY_CLIPBOARD_ENABLED, enabled).apply();
    }

    /** Whether fuzzy pinyin matching is enabled (default: enabled). */
    public boolean getFuzzyPinyinEnabled() {
        return sp.getBoolean(KEY_FUZZY_PINYIN_ENABLED, true);
    }

    public void setFuzzyPinyinEnabled(boolean enabled) {
        sp.edit().putBoolean(KEY_FUZZY_PINYIN_ENABLED, enabled).apply();
    }

    /** Bit mask of enabled fuzzy-pinyin rule categories (all enabled by default). */
    public int getFuzzyPinyinCategoryMask() {
        final int version = sp.getInt(KEY_FUZZY_PINYIN_CATEGORY_MASK_VERSION, 0);
        if (version < 2) {
            // Move the former ong=un bit (4) to bit 3 and discard the
            // removed xiong=xun category (bit 3).
            int oldMask = sp.getInt(KEY_FUZZY_PINYIN_CATEGORY_MASK, 0x1f);
            int migratedMask = ((oldMask & 0x07) | ((oldMask & 0x10) >> 1)) & 0x0f;
            sp.edit()
                    .putInt(KEY_FUZZY_PINYIN_CATEGORY_MASK, migratedMask)
                    .putInt(KEY_FUZZY_PINYIN_CATEGORY_MASK_VERSION, 2)
                    .apply();
            return migratedMask;
        }
        return sp.getInt(KEY_FUZZY_PINYIN_CATEGORY_MASK, 0x0f) & 0x0f;
    }

    public void setFuzzyPinyinCategoryEnabled(int category, boolean enabled) {
        if (category < 0 || category >= 4) return;
        int mask = getFuzzyPinyinCategoryMask();
        int bit = 1 << category;
        mask = enabled ? (mask | bit) : (mask & ~bit);
        sp.edit().putInt(KEY_FUZZY_PINYIN_CATEGORY_MASK, mask).apply();
    }

    /** Insert a space when an English prediction follows an English word. */
    public boolean getAutoSpaceEnglishWords() {
        return sp.getBoolean(KEY_AUTO_SPACE_ENGLISH_WORDS, true);
    }

    public void setAutoSpaceEnglishWords(boolean enabled) {
        sp.edit().putBoolean(KEY_AUTO_SPACE_ENGLISH_WORDS, enabled).apply();
    }
}
