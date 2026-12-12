package com.joshua.rawcam;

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

    /** ISO in steps of 1. A tick is ISO - 50 (so saved settings keep their meaning); the range is whatever the camera reports. */
    static final class Iso extends Ruler {
        Iso() { super(16, -49, Integer.MAX_VALUE / 4); }   // Real limits come from limit(), set from the active camera
        int value(int t) { return 50 + t; }
        boolean major(int t) { return (50 + t) % 10 == 0; }
        boolean medium(int t) { return (50 + t) % 10 == 5; }
        String label(int t) { return String.valueOf(50 + t); }
        /** lo..hi = SENSOR_INFO_SENSITIVITY_RANGE. Nothing is added above hi (no digital gain). */
        void limit(int lo, int hi) {
            min = Math.max(1, lo) - 50;
            max = Math.max(min, hi - 50);
            pos = clampPos(pos);
        }
        void nearest(double iso) { pos = Math.max(min, Math.min(max, Math.round(iso) - 50)); }
    }

    /** Focus distance: 1 tick = 1 cm from the lens's closest focus to 10 m, then a gap and infinity (0 diopters). */
    static final class Focus extends Ruler {
        static final int INF = 1010;
        private double closestD = 0;   // LENS_INFO_MINIMUM_FOCUS_DISTANCE, in diopters; 0 = fixed focus
        Focus() { super(4, 10, INF); }
        boolean major(int t) { return t % 10 == 0; }
        boolean medium(int t) { return t % 10 == 5; }
        String label(int t) { return t == INF ? "\u221e" : trim(t / 100.0, 2) + "m"; }
        @Override String valueText(int t) { return enabled ? label(t) : "FIXED"; }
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
        /** Focus distance for a tick, in diopters: 0 at infinity, never above the lens's closest focus. */
        double diopters(int t) { return t == INF || !enabled ? 0 : Math.min(100.0 / t, closestD); }
        /** Keeps any focus distance (e.g. one the camera reported) inside what this lens can do. */
        float clampDiopters(float d) { return (float) Math.max(0, Math.min(closestD, d)); }
        /**
         * closest = LENS_INFO_MINIMUM_FOCUS_DISTANCE in diopters (0 or unknown = the lens cannot change focus).
         * manual = the camera accepts manual focus distances. If either is missing the dial is disabled and shows FIXED.
         */
        void limit(float closest, boolean manual) {
            enabled = manual && closest > 0;
            closestD = enabled ? closest : 0;
            if (!enabled) { min = INF; pos = INF; return; }
            double cm = Math.ceil(100.0 / closest - 1e-6);     // Nearest whole cm the lens can really reach
            min = cm > 1000 ? INF : Math.max(1, (int) cm);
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

    /** Video mode, flash row: only OFF or CONT. */
    static final class OffCont extends Ruler {
        OffCont() { super(60, 0, 1); tp = 58; }
        boolean major(int t) { return true; }
        boolean medium(int t) { return false; }
        String label(int t) { return t == 0 ? "OFF" : "CONT"; }
    }

    /** Video mode: frame rate. */
    static final class Fps extends Ruler {
        static final int[] V = {1, 2, 3, 4, 5, 6, 8, 10, 12, 15, 20, 24, 25, 30, 48, 50, 60, 90, 120};
        Fps() { super(60, 0, V.length - 1); tp = 58; pos = 11; }
        int value(int t) { return V[Math.max(0, Math.min(V.length - 1, t))]; }
        boolean major(int t) { return true; }
        boolean medium(int t) { return false; }
        String label(int t) { return String.valueOf(value(t)); }
        @Override String valueText(int t) { return value(t) + " fps"; }
        /** The phone's RAW stream cannot run faster than this. */
        void limit(double maxFps) {
            int m = 0;
            for (int i = 0; i < V.length; i++) if (V[i] <= maxFps + 0.5) m = i;
            max = m;
            if (pos > max) pos = max;
        }
    }

    /** How long the LED stays lit: 1" to 1/1000. */
    /** Flash frequency: 1 Hz to 1000 Hz. One flash lasts 1 / frequency seconds. */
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
