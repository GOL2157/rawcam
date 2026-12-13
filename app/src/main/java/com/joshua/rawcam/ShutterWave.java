package com.joshua.rawcam;

import java.util.Random;

/**
 * A mechanical camera shutter, made from scratch (no recording): the mirror slapping up, the first curtain
 * snapping open and the second curtain closing. Mono, 16-bit, 44.1 kHz.
 */
final class ShutterWave {
    private ShutterWave() { }

    static final int RATE = 44100;
    private static final float GAP = 0.052f;   // Seconds between the curtains in the one-piece click

    /** Mirror slap and the first curtain: the start of a long exposure. */
    static short[] open() { return finish(openPart(), 0.15f); }

    /** The second curtain: the end of a long exposure. */
    static short[] close() { return finish(closePart(), 0.1f); }

    /** The whole "ka-chak" for an ordinary photo. */
    static short[] full() {
        float[] a = openPart(), b = closePart();
        int at = Math.round(GAP * RATE);
        float[] all = new float[Math.max(a.length, at + b.length)];
        add(all, 0, a);
        add(all, at, b);
        return finish(all, 0.15f);
    }

    private static float[] openPart() {
        float[] out = new float[sec(0.16f)];
        add(out, 0, slap());
        add(out, sec(0.021f), curtain(0.85f, 1f));
        add(out, sec(0.034f), curtain(0.28f, 0.7f));   // The spring settling
        return out;
    }

    private static float[] closePart() {
        float[] out = new float[sec(0.12f)];
        add(out, 0, curtain(0.62f, 0.85f));
        add(out, sec(0.004f), thump(230f, 150f, 0.010f, 0.30f, 0.04f));
        return out;
    }

    /** The mirror: a low knock with a short burst of noise on top. */
    private static float[] slap() {
        float[] body = thump(170f, 78f, 0.024f, 0.85f, 0.11f);
        float[] knock = noise(0.03f, 0.006f, 0.55f, 0.35f, 11);
        float[] out = new float[body.length];
        add(out, 0, body);
        add(out, 0, knock);
        return out;
    }

    /** A sine that falls in pitch and dies away. */
    private static float[] thump(float from, float to, float decay, float amp, float length) {
        float[] out = new float[sec(length)];
        double phase = 0;
        for (int i = 0; i < out.length; i++) {
            double t = i / (double) RATE;
            double f = to + (from - to) * Math.exp(-t / (decay * 0.8));
            phase += 2 * Math.PI * f / RATE;
            out[i] = (float) (Math.sin(phase) * Math.exp(-t / decay) * amp);
        }
        return out;
    }

    /** Noise with a one-pole low-pass (smooth = 0 is white noise) and a decaying envelope. */
    private static float[] noise(float length, float decay, float amp, float smooth, long seed) {
        Random rnd = new Random(seed);
        float[] out = new float[sec(length)];
        float low = 0;
        for (int i = 0; i < out.length; i++) {
            float w = rnd.nextFloat() * 2 - 1;
            low += (w - low) * (1 - smooth);
            out[i] = low * (float) Math.exp(-(i / (double) RATE) / decay) * amp;
        }
        return out;
    }

    /** A curtain: a sharp bright click plus the ring of the metal around it. */
    private static float[] curtain(float amp, float decayScale) {
        float[] out = new float[sec(0.09f)];
        Random rnd = new Random(7);
        float last = 0;
        for (int i = 0; i < out.length; i++) {
            float w = rnd.nextFloat() * 2 - 1;
            float hp = w - last;                           // First difference: only the high end is left
            last = w;
            out[i] += hp * (float) Math.exp(-(i / (double) RATE) / (0.0035 * decayScale)) * 0.5f * amp;
        }
        float[] hz = {1850, 2900, 4300, 6100}, tau = {0.014f, 0.011f, 0.008f, 0.006f}, g = {0.34f, 0.30f, 0.20f, 0.14f};
        for (int k = 0; k < hz.length; k++) {
            for (int i = 0; i < out.length; i++) {
                double t = i / (double) RATE;
                out[i] += (float) (Math.sin(2 * Math.PI * hz[k] * t) * Math.exp(-t / (tau[k] * decayScale)) * g[k] * amp);
            }
        }
        return out;
    }

    /** Peak to 0.85, a very short fade in and a short fade out (so it never pops), as 16-bit samples. */
    private static short[] finish(float[] x, float tail) {
        int end = x.length;
        while (end > 1 && Math.abs(x[end - 1]) < 0.002f) end--;     // Trim the silence at the end
        float peak = 0.0001f;
        for (int i = 0; i < end; i++) peak = Math.max(peak, Math.abs(x[i]));
        short[] pcm = new short[end];
        int fadeIn = sec(0.0006f), fadeOut = Math.min(end, sec(0.008f));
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
