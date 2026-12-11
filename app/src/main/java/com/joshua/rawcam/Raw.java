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

    /** RAW video: 16-bit samples (direct buffer, w x h) to tightly packed samples of the given depth (direct buffer). */
    static native void packRaw(java.nio.ByteBuffer src, java.nio.ByteBuffer dst, int w, int h, int bits);

    /** RAW video from the camera hardware's own RAW10 / RAW12 packing (rows tight) to the stored bit-packed layout. */
    static native void mipiToPacked(java.nio.ByteBuffer src, java.nio.ByteBuffer dst, int w, int h, int bits);

    private Raw() { }
}
