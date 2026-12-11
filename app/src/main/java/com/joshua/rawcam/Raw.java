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

    /** Video: develops one DNG (same recipe as the photos) and keeps the result in native memory. size = {width, height}. */
    static native String develop(byte[] dng, int userBlack, int userSat, int[] size);

    /** Video: writes the developed frame as BT.709 limited-range 10-bit 4:2:0 into the three planes of an encoder input image. */
    static native String pack(java.nio.ByteBuffer y, int yRow, int yPix, java.nio.ByteBuffer u, int uRow, int uPix, java.nio.ByteBuffer v, int vRow, int vPix);

    static native void release();

    private Raw() { }
}
