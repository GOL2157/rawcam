package com.joshua.rawcam;

/** LibRaw-based DNG to 16-bit sRGB PNG converter (native). */
final class Raw {
    static {
        System.loadLibrary("rawcam");
    }

    /** Returns null on success, otherwise an error message. zoom crops the center (1 = none). */
    static native String convert(String dngPath, String pngPath, double zoom);

    /** Same as convert, but written as a gray picture: weighted sum of the R, G, B channels (MONO mode). */
    static native String convertMono(String dngPath, String pngPath, double zoom, float[] weights);

    /** Same, with the DNG given as bytes in memory (weights null = colour). */
    static native String convertMem(byte[] dng, String pngPath, double zoom, float[] weights);

    /** dcraw_emu style options, no crop. Returns null on success, otherwise an error message. */
    static native String convertArgs(String dngPath, String pngPath, String[] args);

    private Raw() { }
}
