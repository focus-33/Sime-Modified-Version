package com.shiyu.sime.ime.feedback;

import android.content.Context;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.View;

/**
 * Process-global key-press feedback. Sime controls vibration directly
 * through Vibrator, including the vibration amplitude.
 */
public final class InputFeedbacks {

    private static volatile Vibrator vibrator;

    private InputFeedbacks() {}

    /** Fire a short vibration on key DOWN using Sime's configured strength. */
    public static void onKeyPress(View view) {
        if (view == null) return;
        Vibrator service = vibrator;
        if (service == null) {
            Context appContext = view.getContext().getApplicationContext();
            Object systemService = appContext.getSystemService(Context.VIBRATOR_SERVICE);
            if (!(systemService instanceof Vibrator)) return;
            service = (Vibrator) systemService;
            vibrator = service;
        }
        if (!service.hasVibrator()) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                service.vibrate(VibrationEffect.createOneShot(
                        VibrationSettings.DURATION_MS,
                        VibrationSettings.AMPLITUDE));
            } else {
                // Compatibility for Android 7.x; Android 8.0+ supports amplitude.
                service.vibrate(VibrationSettings.DURATION_MS);
            }
        } catch (RuntimeException ignored) {
            // Vibration must never interrupt keyboard input.
        }
    }

    /**
     * Wrap a click listener so the system's default click sound is
     * suppressed and our vibration fires instead. Use this for any
     * clickable that isn't a KeyView (candidates, toolbar buttons, etc.).
     */
    public static void wireClick(View view, Runnable action) {
        view.setSoundEffectsEnabled(false);
        view.setOnClickListener(v -> {
            onKeyPress(v);
            action.run();
        });
    }
}
