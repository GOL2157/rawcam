package com.fantstudios.normalcamera;

/** LibRaw-based DNG to 16-bit sRGB PNG converter (native). */
final class Raw {
    static {
        System.loadLibrary("rawcam");
    }

    /** Copies a DNG into native memory; 0 if there is no room. Every non-zero result needs one release(). */
    static native long hold(byte[] dng);
    static native void release(long held);

    /** Same, with the DNG taken from the memory buffer (weights null = colour). */
    static native String convertHeld(long held, int length, String pngPath, double zoom, float[] weights, int userBlack, int userSat);

    /** dcraw_emu style options, no crop. Returns null on success, otherwise an error message. */
    static native String convertArgs(String dngPath, String pngPath, String[] args);

    private Raw() { }
}
