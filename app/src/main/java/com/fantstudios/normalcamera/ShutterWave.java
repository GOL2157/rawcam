package com.fantstudios.normalcamera;

import java.util.Random;

/**
 * A DSLR shutter, made from scratch (no recording) out of shaped noise, the way the real thing sounds:
 * the mirror flips up (a dull thud, then a sharp clack against its stop), the two curtains tick open and shut,
 * and the mirror drops back (a softer thud and clack). No pure tones, which is what makes a sound electronic.
 * Mono, 16-bit, 44.1 kHz.
 */
final class ShutterWave {
    private ShutterWave() { }

    static final int RATE = 44100;

    /** Mirror up and the first curtain: the start of a long exposure. */
    static short[] open() {
        float[] out = new float[sec(0.14f)];
        add(out, 0, mirrorUp(1f));
        add(out, sec(0.024f), tick(0.8f, 31));
        return finish(room(out));
    }

    /** The second curtain and the mirror coming back: the end of a long exposure. */
    static short[] close() {
        float[] out = new float[sec(0.16f)];
        add(out, 0, tick(0.7f, 32));
        add(out, sec(0.034f), mirrorDown(1f));
        return finish(room(out));
    }

    /** The whole shutter for an ordinary photo. */
    static short[] full() {
        float[] out = new float[sec(0.24f)];
        add(out, 0, mirrorUp(1f));
        add(out, sec(0.024f), tick(0.8f, 31));    // First curtain
        add(out, sec(0.033f), tick(0.65f, 32));   // Second curtain, a fast shutter's gap later
        add(out, sec(0.075f), mirrorDown(0.85f));
        return finish(room(out));
    }

    /** The mirror flipping up: a thud, with the clack of it hitting its stop just after. */
    private static float[] mirrorUp(float amp) {
        float[] out = new float[sec(0.08f)];
        add(out, 0, thud(1f * amp, 21));
        add(out, sec(0.007f), clack(0.9f * amp, 22));
        return out;
    }

    /** The mirror dropping back: the same, softer and duller. */
    private static float[] mirrorDown(float amp) {
        float[] out = new float[sec(0.08f)];
        add(out, 0, thud(0.75f * amp, 23));
        add(out, sec(0.006f), clack(0.5f * amp, 24));
        return out;
    }

    /** A dull knock: low-passed noise plus a rumble of the camera body. */
    private static float[] thud(float amp, long seed) {
        float[] a = norm(biquad(burst(seed, 0.07f, 0.0008f, 0.010f), LOW, 330, 0.7f), 1f);
        float[] b = norm(biquad(burst(seed + 100, 0.05f, 0.0005f, 0.005f), LOW, 1100, 0.7f), 0.5f);
        float[] c = norm(biquad(burst(seed + 200, 0.07f, 0.0006f, 0.016f), BAND, 150, 1.1f), 0.8f);
        float[] out = new float[a.length];
        add(out, 0, a); add(out, 0, b); add(out, 0, c);
        return scale(out, amp / 1.8f);
    }

    /** A sharp, short crack: the mid and upper band of noise, over in a few milliseconds. */
    private static float[] clack(float amp, long seed) {
        float[] a = norm(biquad(burst(seed, 0.03f, 0.0002f, 0.0024f), BAND, 2300, 0.9f), 0.9f);
        float[] b = norm(biquad(burst(seed + 100, 0.02f, 0.0002f, 0.0016f), BAND, 4800, 0.8f), 0.55f);
        float[] c = norm(biquad(burst(seed + 200, 0.02f, 0.0001f, 0.0009f), HIGH, 3000, 0.7f), 0.45f);
        float[] out = new float[a.length];
        add(out, 0, a); add(out, 0, b); add(out, 0, c);
        return scale(out, amp / 1.5f);
    }

    /** A curtain: a very short bright tick with a little body behind it. */
    private static float[] tick(float amp, long seed) {
        float[] a = norm(biquad(burst(seed, 0.02f, 0.0001f, 0.0011f), HIGH, 1800, 0.7f), 0.75f);
        float[] b = norm(biquad(burst(seed + 100, 0.025f, 0.0001f, 0.0019f), BAND, 3300, 1.1f), 0.6f);
        float[] c = norm(biquad(burst(seed + 200, 0.03f, 0.0003f, 0.006f), BAND, 900, 2f), 0.25f);
        float[] out = new float[c.length];
        add(out, 0, a); add(out, 0, b); add(out, 0, c);
        return scale(out, amp / 1.2f);
    }

    /** The little cavity of the camera body: a few quick, dull echoes, then a touch of saturation to glue it together. */
    private static float[] room(float[] x) {
        float[] y = x.clone();
        int[] at = {sec(0.0023f), sec(0.0051f), sec(0.0097f)};
        float[] g = {0.22f, 0.14f, 0.08f};
        float[] dull = biquad(x, LOW, 2600, 0.7f);
        for (int k = 0; k < at.length; k++) add(y, at[k], scale(dull, g[k]));
        double knee = Math.tanh(1.6);
        for (int i = 0; i < y.length; i++) y[i] = (float) (Math.tanh(1.6 * y[i]) / knee);
        return y;
    }

    // ---- building blocks ----

    private static final int LOW = 0, HIGH = 1, BAND = 2;

    /** White noise that rises quickly and dies away exponentially. */
    private static float[] burst(long seed, float length, float attack, float decay) {
        Random rnd = new Random(seed);
        float[] out = new float[sec(length)];
        for (int i = 0; i < out.length; i++) {
            double t = i / (double) RATE;
            out[i] = (rnd.nextFloat() * 2 - 1) * (float) ((1 - Math.exp(-t / attack)) * Math.exp(-t / decay));
        }
        return out;
    }

    /** Second-order filter (RBJ cookbook). */
    private static float[] biquad(float[] x, int type, float f0, float q) {
        double w = 2 * Math.PI * f0 / RATE, cos = Math.cos(w), alpha = Math.sin(w) / (2 * q);
        double b0, b1, b2, a0 = 1 + alpha, a1 = -2 * cos, a2 = 1 - alpha;
        if (type == LOW) { b0 = (1 - cos) / 2; b1 = 1 - cos; b2 = b0; }
        else if (type == HIGH) { b0 = (1 + cos) / 2; b1 = -(1 + cos); b2 = b0; }
        else { b0 = alpha; b1 = 0; b2 = -alpha; }
        float[] y = new float[x.length];
        double x1 = 0, x2 = 0, y1 = 0, y2 = 0;
        for (int i = 0; i < x.length; i++) {
            double o = (b0 * x[i] + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2) / a0;
            x2 = x1; x1 = x[i]; y2 = y1; y1 = o;
            y[i] = (float) o;
        }
        return y;
    }

    /** Scales so the biggest sample is `peak`. */
    private static float[] norm(float[] x, float peak) {
        float m = 1e-6f;
        for (float v : x) m = Math.max(m, Math.abs(v));
        return scale(x, peak / m);
    }

    private static float[] scale(float[] x, float g) {
        float[] y = new float[x.length];
        for (int i = 0; i < x.length; i++) y[i] = x[i] * g;
        return y;
    }

    /** Peak to 0.85, a very short fade in and a short fade out (so it never pops), as 16-bit samples. */
    private static short[] finish(float[] x) {
        int end = x.length;
        while (end > 1 && Math.abs(x[end - 1]) < 0.002f) end--;     // Trim the silence at the end
        float peak = 0.0001f;
        for (int i = 0; i < end; i++) peak = Math.max(peak, Math.abs(x[i]));
        short[] pcm = new short[end];
        int fadeIn = sec(0.0004f), fadeOut = Math.min(end, sec(0.008f));
        for (int i = 0; i < end; i++) {
            float v = x[i] / peak * 0.85f;
            if (i < fadeIn) v *= i / (float) fadeIn;
            if (i >= end - fadeOut) v *= (end - 1 - i) / (float) fadeOut;
            pcm[i] = (short) Math.round(Math.max(-1, Math.min(1, v)) * 32767);
        }
        return pcm;
    }

    /** The samples as a WAV file (mono, 16-bit), for the sound player. */
    static byte[] wav(short[] pcm) {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(44 + pcm.length * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put(new byte[]{'R', 'I', 'F', 'F'}).putInt(36 + pcm.length * 2).put(new byte[]{'W', 'A', 'V', 'E', 'f', 'm', 't', ' '});
        b.putInt(16).putShort((short) 1).putShort((short) 1).putInt(RATE).putInt(RATE * 2).putShort((short) 2).putShort((short) 16);
        b.put(new byte[]{'d', 'a', 't', 'a'}).putInt(pcm.length * 2);
        for (short s : pcm) b.putShort(s);
        return b.array();
    }

    private static int sec(float s) { return Math.round(s * RATE); }

    private static void add(float[] to, int at, float[] part) {
        for (int i = 0; i < part.length && at + i < to.length; i++) to[at + i] += part[i];
    }
}
