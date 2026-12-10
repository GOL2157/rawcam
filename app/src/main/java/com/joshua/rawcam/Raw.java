package com.joshua.rawcam;

/** LibRaw-based DNG to 16-bit sRGB PNG converter (native). */
final class Raw {
    static {
        System.loadLibrary("rawcam");
    }

    /** Same, with the DNG given as bytes in memory (weights null = colour). */
    static native String convertMem(byte[] dng, String pngPath, double zoom, float[] weights, int userBlack, int userSat);

    /** dcraw_emu style options, no crop. Returns null on success, otherwise an error message. */
    static native String convertArgs(String dngPath, String pngPath, String[] args);

    private Raw() { }
}
