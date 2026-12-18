package com.fantstudios.normalcamera;

import android.media.Image;
import android.opengl.GLES30;

import java.nio.ByteBuffer;

/**
 * RAW to BT.709 on the GPU, one output pixel per sensor pixel (no scaling, no binning).
 * Steps, in order: subtract black level, white balance, demosaic (bilinear), camera RGB to linear BT.709 (the phone's colour matrix),
 * clip to 0..1 (blown highlights go white, as in the viewfinder), BT.709 OETF. No tone mapping. The result is full-range R'G'B' for the 10-bit surface.
 */
class RawGpuProcessor {
    private static final String VS = "#version 300 es\n"
            + "void main(){ vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));\n"
            + "  gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0); }\n";

    private static final String FS = "#version 300 es\n"
            + "precision highp float; precision highp int; precision highp usampler2D;\n"
            + "uniform usampler2D raw; uniform ivec2 size; uniform vec2 off; uniform float sc; uniform ivec2 dim;\n"
            + "uniform vec4 blk; uniform float wht; uniform ivec4 cfa; uniform vec3 gain; uniform mat3 ccm; uniform vec4 mono;\n"
            + "out vec4 o;\n"
            + "float val(ivec2 p){ p = clamp(p, ivec2(0), size - 1); int k = (p.x & 1) + 2 * (p.y & 1);\n"
            + "  float v = float(texelFetch(raw, p, 0).r); return max(0.0, (v - blk[k]) / (wht - blk[k])); }\n"
            + "int chan(ivec2 p){ return cfa[(p.x & 1) + 2 * (p.y & 1)]; }\n"
            + "vec3 demosaic(ivec2 p){\n"
            + "  vec3 acc = vec3(0.0); vec3 n = vec3(0.0); int c0 = chan(p);\n"
            + "  acc[c0] = val(p); n[c0] = 1.0;\n"
            + "  for (int j = -1; j <= 1; j++) for (int i = -1; i <= 1; i++) {\n"
            + "    ivec2 q = p + ivec2(i, j); int c = chan(q);\n"
            + "    if (c == c0) continue;\n"
            + "    acc[c] += val(q); n[c] += 1.0; }\n"
            + "  return acc / max(n, vec3(1.0)); }\n"
            + "vec3 oetf(vec3 l){ vec3 lo = 4.5 * l; vec3 hi = 1.099 * pow(l, vec3(0.45)) - 0.099;\n"
            + "  return mix(hi, lo, lessThan(l, vec3(0.018))); }\n"
            + "void main(){\n"
            + "  vec2 q = vec2(gl_FragCoord.x, float(dim.y) - gl_FragCoord.y);\n"                 // GL's row 0 is the bottom of the picture
            + "  vec2 s = off + q * sc;\n"                                                         // Centre of this output pixel on the sensor
            + "  int n = sc < 1.5 ? 1 : (sc < 3.0 ? 2 : 3);\n"                                      // Sensor pixels averaged per axis when the window is larger than the output
            + "  vec3 d = vec3(0.0);\n"
            + "  for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {\n"
            + "    vec2 t = (vec2(float(i), float(j)) + 0.5) / float(n) - 0.5;\n"
            + "    d += demosaic(ivec2(floor(s + t * sc))); }\n"
            + "  d /= float(n * n);\n"
            + "  float clip = smoothstep(0.80, 0.98, max(d.r, max(d.g, d.b)));\n"                 // A sensor channel is saturated here
            + "  vec3 l = clamp(ccm * (gain * d), 0.0, 1.0);\n"
            + "  l = mix(l, vec3(1.0), clip);\n"                                                  // Blown highlights go white instead of magenta, as in the viewfinder
            + "  vec3 e = oetf(l);\n"
            + "  if (mono.w > 0.5) e = vec3(dot(e, mono.xyz));\n"                                 // RGB balance MONO: the sliders are channel weights, as in the viewfinder
            + "  o = vec4(e, 1.0); }\n";

    private int program, tex, tw, th;
    volatile float[] mono = {0f, 0f, 0f, 0f};   // Weights of the gray picture and on/off, set by the recorder before each frame
    private int uMono;
    private int uSc;
    private int uRaw, uSize, uOff, uDim, uBlk, uWht, uCfa, uGain, uCcm;

    /** On the GL thread, with the output context current. Returns null when ready, otherwise why not. */
    String init() {
        int vs = compile(GLES30.GL_VERTEX_SHADER, VS), fs = compile(GLES30.GL_FRAGMENT_SHADER, FS);
        if (vs == 0 || fs == 0) return "The RAW shader did not compile on this GPU";
        program = GLES30.glCreateProgram();
        GLES30.glAttachShader(program, vs);
        GLES30.glAttachShader(program, fs);
        GLES30.glLinkProgram(program);
        int[] ok = new int[1];
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) return "The RAW shader did not link: " + GLES30.glGetProgramInfoLog(program);
        uRaw = GLES30.glGetUniformLocation(program, "raw");
        uSize = GLES30.glGetUniformLocation(program, "size");
        uOff = GLES30.glGetUniformLocation(program, "off");
        uSc = GLES30.glGetUniformLocation(program, "sc");
        uMono = GLES30.glGetUniformLocation(program, "mono");
        uDim = GLES30.glGetUniformLocation(program, "dim");
        uBlk = GLES30.glGetUniformLocation(program, "blk");
        uWht = GLES30.glGetUniformLocation(program, "wht");
        uCfa = GLES30.glGetUniformLocation(program, "cfa");
        uGain = GLES30.glGetUniformLocation(program, "gain");
        uCcm = GLES30.glGetUniformLocation(program, "ccm");
        int[] t = new int[1];
        GLES30.glGenTextures(1, t, 0);
        tex = t[0];
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        return null;
    }

    private static int compile(int type, String src) {
        int s = GLES30.glCreateShader(type);
        GLES30.glShaderSource(s, src);
        GLES30.glCompileShader(s);
        int[] ok = new int[1];
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) { android.util.Log.e("RawCam", "shader: " + GLES30.glGetShaderInfoLog(s)); return 0; }
        return s;
    }

    /**
     * Draws one RAW frame into the current surface, outW x outH pixels starting offX,offY on the sensor (an even offset keeps the Bayer phase).
     * levels = black of the four Bayer positions, then white. gain = R,G,B. ccm = 3x3, row by row.
     */
    void draw(RawFrame img, float[] levels, int[] cfa, float[] gain, float[] ccm, float offX, float offY, float scale, int outW, int outH) {
        RawFrame.Plane plane = img.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int w = img.getWidth(), h = img.getHeight();
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex);
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2);
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, plane.getRowStride() / 2);
        buf.rewind();
        if (w != tw || h != th) {
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16UI, w, h, 0, GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, buf);
            tw = w;
            th = h;
        } else {
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, w, h, GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, buf);
        }
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0);
        render(w, h, levels, cfa, gain, ccm, offX, offY, scale, outW, outH);
        last = new Object[]{w, h, levels, cfa, gain, ccm, offX, offY, scale, outW, outH};
    }

    private Object[] last;

    /** Draws the previous frame again (the RAW texture still holds it): used to fill a gap in constant frame rate mode. False when there is none. */
    boolean redraw() {
        Object[] a = last;
        if (a == null) return false;
        render((int) a[0], (int) a[1], (float[]) a[2], (int[]) a[3], (float[]) a[4], (float[]) a[5], (float) a[6], (float) a[7], (float) a[8], (int) a[9], (int) a[10]);
        return true;
    }

    /**
     * Before the first real frame: allocates the RAW texture at its full size and runs the shader once into the current surface (nothing is
     * sent to the encoder), so the first frames do not pay for the allocation and the driver's first-use work.
     */
    void warm(int w, int h, int outW, int outH) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex);
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2);
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16UI, w, h, 0, GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, null);
        tw = w;
        th = h;
        render(w, h, new float[]{0, 0, 0, 0, 1}, new int[]{0, 1, 1, 2}, new float[]{1, 1, 1}, new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1},
                ((w - outW) / 2) & ~1, ((h - outH) / 2) & ~1, 1f, outW, outH);
        GLES30.glFinish();
    }

    private void render(int w, int h, float[] levels, int[] cfa, float[] gain, float[] ccm, float offX, float offY, float scale, int outW, int outH) {
        GLES30.glViewport(0, 0, outW, outH);
        GLES30.glUseProgram(program);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex);
        GLES30.glUniform1i(uRaw, 0);
        GLES30.glUniform2i(uSize, w, h);
        GLES30.glUniform2f(uOff, offX, offY);
        GLES30.glUniform1f(uSc, scale);
        float[] mw = mono;
        GLES30.glUniform4f(uMono, mw[0], mw[1], mw[2], mw[3]);
        GLES30.glUniform2i(uDim, outW, outH);
        GLES30.glUniform4f(uBlk, levels[0], levels[1], levels[2], levels[3]);
        GLES30.glUniform1f(uWht, levels[4]);
        GLES30.glUniform4i(uCfa, cfa[0], cfa[1], cfa[2], cfa[3]);
        GLES30.glUniform3f(uGain, gain[0], gain[1], gain[2]);
        GLES30.glUniformMatrix3fv(uCcm, 1, true, ccm, 0);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
    }

    void release() {
        if (tex != 0) GLES30.glDeleteTextures(1, new int[]{tex}, 0);
        if (program != 0) GLES30.glDeleteProgram(program);
        tex = 0;
        program = 0;
    }
}
