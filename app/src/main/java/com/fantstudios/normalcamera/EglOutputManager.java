package com.fantstudios.normalcamera;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.view.Surface;

/**
 * The persistent output (10-bit RGBA1010102, or 8-bit RGBA8888 for the 8-bit fallback): a window surface on the encoder's input surface, with its own ES3 context.
 * It is independent of the viewfinder's GLSurfaceView. One thread owns it; the display is shared with the app and never terminated.
 */
class EglOutputManager {
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface surface = EGL14.EGL_NO_SURFACE;

    /** Returns null when ready, otherwise why not. */
    String open(Surface target, int bits) {
        final int alpha = bits == 10 ? 2 : 8;
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, v, 0, v, 1)) return "EGL display could not be initialised";
        String last = "No " + bits + "-bit EGL config";
        for (int k = 0; k < 3; k++) {   // ES3 + recordable, ES3, ES2 bit: the first that gives a context and a surface on the encoder wins
            int renderable = k == 2 ? EGL14.EGL_OPENGL_ES2_BIT : EGLExt.EGL_OPENGL_ES3_BIT_KHR;
            int[] attribs = k == 0
                    ? new int[]{EGL14.EGL_RED_SIZE, bits, EGL14.EGL_GREEN_SIZE, bits, EGL14.EGL_BLUE_SIZE, bits, EGL14.EGL_ALPHA_SIZE, alpha,
                            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_RENDERABLE_TYPE, renderable, EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE}
                    : new int[]{EGL14.EGL_RED_SIZE, bits, EGL14.EGL_GREEN_SIZE, bits, EGL14.EGL_BLUE_SIZE, bits, EGL14.EGL_ALPHA_SIZE, alpha,
                            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_RENDERABLE_TYPE, renderable, EGL14.EGL_NONE};
            EGLConfig[] configs = new EGLConfig[1];
            int[] n = new int[1];
            if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, n, 0) || n[0] < 1) { last = "No " + bits + "-bit EGL config"; continue; }
            int[] got = new int[1];
            boolean ten = true;
            for (int a : new int[]{EGL14.EGL_RED_SIZE, EGL14.EGL_GREEN_SIZE, EGL14.EGL_BLUE_SIZE}) {
                EGL14.eglGetConfigAttrib(display, configs[0], a, got, 0);
                ten &= got[0] >= bits;
            }
            if (!ten) { last = "The EGL config is not " + bits + " bits per channel"; continue; }
            // The recorder asks for a high-priority GPU context where the phone offers one: the viewfinder must not make it late
            EGLContext ctx = EGL14.EGL_NO_CONTEXT;
            String ext = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS);
            if (ext != null && ext.contains("EGL_IMG_context_priority")) {
                ctx = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, 0x3100, 0x3101, EGL14.EGL_NONE}, 0);
                if (ctx != null && ctx != EGL14.EGL_NO_CONTEXT) priority = "high";
            }
            if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) ctx = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
            if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) { last = "ES3 context failed on the " + bits + "-bit config (EGL error 0x" + Integer.toHexString(EGL14.eglGetError()) + ")"; continue; }
            EGLSurface surf = EGL14.eglCreateWindowSurface(display, configs[0], target, new int[]{EGL14.EGL_NONE}, 0);
            if (surf == null || surf == EGL14.EGL_NO_SURFACE) {
                last = bits + "-bit surface on the encoder input failed (EGL error 0x" + Integer.toHexString(EGL14.eglGetError()) + ")";
                EGL14.eglDestroyContext(display, ctx);
                continue;
            }
            context = ctx;
            surface = surf;
            return null;
        }
        return last;
    }

    private String priority = "normal (not offered by this phone)";
    String priority() { return priority; }

    /** Also turns the swap interval off: a frame goes to the encoder when it is drawn, never waiting for a display refresh. */
    boolean makeCurrent() {
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return false;
        EGL14.eglSwapInterval(display, 0);
        return true;
    }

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
