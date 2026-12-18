package com.fantstudios.normalcamera;

import android.content.Context;
import android.media.Image;
import android.opengl.GLES30;
import android.opengl.GLSurfaceView;
import android.os.SystemClock;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicReference;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * Direct preview: draws the camera's RAW frames on the GPU with the same steps as the developed photo
 * (black level, white balance, color matrix, sRGB curve), so the view matches the result instead of the phone's viewfinder processing.
 */
class RawGl extends GLSurfaceView implements GLSurfaceView.Renderer {
    private static final String VS = "#version 300 es\n"
            + "out vec2 uv;\n"
            + "void main(){ vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));\n"
            + "  uv = vec2(p.x, 1.0 - p.y); gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0); }\n";

    private static final String FS = "#version 300 es\n"
            + "precision highp float; precision highp int; precision highp usampler2D;\n"
            + "uniform usampler2D raw; uniform ivec2 size; uniform vec4 blk; uniform float wht;\n"
            + "uniform ivec4 cfa; uniform vec3 gain; uniform mat3 ccm; uniform int rot; uniform int mirror; uniform vec2 fp;\n"
            + "uniform int assist; uniform vec4 mono; uniform vec3 zm; uniform vec3 crop; uniform int rec709;\n"
            + "in vec2 uv; out vec4 o;\n"
            + "vec2 toSensor(vec2 p){ p = zm.yz + (p - 0.5) / zm.x; p = 0.5 + (p - 0.5) / crop.z; if (mirror == 1) p.x = 1.0 - p.x;\n"
            + "  if (rot == 90) return vec2(p.y, 1.0 - p.x);\n"
            + "  if (rot == 270) return vec2(1.0 - p.y, p.x);\n"
            + "  if (rot == 180) return vec2(1.0 - p.x, 1.0 - p.y);\n"
            + "  return p; }\n"
            + "vec3 block(ivec2 b){ vec3 acc = vec3(0.0); vec3 n = vec3(0.0);\n"
            + "  for (int k = 0; k < 4; k++) {\n"
            + "    ivec2 q = ivec2(b.x * 2 + (k & 1), b.y * 2 + (k >> 1));\n"
            + "    float v = float(texelFetch(raw, q, 0).r);\n"
            + "    float bl = blk[k];\n"
            + "    float x = max(0.0, (v - bl) / (wht - bl));\n"
            + "    int c = cfa[k]; acc[c] += x; n[c] += 1.0; }\n"
            + "  return acc / max(n, vec3(1.0)); }\n"
            + "vec3 develop(vec2 u, int taps){ vec2 blocks = vec2(size) * 0.5; vec2 c = toSensor(u) * blocks; vec3 sum = vec3(0.0);\n"
            + "  if (taps == 1) { sum = block(ivec2(clamp(floor(c), vec2(0.0), blocks - 1.0))); }\n"
            + "  else {\n"
            + "    for (int j = 0; j < 2; j++) for (int i = 0; i < 2; i++) {\n"
            + "      vec2 off = (vec2(float(i), float(j)) - 0.5) * 0.5 * fp;\n"
            + "      sum += block(ivec2(clamp(floor(c + off), vec2(0.0), blocks - 1.0))); }\n"
            + "    sum *= 0.25; }\n"
            + "  float clip = smoothstep(0.80, 0.98, max(sum.r, max(sum.g, sum.b)));\n"   // A sensor channel is saturated here
            + "  vec3 l = clamp(ccm * (gain * sum), 0.0, 1.0);\n"
            + "  l = mix(l, vec3(1.0), clip);\n"                                         // Blown highlights go white instead of magenta
            + "  if (rec709 == 1) {\n"   // Video mode: the same Rec.709 curve the recorder encodes with
            + "    vec3 lo7 = 4.5 * l; vec3 hi7 = 1.099 * pow(l, vec3(0.45)) - 0.099;\n"
            + "    return mix(hi7, lo7, lessThan(l, vec3(0.018))); }\n"
            + "  vec3 hi = 1.055 * pow(l, vec3(1.0 / 2.4)) - 0.055; vec3 lo = 12.92 * l;\n"
            + "  return mix(lo, hi, step(vec3(0.0031308), l)); }\n"
            + "float level(ivec2 b){ vec3 s = block(clamp(b, ivec2(0), size / 2 - 1)) * gain;\n"
            + "  return sqrt(clamp(dot(s, vec3(0.25, 0.5, 0.25)), 0.0, 1.0)); }\n"
            + "float sobel(ivec2 p, int r){\n"
            + "  float a = level(p + ivec2(-r, -r)), b = level(p + ivec2(0, -r)), c = level(p + ivec2(r, -r)), d = level(p + ivec2(-r, 0));\n"
            + "  float e = level(p + ivec2(r, 0)), f = level(p + ivec2(-r, r)), g = level(p + ivec2(0, r)), h = level(p + ivec2(r, r));\n"
            + "  return 0.25 * length(vec2(c + 2.0 * e + h - a - 2.0 * d - f, f + 2.0 * g + h - a - 2.0 * b - c)); }\n"
            + "float lum(vec3 c){ return mono.w > 0.5 ? dot(c, mono.xyz) : dot(c, vec3(0.2126, 0.7152, 0.0722)); }\n"
            + "void main(){\n"
            + "  if (any(greaterThan(abs(zm.yz + (uv - 0.5) / zm.x - 0.5), crop.xy))) { o = vec4(0.0, 0.0, 0.0, 1.0); return; }\n"   // Outside the crop
            + "  vec3 col = develop(uv, 2);\n"
            + "  if (mono.w > 0.5) col = vec3(dot(col, mono.xyz));\n"
            + "  float l = mono.w > 0.5 ? col.r : lum(col);\n"
            + "  if (assist == 1) {\n"
            // Edges are measured between neighbouring sensor pixels, not screen pixels, so zooming in does not lose them
            + "    ivec2 c = ivec2(clamp(floor(toSensor(uv) * vec2(size) * 0.5), vec2(0.0), vec2(size) * 0.5 - 1.0));\n"
            + "    float g = sobel(c, 1);\n"
            + "    float thr = 0.03 + 0.05 * (1.0 - l);\n"
            + "    if (g > thr && g > 0.65 * sobel(c, 3)) col = vec3(0.0, 1.0, 0.0);\n"   // A sharp edge changes as much over 1 pixel as over 3; a blurred one does not
            + "  } else if (assist == 2) {\n"
            + "    bool stripe = fract((gl_FragCoord.x + gl_FragCoord.y) / 14.0) < 0.5;\n"
            + "    if (stripe && l >= 0.94) col = mix(col, vec3(1.0, 0.23, 0.19), 0.85);\n"
            + "    else if (stripe && l <= 0.04) col = mix(col, vec3(0.18, 0.49, 1.0), 0.85);\n"
            + "  } else if (assist == 3) {\n"
            + "    col = vec3(l);\n"
            + "    if (l < 0.03) col = vec3(0.48, 0.18, 0.82);\n"
            + "    else if (l < 0.12) col = vec3(0.18, 0.49, 1.0);\n"
            + "    else if (l >= 0.40 && l < 0.48) col = vec3(0.18, 0.82, 0.35);\n"
            + "    else if (l >= 0.52 && l < 0.60) col = vec3(0.96, 0.64, 0.75);\n"
            + "    else if (l >= 0.88 && l < 0.96) col = vec3(1.0, 0.84, 0.04);\n"
            + "    else if (l >= 0.96) col = vec3(1.0, 0.23, 0.19);\n"
            + "  }\n"
            + "  o = vec4(col, 1.0); }\n";

    private final AtomicReference<RawFrame> pending = new AtomicReference<>();

    /** Answer to pickWhite, on the GL thread: the gains, or why there are none. */
    interface White { void done(float[] gains, String problem); }
    private static final class Pick { float x, y; White answer; }
    private final AtomicReference<Pick> pick = new AtomicReference<>();

    /** Reads a small patch around x,y (0..1 of the sensor frame) of the next frame, for white balance. */
    void pickWhite(float x, float y, White answer) {
        Pick p = new Pick();
        p.x = x;
        p.y = y;
        p.answer = answer;
        pick.set(p);
    }

    private void measure(RawFrame.Plane plane, int w, int h, Pick p) {
        int side = Math.max(16, Math.min(w, h) / 40) & ~1;
        int left = Math.max(0, Math.min(w - side, (int) (p.x * w) - side / 2)) & ~1;
        int top = Math.max(0, Math.min(h - side, (int) (p.y * h) - side / 2)) & ~1;
        ByteBuffer data = plane.getBuffer().duplicate().order(ByteOrder.nativeOrder());
        int row = plane.getRowStride();
        float[] bl = levels();
        int[] c = cfa;
        double[] sum = new double[3];
        int[] n = new int[3];
        int clipped = 0;
        for (int y = top; y < top + side; y++) {
            for (int x = left; x < left + side; x++) {
                int k = (x & 1) + 2 * (y & 1);
                float v = ((data.getShort(y * row + x * 2) & 0xffff) - bl[k]) / (bl[4] - bl[k]);
                if (v >= .98f) clipped++;
                sum[c[k]] += v;
                n[c[k]]++;
            }
        }
        double r = sum[0] / Math.max(1, n[0]), g = sum[1] / Math.max(1, n[1]), b = sum[2] / Math.max(1, n[2]);
        if (clipped > side * side / 20) p.answer.done(null, "TOO BRIGHT");
        else if (Math.min(r, Math.min(g, b)) < .01) p.answer.done(null, "TOO DARK");
        else p.answer.done(new float[]{(float) (g / r), 1f, (float) (g / b)}, null);
    }

    /** The black level of each of the four Bayer positions, then the white level: the user's where set, else the sensor's. */
    private float[] levels() {
        float[] b = black;
        float[] e = new float[5];
        float top = 0;
        for (int i = 0; i < 4; i++) { e[i] = userBlack >= 0 ? userBlack : b[i]; top = Math.max(top, e[i]); }
        e[4] = Math.max(userWhite > 0 ? userWhite : white, top + 1f);
        return e;
    }
    private volatile long lastFrame;

    // Sensor description
    private volatile float[] black = {0, 0, 0, 0};
    private volatile float white = 1023;
    private volatile int userWhite = -1, userBlack = -1;   // Raw numbers set by the user; -1 = use the sensor's

    void setLevels(int white, int black) { userWhite = white; userBlack = black; }

    // What the recorder develops with: the same sensor values as the viewfinder
    float[] devLevels() { return levels(); }
    int[] devCfa() { return cfa; }
    private volatile int[] cfa = {0, 1, 1, 2};
    private volatile int rot = 90;
    private volatile int mirror;
    private volatile int assist;
    private int uAssist;
    private volatile boolean rec709;   // Video mode: the viewfinder uses the Rec.709 curve, like the recorded file
    private int uRec709;
    private volatile float[] gain = {2, 1, 2};
    private volatile float[] ccm = {1, 0, 0, 0, 1, 0, 0, 0, 1};

    private int program, tex, tw, th, viewW = 1, viewH = 1;
    private int uZm; private float[] zoom = {1f, .5f, .5f};
    private int uCrop; private volatile float[] crop = {1f, 1f};   // Share of the sensor's width and height that is saved
    private int uMono; private float[] monoW = {0, 0, 0, 0};
    private int uSize, uBlk, uWht, uCfa, uGain, uCcm, uRot, uMirror, uFp, uRaw;
    private boolean has;

    RawGl(Context c) {
        super(c);
        setEGLContextClientVersion(3);
        setPreserveEGLContextOnPause(true);
        setRenderer(this);
        setRenderMode(RENDERMODE_WHEN_DIRTY);
    }

    void configure(float[] black, float white, int[] cfa, int rotation, boolean mirror) {
        this.black = black;
        this.white = white;
        this.cfa = cfa;
        this.rot = rotation;
        this.mirror = mirror ? 1 : 0;
    }

    /** Viewfinder-only digital zoom (the saved photo is never cropped): zoom factor and the view center in 0..1. */
    void setZoom(float z, float cx, float cy) {
        if (zoom[0] != z || zoom[1] != cx || zoom[2] != cy) { zoom = new float[]{z, cx, cy}; requestRender(); }
    }

    /** The crop window as shares of the sensor frame. It is centered, and the view enlarges it until it meets the edges. */
    void setCrop(float w, float h) {
        if (crop[0] != w || crop[1] != h) { crop = new float[]{w, h}; requestRender(); }
    }

    /** A point of the zoomed view (0..1 across and down) as a point of the sensor frame (0..1): the same mapping as the shader's toSensor. */
    float[] sensorPoint(float u, float v) {
        float[] cr = crop;
        boolean swap = rot == 90 || rot == 270;
        float cx = swap ? cr[1] : cr[0], cy = swap ? cr[0] : cr[1];
        float fit = Math.min(1f / cx, 1f / cy);
        float x = 0.5f + (u - 0.5f) / fit, y = 0.5f + (v - 0.5f) / fit;
        if (mirror == 1) x = 1f - x;
        if (rot == 90) return new float[]{y, 1f - x};
        if (rot == 270) return new float[]{1f - y, x};
        if (rot == 180) return new float[]{1f - x, 1f - y};
        return new float[]{x, y};
    }

    /** Gray picture: weights per color channel (a filter), or off. */
    void setMono(boolean on, float[] w) {
        float[] n = on ? w : new float[]{0, 0, 0};
        float[] m = {n[0], n[1], n[2], on ? 1f : 0f};
        if (!java.util.Arrays.equals(m, monoW)) { monoW = m; requestRender(); }
    }

    void setColor(float[] gains, float[] matrix) {
        gain = gains;
        if (matrix != null) ccm = matrix;
    }

    /** Video mode: encode the viewfinder with the Rec.709 curve (as the recorder does); photo mode keeps sRGB. */
    void setRec709(boolean on) {
        if (rec709 != on) { rec709 = on; requestRender(); }
    }

    /** 0 none, 1 focus peaking, 2 zebra, 3 false color: drawn on the GPU from the same frame, so they match the picture exactly. */
    void setAssist(int mode) {
        if (assist != mode) { assist = mode; requestRender(); }
    }

    /** Takes ownership of the frame. */
    /** Test build: how many frames the viewfinder took to the GPU, and the time spent uploading them. */
    static final java.util.concurrent.atomic.AtomicLong UPLOADS = new java.util.concurrent.atomic.AtomicLong(), UPLOAD_NS = new java.util.concurrent.atomic.AtomicLong();

    void submit(RawFrame img) {
        RawFrame old = pending.getAndSet(img);
        if (old != null) old.close();
        lastFrame = SystemClock.uptimeMillis();
        requestRender();
    }

    boolean recent() { return SystemClock.uptimeMillis() - lastFrame < 600; }

    /** Milliseconds since the last frame arrived. */
    long quietFor() { return SystemClock.uptimeMillis() - lastFrame; }

    void clear() {
        pick.set(null);
        RawFrame old = pending.getAndSet(null);
        if (old != null) old.close();
    }

    @Override public void onSurfaceCreated(GL10 gl, EGLConfig config) {
        int vs = shader(GLES30.GL_VERTEX_SHADER, VS), fs = shader(GLES30.GL_FRAGMENT_SHADER, FS);
        program = GLES30.glCreateProgram();
        GLES30.glAttachShader(program, vs);
        GLES30.glAttachShader(program, fs);
        GLES30.glLinkProgram(program);
        uRaw = GLES30.glGetUniformLocation(program, "raw");
        uSize = GLES30.glGetUniformLocation(program, "size");
        uBlk = GLES30.glGetUniformLocation(program, "blk");
        uWht = GLES30.glGetUniformLocation(program, "wht");
        uCfa = GLES30.glGetUniformLocation(program, "cfa");
        uGain = GLES30.glGetUniformLocation(program, "gain");
        uMono = GLES30.glGetUniformLocation(program, "mono");
        uZm = GLES30.glGetUniformLocation(program, "zm");
        uCrop = GLES30.glGetUniformLocation(program, "crop");
        uCcm = GLES30.glGetUniformLocation(program, "ccm");
        uRot = GLES30.glGetUniformLocation(program, "rot");
        uMirror = GLES30.glGetUniformLocation(program, "mirror");
        uFp = GLES30.glGetUniformLocation(program, "fp");
        uAssist = GLES30.glGetUniformLocation(program, "assist");
        uRec709 = GLES30.glGetUniformLocation(program, "rec709");
        int[] t = new int[1];
        GLES30.glGenTextures(1, t, 0);
        tex = t[0];
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        tw = th = 0;
        has = false;
    }

    private static int shader(int type, String src) {
        int s = GLES30.glCreateShader(type);
        GLES30.glShaderSource(s, src);
        GLES30.glCompileShader(s);
        return s;
    }

    @Override public void onSurfaceChanged(GL10 gl, int width, int height) {
        viewW = Math.max(1, width);
        viewH = Math.max(1, height);
        GLES30.glViewport(0, 0, width, height);
    }

    @Override public void onDrawFrame(GL10 gl) {
        RawFrame img = pending.getAndSet(null);
        if (img != null) {
            final long tUp = System.nanoTime();
            try {
                RawFrame.Plane plane = img.getPlanes()[0];
                ByteBuffer buf = plane.getBuffer();
                int w = img.getWidth(), h = img.getHeight();
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex);
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2);
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, plane.getRowStride() / 2);
                buf.rewind();
                if (w != tw || h != th) {
                    GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16UI, w, h, 0,
                            GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, buf);
                    tw = w;
                    th = h;
                } else {
                    GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, w, h,
                            GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, buf);
                }
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0);
                has = true;
                Pick p = pick.getAndSet(null);
                if (p != null) measure(plane, w, h, p);
            } finally {
                UPLOADS.incrementAndGet();
                UPLOAD_NS.addAndGet(System.nanoTime() - tUp);
                img.close();
            }
        }
        GLES30.glClearColor(0, 0, 0, 1);
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
        if (!has) return;
        GLES30.glUseProgram(program);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex);
        GLES30.glUniform1i(uRaw, 0);
        GLES30.glUniform2i(uSize, tw, th);
        float[] e = levels();
        GLES30.glUniform4f(uBlk, e[0], e[1], e[2], e[3]);
        GLES30.glUniform1f(uWht, e[4]);
        int[] c = cfa;
        GLES30.glUniform4i(uCfa, c[0], c[1], c[2], c[3]);
        float[] g = gain;
        GLES30.glUniform3f(uGain, g[0], g[1], g[2]);
        float[] mw = monoW;
        GLES30.glUniform4f(uMono, mw[0], mw[1], mw[2], mw[3]);
        GLES30.glUniformMatrix3fv(uCcm, 1, true, ccm, 0);
        GLES30.glUniform1i(uRot, rot);
        GLES30.glUniform1i(uMirror, mirror);
        boolean swap = rot == 90 || rot == 270;
        float bx = tw / 2f, by = th / 2f;
        float fx = swap ? bx / viewH : bx / viewW, fy = swap ? by / viewW : by / viewH;
        float[] cr = crop;
        float cx = swap ? cr[1] : cr[0], cy = swap ? cr[0] : cr[1];   // Across and down the upright view
        float fit = Math.min(1f / cx, 1f / cy);
        GLES30.glUniform3f(uCrop, cx * fit / 2f, cy * fit / 2f, fit);
        GLES30.glUniform2f(uFp, fx / (zoom[0] * fit), fy / (zoom[0] * fit));
        GLES30.glUniform3f(uZm, zoom[0], zoom[1], zoom[2]);
        GLES30.glUniform1i(uAssist, assist);
        GLES30.glUniform1i(uRec709, rec709 ? 1 : 0);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
    }
}
