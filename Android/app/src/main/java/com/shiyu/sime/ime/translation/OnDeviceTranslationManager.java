package com.shiyu.sime.ime.translation;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import openccjava.OpenCC;

/**
 * Coordinates on-device ML Kit translation and local OpenCC script conversion.
 * Translation text is never sent to a cloud translation endpoint.
 */
public final class OnDeviceTranslationManager implements AutoCloseable {

    public interface Callback {
        void onTranslated(String text);
        void onFailure(Exception error);
    }

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private String sourceLanguage = "zh-CN";
    private String targetLanguage = TranslateLanguage.ENGLISH;
    private Translator translator;
    private boolean modelReady;
    private long requestGeneration;
    private boolean closed;
    private final ExecutorService scriptConversionExecutor =
            Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "sime-opencc");
                thread.setDaemon(true);
                return thread;
            });
    private Future<?> scriptConversionTask;

    public OnDeviceTranslationManager(Context context) {
        appContext = context.getApplicationContext();
    }

    /** ML Kit languages plus locally supported Chinese script variants. */
    public static List<String> getSupportedLanguages() {
        List<String> languages = new ArrayList<>(TranslateLanguage.getAllLanguages());
        languages.remove(TranslateLanguage.CHINESE);
        languages.add("zh-CN");
        languages.add("zh-TW");
        Collections.sort(languages, (a, b) ->
                languageName(a).compareToIgnoreCase(languageName(b)));
        return Collections.unmodifiableList(languages);
    }

    public static String languageName(String languageTag) {
        if ("zh-CN".equals(languageTag)) return "中文（简体）";
        if ("zh-TW".equals(languageTag)) return "中文（繁体）";
        Locale locale = Locale.forLanguageTag(languageTag);
        String name = locale.getDisplayName(Locale.getDefault());
        return name == null || name.trim().isEmpty() ? languageTag : name;
    }

    public void setLanguages(String source, String target) {
        if (source == null || target == null || source.equals(target)) return;
        List<String> supported = getSupportedLanguages();
        if (!supported.contains(source) || !supported.contains(target)) return;
        if (source.equals(sourceLanguage) && target.equals(targetLanguage)) return;
        cancelScriptConversion();
        sourceLanguage = source;
        targetLanguage = target;
        requestGeneration++;
        modelReady = false;
        closeTranslator();
    }

    public String getSourceLanguage() {
        return sourceLanguage;
    }

    public String getTargetLanguage() {
        return targetLanguage;
    }

    /** Invalidates an in-flight result without destroying the cached model. */
    public void cancelPending() {
        requestGeneration++;
        cancelScriptConversion();
    }

    private void cancelScriptConversion() {
        if (scriptConversionTask != null) {
            scriptConversionTask.cancel(true);
            scriptConversionTask = null;
        }
    }

    public void translate(String sourceText, Callback callback) {
        if (closed || callback == null) return;
        final long generation = ++requestGeneration;
        cancelScriptConversion();
        final String text = sourceText == null ? "" : sourceText;
        if (text.trim().isEmpty()) {
            mainHandler.post(() -> {
                if (isCurrent(generation)) callback.onTranslated("");
            });
            return;
        }

        if (isChineseVariant(sourceLanguage) && isChineseVariant(targetLanguage)) {
            translateChineseScript(text, generation, callback);
            return;
        }

        try {
            ensureTranslator();
            if (modelReady) {
                runTranslation(text, generation, callback);
                return;
            }

            DownloadConditions conditions = new DownloadConditions.Builder().build();
            translator.downloadModelIfNeeded(conditions)
                    .addOnSuccessListener(unused -> {
                        if (!isCurrent(generation)) return;
                        modelReady = true;
                        runTranslation(text, generation, callback);
                    })
                    .addOnFailureListener(error -> mainHandler.post(() -> {
                        if (isCurrent(generation)) callback.onFailure(error);
                    }));
        } catch (RuntimeException error) {
            mainHandler.post(() -> {
                if (isCurrent(generation)) callback.onFailure(error);
            });
        }
    }

    private void translateChineseScript(String text, long generation, Callback callback) {
        // OpenCC performs phrase-aware conversion locally; no ML Kit model is needed.
        final String config = "zh-TW".equals(targetLanguage) ? "s2twp" : "tw2sp";
        try {
            scriptConversionTask = scriptConversionExecutor.submit(() -> {
                try {
                    String converted = OpenCC.convert(text, config);
                    mainHandler.post(() -> {
                        if (isCurrent(generation)) callback.onTranslated(converted);
                    });
                } catch (Exception error) {
                    mainHandler.post(() -> {
                        if (isCurrent(generation)) callback.onFailure(error);
                    });
                }
            });
        } catch (RuntimeException error) {
            mainHandler.post(() -> {
                if (isCurrent(generation)) callback.onFailure(error);
            });
        }
    }

    private void ensureTranslator() {
        if (translator != null) return;
        // ML Kit officially lists only "zh". Map Chinese regional source
        // variants to that code when translating to a non-Chinese language.
        String mlKitSource = isChineseVariant(sourceLanguage)
                ? TranslateLanguage.CHINESE : sourceLanguage;
        String mlKitTarget = isChineseVariant(targetLanguage)
                ? TranslateLanguage.CHINESE : targetLanguage;
        TranslatorOptions options = new TranslatorOptions.Builder()
                .setSourceLanguage(mlKitSource)
                .setTargetLanguage(mlKitTarget)
                .build();
        translator = Translation.getClient(options);
    }

    private static boolean isChineseVariant(String language) {
        return "zh-CN".equals(language) || "zh-TW".equals(language);
    }

    private void runTranslation(String text, long generation, Callback callback) {
        Translator active = translator;
        if (active == null || !isCurrent(generation)) return;
        active.translate(text)
                .addOnSuccessListener(result ->
                        deliverTranslatedResult(result, generation, callback))
                .addOnFailureListener(error -> mainHandler.post(() -> {
                    if (isCurrent(generation)) callback.onFailure(error);
                }));
    }

    private void deliverTranslatedResult(String text, long generation, Callback callback) {
        if (!"zh-TW".equals(targetLanguage)) {
            mainHandler.post(() -> {
                if (isCurrent(generation)) callback.onTranslated(text);
            });
            return;
        }

        // ML Kit's Chinese model returns its generic Chinese script. Convert
        // the completed translation to Taiwan Traditional before displaying it.
        try {
            scriptConversionTask = scriptConversionExecutor.submit(() -> {
                try {
                    String converted = OpenCC.convert(text, "s2twp");
                    mainHandler.post(() -> {
                        if (isCurrent(generation)) callback.onTranslated(converted);
                    });
                } catch (Exception error) {
                    mainHandler.post(() -> {
                        if (isCurrent(generation)) callback.onFailure(error);
                    });
                }
            });
        } catch (RuntimeException error) {
            mainHandler.post(() -> {
                if (isCurrent(generation)) callback.onFailure(error);
            });
        }
    }

    private boolean isCurrent(long generation) {
        return !closed && generation == requestGeneration;
    }

    /** Release translator resources when the translation panel is closed; downloaded models remain cached. */
    public void releaseTranslator() {
        requestGeneration++;
        cancelScriptConversion();
        modelReady = false;
        closeTranslator();
    }

    private void closeTranslator() {
        if (translator != null) {
            translator.close();
            translator = null;
        }
    }

    @Override
    public void close() {
        closed = true;
        requestGeneration++;
        cancelScriptConversion();
        scriptConversionExecutor.shutdownNow();
        closeTranslator();
    }
}
