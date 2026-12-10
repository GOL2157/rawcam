package com.joshua.rawcam;

/** LibRaw-based DNG to 16-bit sRGB PNG converter (native). */
final class Raw {
    static {
        System.loadLibrary("rawcam");
    }

    /** Returns null on success, otherwise an error message. The DNG is given as bytes in memory; zoom crops the center (1 = none); weights non-null writes a gray picture (weighted sum of R, G, B), null = colour. */
    static native String convertMem(byte[] dng, String pngPath, double zoom, float[] weights);

    /** dcraw_emu style options, no crop. Returns null on success, otherwise an error message. */
    static native String convertArgs(String dngPath, String pngPath, String[] args);

    private Raw() { }
}
