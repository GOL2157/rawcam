package com.fantstudios.normalcamera;

import android.content.Context;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;

/**
 * Short vibrations for the dials, straight from the phone's vibration motor. This works even when the phone's
 * "touch feedback" setting is off (that setting only mutes the view-based haptics); the switch in Settings is
 * what turns it on or off here.
 */
final class Buzz {
    private final Vibrator v;
    private final boolean amplitude;

    Buzz(Context c) {
        Vibrator got = null;
        try { got = c.getSystemService(Vibrator.class); } catch (Throwable ignored) { }
        v = got != null && got.hasVibrator() ? got : null;
        amplitude = v != null && v.hasAmplitudeControl();
    }

    boolean available() { return v != null; }

    /** The lightest tick: a dial passing a mark. */
    void tick() { buzz(VibrationEffect.EFFECT_TICK, 7, 70); }

    /** A firmer tap: a long mark. */
    void click() { buzz(VibrationEffect.EFFECT_CLICK, 12, 140); }

    /** The strongest: the end of the range. */
    void bump() { buzz(VibrationEffect.EFFECT_HEAVY_CLICK, 24, 255); }

    private void buzz(int effect, long ms, int strength) {
        if (v == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 30 && v.areAllEffectsSupported(effect) == Vibrator.VIBRATION_EFFECT_SUPPORT_YES)
                v.vibrate(VibrationEffect.createPredefined(effect));
            else
                v.vibrate(VibrationEffect.createOneShot(ms, amplitude ? strength : VibrationEffect.DEFAULT_AMPLITUDE));
        } catch (Throwable ignored) { }
    }
}
