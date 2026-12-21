package com.shiyu.sime.ime.feedback;

/**
 * Vibration parameters controlled by Sime itself.
 *
 * <p>AMPLITUDE is used on Android 8.0+ and ranges from 1 (weak) to
 * 255 (strong). DURATION_MS controls the pulse length.
 */
public final class VibrationSettings {

    /** Vibration strength: 1 = weakest, 255 = strongest. Default: moderate. */
    public static final int AMPLITUDE = 180;

    /** Key-press vibration duration in milliseconds. */
    public static final long DURATION_MS = 18L;

    private VibrationSettings() {}
}
