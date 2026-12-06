package com.joshua.rawcam;

/** LibRaw-based DNG to 16-bit sRGB PNG converter (native). */
final class Raw {
    static {
        System.loadLibrary("rawcam");
    }

    /** Returns null on success, otherwise an error message. zoom crops the centre (1 = none). */
    static native String convert(String dngPath, String pngPath, double zoom);

    private Raw() { }
}
