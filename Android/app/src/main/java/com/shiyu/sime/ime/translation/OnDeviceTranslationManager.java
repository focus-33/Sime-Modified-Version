package com.shiyu.sime.ime.translation;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.common.model.RemoteModelManager;
import com.google.mlkit.nl.languageid.LanguageIdentification;
import com.google.mlkit.nl.languageid.LanguageIdentifier;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.TranslateRemoteModel;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Owns the on-device ML Kit translator used by Sime's live-translation mode.
 * Translation text is never sent to a cloud translation endpoint.
 */
public final class OnDeviceTranslationManager implements AutoCloseable {

    public interface Callback {
        void onTranslated(String text);
        void onFailure(Exception error);
        void onStatus(String message, boolean busy, boolean retryable);
    }

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private String sourceLanguage = AUTO_DETECT;
    private String targetLanguage = TranslateLanguage.ENGLISH;
    private Translator translator;
    private LanguageIdentifier languageIdentifier;
    private String activeSourceLanguage;

    public static final String AUTO_DETECT = "auto";
    private boolean modelReady;
    private long requestGeneration;
    private boolean closed;

    public OnDeviceTranslationManager(Context context) {
        appContext = context.getApplicationContext();
    }

    /** ML Kit's complete supported-language set, with separate Chinese UI variants. */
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
        if (AUTO_DETECT.equals(languageTag)) return "自动检测";
        if ("zh-CN".equals(languageTag)) return "中文（简体）";
        if ("zh-TW".equals(languageTag)) return "中文（繁体）";
        Locale locale = Locale.forLanguageTag(languageTag);
        String name = locale.getDisplayName(Locale.getDefault());
        return name == null || name.trim().isEmpty() ? languageTag : name;
    }

    public void setLanguages(String source, String target) {
        if (source == null || target == null) return;
        if (!AUTO_DETECT.equals(source) && source.equals(target)) return;
        List<String> supported = getSupportedLanguages();
        if ((!AUTO_DETECT.equals(source) && !supported.contains(source))
                || !supported.contains(target)) return;
        if (source.equals(sourceLanguage) && target.equals(targetLanguage)) return;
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
    }

    public void translate(String sourceText, Callback callback) {
        if (closed || callback == null) return;
        final long generation = ++requestGeneration;
        final String text = sourceText == null ? "" : sourceText;
        if (text.trim().isEmpty()) {
            mainHandler.post(() -> {
                if (isCurrent(generation)) callback.onTranslated("");
            });
            return;
        }

        if (AUTO_DETECT.equals(sourceLanguage)) {
            identifySourceAndTranslate(text, generation, callback);
        } else {
            translateWithLanguage(text, sourceLanguage, generation, callback);
        }
    }

    private void identifySourceAndTranslate(String text, long generation, Callback callback) {
        try {
            if (languageIdentifier == null) {
                languageIdentifier = LanguageIdentification.getClient();
            }
            languageIdentifier.identifyLanguage(text)
                    .addOnSuccessListener(languageTag -> {
                        if (!isCurrent(generation)) return;
                        String detected = toTranslationLanguage(languageTag);
                        if (detected == null) {
                            postTranslated(generation, callback, "");
                            return;
                        }
                        translateWithLanguage(text, detected, generation, callback);
                    })
                    .addOnFailureListener(error -> postTranslated(generation, callback, ""));
        } catch (RuntimeException error) {
            postTranslated(generation, callback, "");
        }
    }

    private String toTranslationLanguage(String languageTag) {
        if (languageTag == null || languageTag.isEmpty() || "und".equals(languageTag)) return null;
        if (languageTag.startsWith("zh")) return TranslateLanguage.CHINESE;
        String primary = Locale.forLanguageTag(languageTag).getLanguage();
        return TranslateLanguage.getAllLanguages().contains(primary) ? primary : null;
    }

    private void translateWithLanguage(String text, String resolvedSource,
            long generation, Callback callback) {
        if (!isCurrent(generation)) return;
        String normalizedSource = toTranslationLanguage(resolvedSource);
        String normalizedTarget = toTranslationLanguage(targetLanguage);
        if (normalizedSource == null) {
            postTranslated(generation, callback, "");
            return;
        }
        if (normalizedSource.equals(normalizedTarget)) {
            postTranslated(generation, callback, text);
            return;
        }
        try {
            ensureTranslator(normalizedSource);
            if (modelReady) {
                postStatus(generation, callback, "正在翻译…", true, false);
                runTranslation(text, generation, callback);
                return;
            }
            List<String> requiredLanguages = new ArrayList<>();
            if (!TranslateLanguage.ENGLISH.equals(normalizedSource)) {
                requiredLanguages.add(normalizedSource);
            }
            if (!TranslateLanguage.ENGLISH.equals(normalizedTarget)
                    && !requiredLanguages.contains(normalizedTarget)) {
                requiredLanguages.add(normalizedTarget);
            }
            ensureLanguageModels(requiredLanguages, 0, generation, text, callback);
        } catch (RuntimeException error) {
            postStatus(generation, callback, "模型准备失败，点击重试", false, true);
            mainHandler.post(() -> {
                if (isCurrent(generation)) callback.onFailure(error);
            });
        }
    }

    /**
     * Checks each language pack and downloads only missing models. ML Kit's
     * Android API exposes task completion but no documented byte percentage,
     * so the UI reports an indeterminate download state rather than inventing
     * a numeric progress value.
     */
    private void ensureLanguageModels(List<String> languages, int index,
            long generation, String text, Callback callback) {
        if (!isCurrent(generation)) return;
        if (index >= languages.size()) {
            modelReady = true;
            postStatus(generation, callback, "模型已就绪，正在翻译…", true, false);
            runTranslation(text, generation, callback);
            return;
        }

        String language = languages.get(index);
        TranslateRemoteModel model =
                new TranslateRemoteModel.Builder(language).build();
        RemoteModelManager modelManager = RemoteModelManager.getInstance();
        postStatus(generation, callback,
                "正在检查模型：" + languageName(language), true, false);
        modelManager.isModelDownloaded(model)
                .addOnSuccessListener(downloaded -> {
                    if (!isCurrent(generation)) return;
                    if (downloaded) {
                        ensureLanguageModels(languages, index + 1,
                                generation, text, callback);
                        return;
                    }
                    postStatus(generation, callback,
                            "正在下载：" + languageName(language), true, false);
                    DownloadConditions conditions =
                            new DownloadConditions.Builder().build();
                    modelManager.download(model, conditions)
                            .addOnSuccessListener(unused -> {
                                if (!isCurrent(generation)) return;
                                ensureLanguageModels(languages, index + 1,
                                        generation, text, callback);
                            })
                            .addOnFailureListener(error -> {
                                postStatus(generation, callback,
                                        "模型下载失败，点击重试", false, true);
                                mainHandler.post(() -> {
                                    if (isCurrent(generation)) callback.onFailure(error);
                                });
                            });
                })
                .addOnFailureListener(error -> {
                    postStatus(generation, callback,
                            "模型检查失败，点击重试", false, true);
                    mainHandler.post(() -> {
                        if (isCurrent(generation)) callback.onFailure(error);
                    });
                });
    }

    private void postStatus(long generation, Callback callback,
            String message, boolean busy, boolean retryable) {
        mainHandler.post(() -> {
            if (isCurrent(generation)) {
                callback.onStatus(message, busy, retryable);
            }
        });
    }

    private void postTranslated(long generation, Callback callback, String text) {
        mainHandler.post(() -> {
            if (isCurrent(generation)) callback.onTranslated(text);
        });
    }

    private void ensureTranslator(String resolvedSource) {
        if (translator != null && resolvedSource.equals(activeSourceLanguage)) return;
        closeTranslator();
        TranslatorOptions options = new TranslatorOptions.Builder()
                .setSourceLanguage(resolvedSource)
                .setTargetLanguage(targetLanguage.startsWith("zh")
                        ? TranslateLanguage.CHINESE : targetLanguage)
                .build();
        translator = Translation.getClient(options);
        activeSourceLanguage = resolvedSource;
    }

    private void runTranslation(String text, long generation, Callback callback) {
        Translator active = translator;
        if (active == null || !isCurrent(generation)) return;
        active.translate(text)
                .addOnSuccessListener(result -> mainHandler.post(() -> {
                    if (isCurrent(generation)) callback.onTranslated(result);
                }))
                .addOnFailureListener(error -> {
                    postStatus(generation, callback, "翻译失败，点击重试", false, true);
                    mainHandler.post(() -> {
                        if (isCurrent(generation)) callback.onFailure(error);
                    });
                });
    }

    private boolean isCurrent(long generation) {
        return !closed && generation == requestGeneration;
    }

    /** Release translator resources when the translation panel is closed; downloaded models remain cached. */
    public void releaseTranslator() {
        requestGeneration++;
        modelReady = false;
        closeTranslator();
        closeLanguageIdentifier();
    }

    private void closeTranslator() {
        if (translator != null) {
            translator.close();
            translator = null;
        }
        activeSourceLanguage = null;
        modelReady = false;
    }

    private void closeLanguageIdentifier() {
        if (languageIdentifier != null) {
            languageIdentifier.close();
            languageIdentifier = null;
        }
    }

    @Override
    public void close() {
        closed = true;
        requestGeneration++;
        closeTranslator();
        closeLanguageIdentifier();
    }
}
