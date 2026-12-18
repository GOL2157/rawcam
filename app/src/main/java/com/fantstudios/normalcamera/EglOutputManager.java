package com.fantstudios.normalcamera;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.view.Surface;

/**
 * The persistent 10-bit output: an RGBA1010102 window surface on the encoder's input surface, with its own ES3 context.
 * It is independent of the viewfinder's GLSurfaceView. One thread owns it; the display is shared with the app and never terminated.
 */
class EglOutputManager {
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface surface = EGL14.EGL_NO_SURFACE;

    /** Returns null when ready, otherwise why not. */
    String open(Surface target) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, v, 0, v, 1)) return "EGL display could not be initialised";
        int[] attribs = {EGL14.EGL_RED_SIZE, 10, EGL14.EGL_GREEN_SIZE, 10, EGL14.EGL_BLUE_SIZE, 10, EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] n = new int[1];
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, n, 0) || n[0] < 1) return "No 10-bit recordable EGL config";
        int[] bits = new int[1];
        for (int a : new int[]{EGL14.EGL_RED_SIZE, EGL14.EGL_GREEN_SIZE, EGL14.EGL_BLUE_SIZE}) {
            EGL14.eglGetConfigAttrib(display, configs[0], a, bits, 0);
            if (bits[0] < 10) return "The EGL config is not 10 bits per channel";
        }
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
        if (context == null || context == EGL14.EGL_NO_CONTEXT) return "ES3 context could not be created";
        surface = EGL14.eglCreateWindowSurface(display, configs[0], target, new int[]{EGL14.EGL_NONE}, 0);
        if (surface == null || surface == EGL14.EGL_NO_SURFACE)
            return "10-bit surface on the encoder input failed (EGL error 0x" + Integer.toHexString(EGL14.eglGetError()) + ")";
        return null;
    }

    boolean makeCurrent() { return EGL14.eglMakeCurrent(display, surface, surface, context); }

    /** The time the encoder will give the next frame, in nanoseconds. */
    void presentationTime(long ns) { EGLExt.eglPresentationTimeANDROID(display, surface, ns); }

    /** Hands the drawn frame to the encoder. May wait when the encoder is behind. */
    boolean swap() { return EGL14.eglSwapBuffers(display, surface); }

    void release() {
        if (display == EGL14.EGL_NO_DISPLAY) return;
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface);
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
        surface = EGL14.EGL_NO_SURFACE;
        context = EGL14.EGL_NO_CONTEXT;
        display = EGL14.EGL_NO_DISPLAY;   // Not terminated: the viewfinder shares this display
    }
}
