package com.fantstudios.normalcamera;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaActionSound;
import android.media.SoundPool;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;

/**
 * Plays the mechanical shutter. A normal photo gets the whole "ka-chak". A long exposure gets the opening at the
 * start and the closing when the exposure ends, like a real shutter. It plays on the media volume, so the phone's
 * ringer switch does not mute it (switch it off in Settings to shoot silently). If the sound is not ready or fails,
 * the system's own click is used instead.
 */
final class ShutterSound {
    private static final long LONG_MS = 300;   // From this exposure on, the two halves are played apart

    private final SoundPool pool;
    private final int full, open, close;
    private final MediaActionSound fallback = new MediaActionSound();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable closing;

    ShutterSound(Context c) {
        SoundPool p = null;
        int f = 0, o = 0, k = 0;
        try {
            p = new SoundPool.Builder().setMaxStreams(2).setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build();
            f = load(p, c, "shutter_full.wav", ShutterWave.full());
            o = load(p, c, "shutter_open.wav", ShutterWave.open());
            k = load(p, c, "shutter_close.wav", ShutterWave.close());
        } catch (Throwable e) { Log.w("RawCam", "Shutter sound not available: " + e); }
        pool = p; full = f; open = o; close = k;
        closing = () -> play(this.close);
    }

    /** exposureMs = how long the shutter stays open, 0 when it is not known (automatic). */
    void shoot(long exposureMs) {
        handler.removeCallbacks(closing);
        if (exposureMs >= LONG_MS && open != 0 && close != 0) {
            play(open);
            handler.postDelayed(closing, exposureMs);
        } else play(full);
    }

    void release() {
        handler.removeCallbacks(closing);
        if (pool != null) pool.release();
        fallback.release();
    }

    private void play(int id) {
        int stream = 0;
        try { if (pool != null && id != 0) stream = pool.play(id, 1f, 1f, 1, 0, 1f); } catch (Throwable ignored) { }
        if (stream == 0) {   // Not loaded (yet) or refused
            Log.w("RawCam", "Shutter sound not played, using the system click");
            fallback.play(MediaActionSound.SHUTTER_CLICK);
        }
    }

    private static int load(SoundPool pool, Context c, String name, short[] pcm) throws Exception {
        File f = new File(c.getCacheDir(), name);
        try (FileOutputStream out = new FileOutputStream(f)) { out.write(ShutterWave.wav(pcm)); }
        return pool.load(f.getAbsolutePath(), 1);
    }
}
