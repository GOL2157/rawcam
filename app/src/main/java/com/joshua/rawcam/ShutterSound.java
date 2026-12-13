package com.joshua.rawcam;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaActionSound;
import android.os.Handler;
import android.os.Looper;

/**
 * Plays the mechanical shutter. A normal photo gets the whole "ka-chak". A long exposure gets the opening at the
 * start and the closing when the exposure ends, like a real shutter. Follows the phone's silent mode like other
 * camera sounds do. If the sound cannot be set up, the system's own click is used instead.
 */
final class ShutterSound {
    private static final long LONG_MS = 300;   // From this exposure on, the two halves are played apart

    private final AudioTrack full, open, close;
    private final MediaActionSound fallback;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable closing;

    ShutterSound() {
        full = make(ShutterWave.full());
        open = make(ShutterWave.open());
        close = make(ShutterWave.close());
        fallback = full == null || open == null || close == null ? new MediaActionSound() : null;
        closing = () -> play(close);
    }

    /** exposureMs = how long the shutter stays open, 0 when it is not known (automatic). */
    void shoot(long exposureMs) {
        handler.removeCallbacks(closing);
        if (exposureMs >= LONG_MS && open != null && close != null) {
            play(open);
            handler.postDelayed(closing, exposureMs);
        } else play(full);
    }

    void release() {
        handler.removeCallbacks(closing);
        for (AudioTrack t : new AudioTrack[]{full, open, close}) if (t != null) { try { t.release(); } catch (Throwable ignored) { } }
        if (fallback != null) fallback.release();
    }

    private void play(AudioTrack t) {
        if (t == null) { if (fallback != null) fallback.play(MediaActionSound.SHUTTER_CLICK); return; }
        try {
            t.stop();
            t.reloadStaticData();
            t.play();
        } catch (Throwable e) { if (fallback != null) fallback.play(MediaActionSound.SHUTTER_CLICK); }
    }

    private static AudioTrack make(short[] pcm) {
        try {
            AudioTrack t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(ShutterWave.RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(pcm.length * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build();
            if (t.write(pcm, 0, pcm.length) != pcm.length) { t.release(); return null; }
            return t;
        } catch (Throwable e) { return null; }
    }
}
