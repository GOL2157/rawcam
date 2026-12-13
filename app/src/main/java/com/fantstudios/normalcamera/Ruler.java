package com.fantstudios.normalcamera;

import java.util.Locale;

/**
 * One ruler dial. A tick is one step; the value in the center is the setting.
 * Every ruler has the same tick size: a long labelled tick every 10 ticks, a medium one at 5.
 */
abstract class Ruler {
    final int k;          // How far a hard flick travels
    int min, max;         // Valid ticks
    float pos;            // Center tick (fractional while scrolling)
    boolean enabled = true;
    float tp = 0;   // Pixels between ticks; 0 = the default pitch
    int felt = Integer.MIN_VALUE;   // Last tick the finger passed (for the haptic tick)

    Ruler(int k, int min, int max) { this.k = k; this.min = min; this.max = max; }

    abstract boolean major(int t);
    abstract boolean medium(int t);
    abstract String label(int t);

    String valueText(int t) { return label(t); }
    boolean ok(int t) { return t >= min && t <= max; }
    float clampPos(float p) { return Math.max(min, Math.min(max, p)); }
    int snap(float p) { return Math.max(min, Math.min(max, Math.round(p))); }
    int step(int t, int s) { return Math.max(min, Math.min(max, t + s)); }
    int tick() { return snap(pos); }

    static String trim(double x, int decimals) {
        String s = String.format(Locale.US, "%." + decimals + "f", x);
        if (s.contains(".")) s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return s;
    }

    /** 30" down to 1/10 in 0.1" steps, then 1/11, 1/12 ... 1/10000. Any value in between is a real shutter time. */
    static final class Shutter extends Ruler {
        static final int N = 300 + 9990;
        Shutter() { super(16, 0, N - 1); }
        static double seconds(int i) { return i <= 299 ? 30 - i * 0.1 : 1.0 / (i - 289); }
        long ns(int i) { return Math.round(seconds(i) * 1e9); }
        boolean major(int i) { return i <= 299 ? i % 10 == 0 || i == 299 : (i - 289) % 10 == 0; }
        boolean medium(int i) { return i <= 299 ? i % 10 == 5 : (i - 289) % 10 == 5; }
        String label(int i) {
            if (i <= 299) return i == 299 ? "1/10" : trim(30 - i * 0.1, 1) + "\"";
            return "1/" + (i - 289);
        }
        void limit(long minNs, long maxNs) {
            int lo = 0, hi = N - 1;
            while (lo < N - 1 && seconds(lo) * 1e9 > maxNs) lo++;
            while (hi > 0 && seconds(hi) * 1e9 < minNs) hi--;
            min = lo;
            max = Math.max(lo, hi);
        }
        void nearest(double sec) {
            int best = min;
            double bestDiff = Double.MAX_VALUE;
            for (int i = min; i <= max; i++) {
                double d = Math.abs(Math.log(seconds(i) / sec));
                if (d < bestDiff) { bestDiff = d; best = i; }
            }
            pos = best;
        }
    }

    /** ISO 50 to 19200 in steps of 1. */
    static final class Iso extends Ruler {
        Iso() { super(16, -49, Integer.MAX_VALUE / 4); }   // A tick is ISO - 50 (saved settings keep their meaning); real limits come from limit()
        int value(int t) { return 50 + t; }
        boolean major(int t) { return (50 + t) % 10 == 0; }
        boolean medium(int t) { return (50 + t) % 10 == 5; }
        String label(int t) { return String.valueOf(50 + t); }
        /** lo..hi = SENSOR_INFO_SENSITIVITY_RANGE exactly. Nothing is added above hi (no digital gain). */
        void limit(int lo, int hi) {
            min = Math.max(1, lo) - 50;
            max = Math.max(min, hi - 50);
            pos = clampPos(pos);
        }
        void nearest(double iso) { pos = Math.max(min, Math.min(max, Math.round(iso) - 50)); }
    }

    /** Focus distance: tick 0 is 0.001 m, then 1 tick = 1 cm from 0.01 m to 10 m, then a gap and infinity. */
    static final class Focus extends Ruler {
        static final int INF = 1010;
        private float nearestDiopters;
        Focus() { super(4, 0, INF); }
        static double meters(int t) { return t == 0 ? 0.001 : t / 100.0; }
        boolean major(int t) { return t % 10 == 0; }
        boolean medium(int t) { return t % 10 == 5; }
        String label(int t) { return t == INF ? "∞" : trim(meters(t), 3) + "m"; }
        @Override String valueText(int t) { return enabled ? label(t) : "FIXED"; }   // Fixed focus / no manual focus
        @Override boolean ok(int t) { return enabled && ((t >= min && t <= 1000) || t == INF); }
        @Override int snap(float p) {
            int t = Math.max(min, Math.min(INF, Math.round(p)));
            if (t > 1000 && t < INF) t = t < 1005 ? 1000 : INF;
            return t;
        }
        @Override int step(int t, int s) {
            if (s > 0 && t == 1000) return INF;
            if (s < 0 && t == INF) return 1000;
            return Math.max(min, Math.min(INF, t + s));
        }
        double diopters(int t) { return t == INF || !enabled ? 0 : Math.min(nearestDiopters, 1.0 / meters(t)); }
        /** Keeps a focus distance (e.g. one the camera reported) inside 0 (infinity) .. the lens's closest focus, in diopters. */
        float clampDiopters(float d) { return enabled ? Math.max(0f, Math.min(nearestDiopters, d)) : 0f; }
        /**
         * closest = LENS_INFO_MINIMUM_FOCUS_DISTANCE in diopters (0 or unknown = the lens cannot change focus);
         * manual = the camera accepts manual focus distances. Without both the dial is disabled and shows FIXED.
         */
        void limit(float closest, boolean manual) {
            enabled = manual && closest > 0;
            if (!enabled) closest = 0;
            nearestDiopters = Math.max(0, closest);
            // First centimetre tick the lens can really reach (tick 0, 0.001 m, only for a lens that gets there)
            double cm = Math.ceil(100.0 / closest - 1e-3);
            min = !enabled ? INF : closest >= 999.9f ? 0 : cm > 1000 ? INF : Math.max(1, (int) cm);   // Farther than 10 m: only infinity is left
            pos = enabled ? clampPos(pos) : INF;
        }
        void nearest(double diopters) {
            if (!enabled || diopters < 0.005) { pos = INF; return; }
            long t = Math.round(100.0 / diopters);
            pos = t > 1000 ? INF : Math.max(min, (int) t);
        }
    }

    /** LED power, 0 (off) to 100 %. */
    static final class Power extends Ruler {
        Power() { super(60, 0, 4); tp = 58; }   // OFF, MANUAL, FAST, HSS, CONT
        boolean major(int t) { return true; }
        boolean medium(int t) { return false; }
        String label(int t) { return t == 0 ? "OFF" : t == 1 ? "MANUAL" : t == 2 ? "FAST" : t == 3 ? "HYBRID" : "CONT"; }
        @Override String valueText(int t) { return label(t); }
    }

    /** How long the LED stays lit: 1" to 1/1000. */
    /** Flash frequency: 1 Hz to 1000 Hz. One flash lasts 1 / frequency seconds. */
    /** Crop zoom: 1.00x to 2.00x in 0.01 steps. */
    static final class CropZoom extends Ruler {
        CropZoom() { super(16, 0, 100); tp = 6; }
        static double zoom(int t) { return 1.0 + t / 100.0; }
        boolean major(int t) { return t % 10 == 0; }
        boolean medium(int t) { return t % 5 == 0; }
        String label(int t) { return trim(zoom(t), 1) + "x"; }
        @Override String valueText(int t) { return trim(zoom(t), 2) + "x"; }
    }
    static final class Speed extends Ruler {
        static final int MAXT = 1379;   // 30000 ms
        Speed() { super(16, 0, MAXT); }
        /** Flash length in ms: 0.1 to 1 in 0.1 steps, 1 to 10 in 0.1 steps, then 10 to 1000 in 1 ms steps. */
        static double ms(int i) { return i <= 9 ? 0.1 * (i + 1) : i <= 99 ? 1.0 + 0.1 * (i - 9) : i <= 1089 ? 10.0 + (i - 99) : 1000.0 + 100.0 * (i - 1089); }
        static int tickForMs(double ms) {
            if (ms <= 1.0) return (int) Math.round(ms / 0.1) - 1;
            if (ms <= 10.0) return (int) Math.round((ms - 1.0) / 0.1) + 9;
            if (ms <= 1000.0) return (int) Math.round(ms - 10.0) + 99;
            return Math.min(MAXT, (int) Math.round((ms - 1000.0) / 100.0) + 1089);
        }
        /** Length of the flash (how long it overlaps the exposure), in seconds. */
        static double seconds(int i) { return ms(i) / 1000.0; }
        private static int off(int i) { return i <= 9 ? i + 1 : i <= 99 ? i - 9 : i - 99; }   // Steps from the segment's whole-number start
        boolean major(int i) { return i > 1089 ? (i - 1089) % 10 == 0 : i <= 9 ? i == 9 : off(i) % 10 == 0; }
        boolean medium(int i) { return i > 1089 ? (i - 1089) % 10 == 5 : i <= 9 ? i == 4 : off(i) % 10 == 5; }
        String label(int i) { double v = ms(i); return trim(v, Math.abs(v - Math.rint(v)) < 1e-6 ? 0 : 1); }
        @Override String valueText(int i) { return label(i) + " ms"; }
    }

    /** Exposure compensation: -5.0 to +5.0 EV in 0.1 steps, tick 50 = 0. */
    static final class Ev extends Ruler {
        Ev() { super(2, 0, 100); pos = 50; }
        boolean major(int t) { return t % 10 == 0; }
        boolean medium(int t) { return t % 10 == 5; }
        static String text(double ev) {
            double r = Math.round(ev * 10) / 10.0;
            return r == 0 ? "0.0" : (r > 0 ? "+" : "\u2212") + String.format(Locale.US, "%.1f", Math.abs(r));
        }
        String label(int t) { return text((t - 50) / 10.0); }
        double ev(int t) { return (t - 50) / 10.0; }
    }
}
