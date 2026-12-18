package com.fantstudios.normalcamera;

import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;

import java.util.ArrayList;
import java.util.List;

/**
 * What the RAW video checks found (Stage 1). Later stages add frame counters and the per-file validation here.
 * Nothing in this class touches the camera, EGL or a codec.
 */
class RecordingStatusModel {
    enum Level { PASS, FAIL, INFO, NV }   // NV = not verified: never shown as a pass

    enum Gate { RAW_CAPTURE, RAW_PREVIEW, EGL_10BIT, HEVC_MAIN10, COLOUR_METADATA, PERFORMANCE }

    private static final String[] GATE_NAMES = {"RAW capture", "RAW + preview", "10-bit EGL", "HEVC Main10", "Colour metadata", "Performance"};

    private static class Line {
        final Level level; final String text; final boolean heading;
        Line(Level level, String text, boolean heading) { this.level = level; this.text = text; this.heading = heading; }
    }

    private final List<Line> lines = new ArrayList<>();
    private final Level[] gateLevel = new Level[Gate.values().length];
    private final String[] gateText = new String[Gate.values().length];

    // Filled by the checkers, read by later stages
    int rawW, rawH;                 // RAW output size that was checked
    double rawMaxFps;               // Fastest rate the RAW stream timing allows at that size (0 = unknown)
    String cropKey;                 // Crop ratio and size choice this check was made for
    int wantW, wantH;               // Video size asked for (4K 3840x2160 or 1080p 1920x1080), a centred 16:9 window of the RAW frame
    int outW, outH;                 // Encoded size that would be used (equal to RAW size unless a centred crop is needed)
    boolean cropped;                // outW x outH is a centred crop of the RAW frame
    String encoderName;             // Chosen HEVC Main10 surface-input encoder, or null
    int bitrateMin, bitrateMax;     // Bits per second, as the encoder reports it
    boolean cbrSupported;
    final List<Integer> fpsChoices = new ArrayList<>();   // Rates supported by both the RAW stream and the encoder at outW x outH

    boolean eightBit;               // No Main10 encoder: recording uses 8-bit HEVC Main instead
    boolean rawRecordingAvailable;
    String reason;                  // Why RAW recording is disabled, or null

    RecordingStatusModel() {
        for (Gate g : Gate.values()) { gateLevel[g.ordinal()] = Level.NV; gateText[g.ordinal()] = "not checked"; }
    }

    void section(String title) { lines.add(new Line(Level.INFO, title, true)); }
    void add(Level level, String text) { lines.add(new Line(level, text, false)); }
    void info(String text) { add(Level.INFO, text); }

    void gate(Gate g, Level level, String text) { gateLevel[g.ordinal()] = level; gateText[g.ordinal()] = text; }
    Level gateLevel(Gate g) { return gateLevel[g.ordinal()]; }
    String gateText(Gate g) { return gateText[g.ordinal()]; }

    /** Decides whether RAW recording may be offered. Only a failed gate disables it; the rest of the app is not affected. */
    void finish() {
        if (gateLevel(Gate.COLOUR_METADATA) == Level.NV && gateText[Gate.COLOUR_METADATA.ordinal()].equals("not checked"))
            gate(Gate.COLOUR_METADATA, Level.NV, "Checked on each finished file (Stage 3). Never assumed.");
        if (gateText[Gate.PERFORMANCE.ordinal()].equals("not checked"))
            gate(Gate.PERFORMANCE, Level.NV, "Measured while recording (Stage 3). Zero dropped frames is not promised.");
        reason = null;
        for (Gate g : new Gate[]{Gate.RAW_CAPTURE, Gate.RAW_PREVIEW, Gate.EGL_10BIT, Gate.HEVC_MAIN10}) {
            if (gateLevel(g) == Level.FAIL) { reason = GATE_NAMES[g.ordinal()] + ": " + gateText[g.ordinal()]; break; }
        }
        for (Gate g : new Gate[]{Gate.RAW_CAPTURE, Gate.EGL_10BIT, Gate.HEVC_MAIN10}) {   // Not failed, but not proven either: say which
            if (reason == null && gateLevel(g) != Level.PASS) reason = GATE_NAMES[g.ordinal()] + ": " + gateText[g.ordinal()];
        }
        rawRecordingAvailable = reason == null
                && gateLevel(Gate.RAW_CAPTURE) == Level.PASS
                && gateLevel(Gate.EGL_10BIT) == Level.PASS
                && gateLevel(Gate.HEVC_MAIN10) == Level.PASS;
    }

    private static int color(Level l) {
        switch (l) { case PASS: return 0xFF3DFF6E; case FAIL: return 0xFFFF5252; case NV: return 0xFFFFB000; default: return 0xFFC9CED6; }
    }

    private static String tag(Level l) {
        switch (l) { case PASS: return "PASS  "; case FAIL: return "FAIL  "; case NV: return "N/V   "; default: return "      "; }
    }

    CharSequence render() {
        SpannableStringBuilder b = new SpannableStringBuilder();
        heading(b, "RAW VIDEO CAPABILITY");
        line(b, rawRecordingAvailable ? Level.PASS : Level.FAIL,
                rawRecordingAvailable ? "RAW recording can be offered on this phone." : "RAW recording is disabled. " + (reason == null ? "A required check could not pass yet." : reason));
        line(b, Level.INFO, "Stage 1 only reads capabilities. Nothing is recorded.");
        heading(b, "\nGATES");
        for (Gate g : Gate.values()) line(b, gateLevel[g.ordinal()], GATE_NAMES[g.ordinal()] + ": " + gateText[g.ordinal()]);
        for (Line l : lines) {
            if (l.heading) heading(b, "\n" + l.text);
            else line(b, l.level, l.text);
        }
        return b;
    }

    String plain() { return render().toString(); }

    /** Only the detail lines (for a recording's result, which has no capability gates). */
    CharSequence renderLines() {
        SpannableStringBuilder b = new SpannableStringBuilder();
        for (Line l : lines) {
            if (l.heading) heading(b, (b.length() == 0 ? "" : "\n") + l.text);
            else line(b, l.level, l.text);
        }
        return b;
    }

    String plainLines() { return renderLines().toString(); }

    private void heading(SpannableStringBuilder b, String t) {
        int s = b.length();
        b.append(t).append('\n');
        b.setSpan(new StyleSpan(Typeface.BOLD), s, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        b.setSpan(new ForegroundColorSpan(0xFFFFFFFF), s, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private void line(SpannableStringBuilder b, Level l, String t) {
        int s = b.length();
        b.append(tag(l)).append(t).append('\n');
        b.setSpan(new ForegroundColorSpan(color(l)), s, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
}
