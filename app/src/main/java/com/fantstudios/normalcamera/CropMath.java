package com.fantstudios.normalcamera;

/** Where the crop window sits in the RAW frame. All numbers are in sensor pixels. */
final class CropMath {
    private CropMath() { }

    /**
     * Largest centered window of the ratio rw:rh that fits the source (rw or rh 0 = the whole frame), then divided by the zoom
     * (1.00 to 2.00). Width, height and origin are even numbers so the Bayer pattern stays where it was.
     * Returns {x, y, width, height}, or null when the window is the whole frame.
     */
    static int[] window(int sw, int sh, int rw, int rh, int zoomPercent) {
        double w = sw, h = sh;
        if (rw > 0 && rh > 0) {
            if ((long) sw * rh >= (long) sh * rw) { h = sh; w = sh * (double) rw / rh; }   // The frame is wider than the ratio: keep its height
            else { w = sw; h = sw * (double) rh / rw; }                                    // The frame is narrower: keep its width
        }
        double z = 1 + Math.max(0, Math.min(100, zoomPercent)) / 100.0;
        int cw = even(w / z, sw), ch = even(h / z, sh);
        if (cw >= sw && ch >= sh) return null;
        int x = origin(sw, cw), y = origin(sh, ch);
        return new int[]{x, y, cw, ch};
    }

    /** Output size for a ratio at a fixed height (1080 or 2160): the height never changes, the width follows the ratio (even). */
    static int[] outSize(int rw, int rh, int height) {
        int w = (int) Math.round(height * (double) rw / rh / 2.0) * 2;
        return new int[]{w, height};
    }

    /** Largest window of the output's shape that fits the RAW frame: {width, height} in sensor pixels. It is never smaller than the output, so nothing is enlarged. */
    static double[] videoBase(int sw, int sh, int ow, int oh) {
        double w = Math.min(sw, sh * (double) ow / oh);
        return new double[]{w, w * oh / ow};
    }

    /** The nearest even number, never above the largest even number that fits and never below 2. */
    private static int even(double v, int max) {
        int e = (int) Math.round(v / 2.0) * 2;
        int top = max & ~1;
        if (e > top) e = top;
        return Math.max(2, e);
    }

    /** Centered origin rounded to the nearest even number, kept inside the frame. */
    private static int origin(int full, int size) {
        int o = (int) Math.round((full - size) / 4.0) * 2;
        return Math.max(0, Math.min(o & ~1, (full - size) & ~1));
    }
}
