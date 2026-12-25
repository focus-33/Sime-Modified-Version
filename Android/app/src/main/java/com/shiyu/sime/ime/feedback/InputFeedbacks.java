package com.shiyu.sime.ime.feedback;

import android.view.HapticFeedbackConstants;
import android.view.View;

/**
 * Key-press feedback delegated to Android's system haptic-feedback settings.
 * Sime does not specify vibration duration, amplitude, or a custom pattern.
 */
public final class InputFeedbacks {

    private InputFeedbacks() {}

    /** Ask Android to perform its standard keyboard-tap haptic feedback. */
    public static void onKeyPress(View view) {
        if (view != null) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        }
    }

    /**
     * Wrap a click listener so the system's default click sound is
     * suppressed and Android's standard keyboard-tap haptic feedback is used.
     */
    public static void wireClick(View view, Runnable action) {
        view.setSoundEffectsEnabled(false);
        view.setOnClickListener(v -> {
            onKeyPress(v);
            action.run();
        });
    }
}
