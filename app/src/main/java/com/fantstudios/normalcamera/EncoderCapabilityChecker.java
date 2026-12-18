package com.fantstudios.normalcamera;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.util.Range;

import java.util.Locale;

/** Reads what the phone's HEVC encoders and EGL can do for 10-bit video. Read-only: no codec is created or started. */
class EncoderCapabilityChecker {
    private EncoderCapabilityChecker() { }

    private static final int[] STANDARD_FPS = {24, 25, 30, 48, 50, 60, 120};
    private static final int COLOR_FORMAT_P010 = 54;               // COLOR_FormatYUVP010
    private static final int COLOR_FORMAT_ABGR2101010 = 0x7F00A000; // COLOR_Format32bitABGR2101010

    static void check(RecordingStatusModel m) {
        egl(m, 10);
        encoders(m, false);
        // No usable Main10 encoder: try plain 8-bit HEVC Main, which nearly every phone has.
        if (m.gateLevel(RecordingStatusModel.Gate.HEVC_MAIN10) == RecordingStatusModel.Level.FAIL && m.rawW > 0) {
            RecordingStatusModel.Level eglL = m.gateLevel(RecordingStatusModel.Gate.EGL_10BIT), hevcL = m.gateLevel(RecordingStatusModel.Gate.HEVC_MAIN10);
            String eglT = m.gateText(RecordingStatusModel.Gate.EGL_10BIT), hevcT = m.gateText(RecordingStatusModel.Gate.HEVC_MAIN10);
            encoders(m, true);
            boolean ok = m.encoderName != null && m.gateLevel(RecordingStatusModel.Gate.HEVC_MAIN10) == RecordingStatusModel.Level.PASS;
            if (ok) {
                m.eightBit = true;
                egl(m, 8);
                ok = m.gateLevel(RecordingStatusModel.Gate.EGL_10BIT) == RecordingStatusModel.Level.PASS;
            }
            if (!ok) {   // 8-bit does not work either: report the 10-bit reasons, as before
                m.eightBit = false;
                m.encoderName = null;
                m.gate(RecordingStatusModel.Gate.EGL_10BIT, eglL, eglT);
                m.gate(RecordingStatusModel.Gate.HEVC_MAIN10, hevcL, hevcT);
            }
        }
    }

    // ---------- 10-bit EGL ----------

    private static void egl(RecordingStatusModel m, int bits) {
        m.section(bits + "-BIT EGL");
        EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        // The display is shared with the app's own GL: it is initialised here but never terminated.
        if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, version, 0, version, 1)) {
            m.add(RecordingStatusModel.Level.FAIL, "EGL display could not be initialised");
            m.gate(RecordingStatusModel.Gate.EGL_10BIT, RecordingStatusModel.Level.FAIL, "EGL display could not be initialised");
            return;
        }
        m.info("EGL " + version[0] + "." + version[1]);

        // Three kinds of 10-bit window config, strictest first. The real test is the surface on the encoder at record time.
        final String tag = bits + "-bit";
        String[] kinds = {"ES3 and marked recordable", "ES3, not marked recordable", "ES2 bit (an ES3 context is tried on it)"};
        EGLConfig any = null;
        int kind = -1;
        for (int k = 0; k < 3 && any == null; k++) {
            EGLConfig c = pick(display, k != 2, k == 0, bits);
            if (c == null) { m.info("No " + tag + " config: " + kinds[k]); continue; }
            int[] v0 = new int[1];
            EGLContext ctx = EGL14.eglCreateContext(display, c, EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
            boolean ok = ctx != null && ctx != EGL14.EGL_NO_CONTEXT;
            if (ok) EGL14.eglDestroyContext(display, ctx);
            m.info((ok ? tag + " config found, ES3 context works: " : tag + " config found, but an ES3 context failed (0x" + Integer.toHexString(EGL14.eglGetError()) + "): ") + kinds[k]);
            if (ok) { any = c; kind = k; }
        }
        if (any == null) {
            m.add(RecordingStatusModel.Level.FAIL, "No " + tag + " window config that gives an ES3 context");
            m.gate(RecordingStatusModel.Gate.EGL_10BIT, RecordingStatusModel.Level.FAIL, "no " + tag + " config with an ES3 context");
            return;
        }
        int[] v = new int[1];
        StringBuilder sizes = new StringBuilder();
        for (int a : new int[]{EGL14.EGL_RED_SIZE, EGL14.EGL_GREEN_SIZE, EGL14.EGL_BLUE_SIZE, EGL14.EGL_ALPHA_SIZE}) {
            EGL14.eglGetConfigAttrib(display, any, a, v, 0);
            sizes.append(sizes.length() == 0 ? "" : "/").append(v[0]);
        }
        m.add(RecordingStatusModel.Level.PASS, "Window config R/G/B/A bits " + sizes + ", " + kinds[kind]);
        m.gate(RecordingStatusModel.Gate.EGL_10BIT, RecordingStatusModel.Level.PASS,
                (bits == 8 ? "8-bit fallback, " : "") + "config " + sizes + " (" + (kind == 0 ? "recordable" : "surface on the encoder checked when recording starts") + ")");
    }

    private static EGLConfig pick(EGLDisplay display, boolean es3, boolean recordable, int bits) {
        int a = bits == 10 ? 2 : 8;
        int[] attribs = recordable
                ? new int[]{EGL14.EGL_RED_SIZE, bits, EGL14.EGL_GREEN_SIZE, bits, EGL14.EGL_BLUE_SIZE, bits, EGL14.EGL_ALPHA_SIZE, a,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                        EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE}
                : new int[]{EGL14.EGL_RED_SIZE, bits, EGL14.EGL_GREEN_SIZE, bits, EGL14.EGL_BLUE_SIZE, bits, EGL14.EGL_ALPHA_SIZE, a,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_RENDERABLE_TYPE, es3 ? EGLExt.EGL_OPENGL_ES3_BIT_KHR : EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] n = new int[1];
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, n, 0) || n[0] < 1) return null;
        return configs[0];
    }

    // ---------- HEVC Main10 encoders ----------

    private static void encoders(RecordingStatusModel m, boolean eight) {
        final int profile = eight ? MediaCodecInfo.CodecProfileLevel.HEVCProfileMain : MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10;
        final String pn = eight ? "Main" : "Main10";
        m.section(eight ? "HEVC ENCODERS (8-BIT FALLBACK)" : "HEVC ENCODERS");
        String mime = MediaFormat.MIMETYPE_VIDEO_HEVC;
        MediaCodecInfo[] infos;
        try { infos = new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos(); }
        catch (Exception e) { infos = new MediaCodecInfo[0]; }

        boolean bestHw = false, reachedSize = false;
        int found = 0, main10Count = 0, surfaceCount = 0;
        String lastSizeProblem = null;

        for (MediaCodecInfo info : infos) {
            if (!info.isEncoder() || !supports(info, mime)) continue;
            found++;
            MediaCodecInfo.CodecCapabilities caps;
            try { caps = info.getCapabilitiesForType(mime); } catch (Exception e) { continue; }

            int maxLevel = -1;
            for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels)
                if (pl.profile == profile) maxLevel = Math.max(maxLevel, pl.level);
            boolean main10 = maxLevel >= 0;
            boolean surface = false, p010 = false, abgr = false;
            for (int f : caps.colorFormats) {
                surface |= f == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface;
                p010 |= f == COLOR_FORMAT_P010;
                abgr |= f == COLOR_FORMAT_ABGR2101010;
            }
            boolean hw = info.isHardwareAccelerated() && !info.isSoftwareOnly();
            if (main10) main10Count++;
            if (surface) surfaceCount++;

            m.info(info.getName() + (hw ? "  [hardware]" : "  [software]"));
            m.add(main10 ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.FAIL,
                    "  " + pn + " profile: " + (main10 ? "yes, max level 0x" + Integer.toHexString(maxLevel) : "no"));
            m.add(surface ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.FAIL, "  Surface input: " + (surface ? "yes" : "no"));
            m.info("  Other inputs: " + (p010 ? "P010 " : "") + (abgr ? "ABGR2101010 " : "") + (!p010 && !abgr ? "none listed" : ""));

            MediaCodecInfo.VideoCapabilities vc = caps.getVideoCapabilities();
            if (vc == null) { m.add(RecordingStatusModel.Level.FAIL, "  No video capabilities reported"); continue; }
            m.info(String.format(Locale.US, "  Size %s x %s, step %dx%d", vc.getSupportedWidths(), vc.getSupportedHeights(), vc.getWidthAlignment(), vc.getHeightAlignment()));
            m.info(String.format(Locale.US, "  Bitrate %.0f-%.0f Mbit/s", vc.getBitrateRange().getLower() / 1e6, vc.getBitrateRange().getUpper() / 1e6));
            MediaCodecInfo.EncoderCapabilities ec = caps.getEncoderCapabilities();
            if (ec != null)
                m.info("  Bitrate modes: " + (ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) ? "CBR " : "")
                        + (ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) ? "VBR " : "")
                        + (ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ) ? "CQ" : ""));

            if (!main10 || !surface) continue;
            if (m.rawW <= 0) continue;   // RAW size unknown: nothing to test the encoder against

            int[] size = m.wantW > 0 ? target(vc, m) : fit(vc, m.rawW, m.rawH);
            if (size == null) {
                lastSizeProblem = info.getName() + " accepts no size near " + m.rawW + "x" + m.rawH;
                m.add(RecordingStatusModel.Level.FAIL, "  " + m.rawW + "x" + m.rawH + ": not supported, no usable centred crop");
                continue;
            }
            boolean crop = size[0] != m.rawW || size[1] != m.rawH;
            double upper;
            try { upper = vc.getSupportedFrameRatesFor(size[0], size[1]).getUpper(); }
            catch (IllegalArgumentException e) { upper = 0; }
            m.add(RecordingStatusModel.Level.PASS, String.format(Locale.US, "  %dx%d%s, up to %.0f fps", size[0], size[1], crop ? " (centred crop of the RAW frame)" : " (full RAW frame)", upper));

            reachedSize = true;
            if (m.encoderName == null || (hw && !bestHw)) {   // First usable encoder wins; a hardware one replaces a software one
                choose(m, info, caps, vc, ec, size, crop, mime, profile, pn);
                if (info.getName().equals(m.encoderName)) bestHw = hw;
            }
        }

        if (found == 0) {
            m.add(RecordingStatusModel.Level.FAIL, "No HEVC encoder found");
            m.gate(RecordingStatusModel.Gate.HEVC_MAIN10, RecordingStatusModel.Level.FAIL, "no HEVC encoder");
        } else if (main10Count == 0) {
            m.gate(RecordingStatusModel.Gate.HEVC_MAIN10, RecordingStatusModel.Level.FAIL, "no HEVC encoder offers the " + pn + " profile");
        } else if (surfaceCount == 0) {
            m.gate(RecordingStatusModel.Gate.HEVC_MAIN10, RecordingStatusModel.Level.FAIL, "no HEVC encoder takes surface input");
        } else if (m.rawW <= 0) {
            m.gate(RecordingStatusModel.Gate.HEVC_MAIN10, RecordingStatusModel.Level.NV, "RAW size unknown, so the encoder could not be matched to it");
        } else if (!reachedSize) {
            m.gate(RecordingStatusModel.Gate.HEVC_MAIN10, RecordingStatusModel.Level.FAIL, lastSizeProblem == null ? "no encoder accepted the RAW size" : lastSizeProblem);
        } else if (m.encoderName == null) {
            m.gate(RecordingStatusModel.Gate.HEVC_MAIN10, RecordingStatusModel.Level.FAIL, "no encoder accepted the exact " + pn + " surface format at a usable frame rate");
        } else {
            StringBuilder fps = new StringBuilder();
            for (int f : m.fpsChoices) fps.append(fps.length() == 0 ? "" : ", ").append(f);
            m.gate(RecordingStatusModel.Gate.HEVC_MAIN10, RecordingStatusModel.Level.PASS,
                    (eight ? "8-bit fallback: " : "") + m.encoderName + " " + m.outW + "x" + m.outH + (m.cropped ? " (crop)" : "") + (fps.length() == 0 ? "" : ", " + fps + " fps"));
        }
    }

    /** Stores the chosen encoder, size, rates and bitrate range, after asking it about the exact format. */
    private static void choose(RecordingStatusModel m, MediaCodecInfo info, MediaCodecInfo.CodecCapabilities caps,
                               MediaCodecInfo.VideoCapabilities vc, MediaCodecInfo.EncoderCapabilities ec, int[] size, boolean crop, String mime, int profile, String pn) {
        Range<Double> rates;
        try { rates = vc.getSupportedFrameRatesFor(size[0], size[1]); } catch (IllegalArgumentException e) { return; }
        double top = m.rawMaxFps > 0 ? Math.min(m.rawMaxFps, rates.getUpper()) : rates.getUpper();
        java.util.List<Integer> choices = new java.util.ArrayList<>();
        for (int f : STANDARD_FPS) if (f <= top + 0.01 && rates.contains((double) f)) choices.add(f);
        if (choices.isEmpty()) {
            m.add(RecordingStatusModel.Level.FAIL, "  No standard frame rate fits both the RAW stream and this encoder");
            return;
        }

        Range<Integer> br = vc.getBitrateRange();
        int bps = Math.max(br.getLower(), Math.min(br.getUpper(), 50_000_000));
        MediaFormat f = MediaFormat.createVideoFormat(mime, size[0], size[1]);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_PROFILE, profile);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bps);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, choices.get(choices.size() - 1));
        boolean ok = caps.isFormatSupported(f);
        m.add(ok ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.FAIL,
                "  Exact format check (" + pn + ", surface, " + bps / 1000000 + " Mbit/s): " + (ok ? "accepted" : "rejected"));
        if (!ok) return;

        m.encoderName = info.getName();
        m.outW = size[0]; m.outH = size[1]; m.cropped = crop;
        m.bitrateMin = br.getLower(); m.bitrateMax = br.getUpper();
        m.cbrSupported = ec != null && ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        m.fpsChoices.clear();
        m.fpsChoices.addAll(choices);
    }

    /**
     * The RAW size if the encoder takes it; otherwise the largest centred crop of the same shape that it does take,
     * stepping down by its size alignment. Returns {w, h} or null.
     */
    private static int[] fit(MediaCodecInfo.VideoCapabilities vc, int w, int h) {
        if (vc.isSizeSupported(w, h)) return new int[]{w, h};
        int wa = Math.max(2, vc.getWidthAlignment()), ha = Math.max(2, vc.getHeightAlignment());
        for (int cw = w - w % wa; cw >= wa * 16; cw -= wa) {
            int ch = (int) ((long) cw * h / w);
            ch -= ch % ha;
            if (ch < ha * 16 || cw > w || ch > h) continue;
            if (vc.isSizeSupported(cw, ch)) return new int[]{cw, ch};
        }
        return null;
    }

    /** The size asked for (4K or 1080p), only when the RAW frame has at least that many pixels (no upscaling) and the encoder takes it. */
    private static int[] target(MediaCodecInfo.VideoCapabilities vc, RecordingStatusModel m) {
        if (m.rawW < m.wantW || m.rawH < m.wantH) return null;
        if (vc.isSizeSupported(m.wantW, m.wantH)) return new int[]{m.wantW, m.wantH};
        for (int a : new int[]{4, 8, 16, 32}) {   // The height stays; the width moves to the nearest size the encoder's alignment allows
            int w = (int) Math.round(m.wantW / (double) a) * a;
            if (w <= m.rawW && vc.isSizeSupported(w, m.wantH)) return new int[]{w, m.wantH};
        }
        return null;
    }

    private static boolean supports(MediaCodecInfo info, String mime) {
        for (String t : info.getSupportedTypes()) if (t.equalsIgnoreCase(mime)) return true;
        return false;
    }
}
