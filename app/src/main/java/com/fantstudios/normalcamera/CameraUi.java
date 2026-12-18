package com.fantstudios.normalcamera;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.*;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;

/**
 * The whole camera screen, drawn in a 360 x 800 design space exactly like RawCam_mirrorless_UI.html:
 * status row, quick toggles, flash dials, settings, lens row, live view overlays,
 * the shutter button in the view, and the bottom controls.
 */
class CameraUi extends View {
    interface Host {
        void swipeRight();              // Swipe right on the viewfinder: open the gallery
        void changed();                 // A dial, toggle or slider changed: re-apply to the camera
        void shutter();
        boolean recording();            // A video is being recorded
        void recordToggle();            // Start recording, or ask to stop
        void videoMode(boolean on);     // Photo <-> video mode (the shutter button is the record button in video mode)
        void videoSettings();           // Video mode: the settings button was tapped
        void lensPick(int index);
        void setting(String key);       // A settings-page row changed
        void brightness(float level);   // 0.25 .. 1
        void quick(int index, boolean on);
        void focusAt(float u, float v);                 // Touch focus; u,v = 0..1 across the live view
        void whiteBalanceAt(float u, float v);          // Touch white balance, same coordinates
        void previewRect(int left, int top, int width, int height);
    }

    static final float W = 360f, H = 800f, TP = 6f;
    static final int AMBER = 0xFFFFB000, GREY = 0xFF8A8F99, TEXT = 0xFFF2F2F2, GREEN = 0xFF3DFF6E;
    static final float LO = 0.1f, HI = 4f, X0 = 52f, PX = 230f / (HI - LO);
    static final float[] DEFAULT = {2f, 1f, 2f};
    private static final int[] RGBC = {0xFFFF5252, 0xFF4CD964, 0xFF4D8DFF};
    private static final String[] RGBL = {"R", "G", "B"};
    static final String[] CMPN = {"OFF", "RULE OF THIRDS", "GOLDEN RATIO", "DIAGONALS", "CENTER", "GOLDEN TRIANGLES", "GOLDEN SPIRAL", "GRID 4x4"};
    static final String[] MTN = {"MATRIX", "CENTER-WEIGHTED", "SPOT"};
    static final String[] QTN = {"IMAGE STABILISATION", "LOCATION TAG", "ROTATION", "VIEWFINDER"};

    // Dial order: 0 focus, 1 shutter, 2 ISO, 3 flash power, 4 flash speed, 5 exposure compensation
    final Ruler.Focus focus = new Ruler.Focus();
    final Ruler.Shutter shutter = new Ruler.Shutter();
    final Ruler.Iso iso = new Ruler.Iso();
    final Ruler.Power power = new Ruler.Power();
    final Ruler.Speed speed = new Ruler.Speed();
    final Ruler.Ev ev = new Ruler.Ev();
    final Ruler[] dials = {focus, shutter, iso, power, speed, ev};
    private static final float[] TOP = {750, 664, 707, 68, 34, 634};
    private static final float[] CX = {180, 180, 180, 199, 199, 180};

    // Exposure / focus / white balance modes
    final boolean[] auto = {true, true, true};          // Focus, shutter, ISO (true = automatic); a fresh install starts fully automatic
    boolean aeLock, rgbAuto = true, mono, rgbOpen;
    final float[] gains = {2f, 1f, 2f};
    int levelEdit;                                    // 0 = not typing, 1 = typing the white level, 2 = the black level, 3 / 4 = the custom crop ratio width / height

    // Crop: removes the pixels outside the window from the DNG itself
    static final String[] CROPN = {"OFF", "21:9", "16:9", "5:4", "4:3", "3:2", "2:1", "1:1"};
    static final int[][] CROPR = {{0, 0}, {21, 9}, {16, 9}, {5, 4}, {4, 3}, {3, 2}, {2, 1}, {1, 1}};
    int cropPreset;                                   // Index in CROPN; CROPN.length = the custom ratio
    int cropW, cropH;                                 // The custom ratio, width : height of the RAW frame; 0 = blank
    final Ruler.CropZoom cropZoom = new Ruler.CropZoom();
    int srcW, srcH;                                   // Size of the RAW frame, set by the activity
    private boolean cropMenu;
    private float cdPos, cdV;

    /** The crop window {x, y, w, h} in sensor pixels for a frame of this size, or null when nothing is cropped. */
    int[] cropWindow(int sw, int sh) { return cropWindow(sw, sh, cropPreset, cropW, cropH, cropZoom.tick()); }

    /** The same for settings captured earlier (the photo is written on another thread). */
    static int[] cropWindow(int sw, int sh, int preset, int customW, int customH, int zoomTick) {
        int rw = 0, rh = 0;
        if (preset >= 1 && preset < CROPR.length) { rw = CROPR[preset][0]; rh = CROPR[preset][1]; }
        else if (preset == CROPR.length) { rw = customW; rh = customH; }
        return CropMath.window(sw, sh, rw, rh, zoomTick);
    }

    /** The RAW frame's own shape (4:3, 3:2, ...). Common ratios are matched within 1 %. */
    private String nativeText() {
        if (srcW <= 0 || srcH <= 0) return "OFF";
        double r = (double) srcW / srcH;
        int[][] common = {{4, 3}, {3, 2}, {16, 9}, {5, 4}, {1, 1}, {2, 1}, {21, 9}};
        for (int[] c : common) if (Math.abs(r - (double) c[0] / c[1]) < 0.01 * r) return c[0] + ":" + c[1];
        int a = srcW, b = srcH;
        while (b != 0) { int t = a % b; a = b; b = t; }
        if (srcW / a <= 99 && srcH / a <= 99) return srcW / a + ":" + srcH / a;
        return String.format(java.util.Locale.US, "%.2f", r);
    }

    private String ratioText(int preset) {
        return preset < CROPR.length ? CROPN[preset] : cropW + ":" + cropH;
    }

    /** Short text for the crop pill. */
    private String cropText() {
        int z = cropZoom.tick();
        if (cropPreset == 0) return z > 0 ? Ruler.trim(Ruler.CropZoom.zoom(z), 2) + "x" : "";
        return ratioText(cropPreset) + (z > 0 ? "+" : "");
    }
    private String levelText = "";
    int wLv = -1, bLv = -1;                           // White and black level in raw numbers (for example 1024 and 64); -1 = blank = Auto
    final float[] autoGains = {2f, 1f, 2f};
    private final float[] savedGains = {2f, 1f, 2f};
    float meterEv;                                      // How far the exposure is from what the scene needs (manual meter)
    boolean afLocked, afTouch;                        // afTouch = touch-focus box is showing
    private float prevAfX = 180, prevAfY = 385, tapX = 180, tapY = 385;   // tapX/Y: the touch itself, not clamped to the box limits
    float afX = 180, afY = 385;                        // Where the focus box sits (design space)

    // Display and settings
    int cmp = 1, mtM, timer;                            // Composition guide, metering mode, timer seconds
    boolean level = true, peak = true, zebra = true, snd = true, hap = true, fc, png = true, dng = false, afc;
    String saveDir = Saving.DEFAULT_FOLDER, namePrefix = "";   // Settings > SAVING
    int nameFormat;
    boolean prefixEditing;
    private float setScroll, scrollFrom;                       // How far the Settings page is scrolled
    int bufMb = 1024;                                     // RAM for photos waiting to be developed: 256..4096 MB
    boolean oisOk;   // The active lens has optical stabilisation (LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION lists ON)
    final boolean[] quick = {true, false, false, true};  // OIS, location, rotation (unused), viewfinder on/off
    boolean viewfinder() { return quick[3]; }
    int rot = 2;                                          // Rotation toggle state shown on the button (0 portrait, 2 auto)
    float bright = 1f;
    String lens = "", temp = "", ram = "", storage = "", countdown = "";
    float batt = 1f;
    boolean charging, busy, longShot;
    Bitmap assist;
    long assistAt;   // When the assist overlay was made; an old one is never drawn
    float tilt, pitch;
    int devDeg;                                        // Phone turned clockwise from upright portrait (0/90/180/270), from the motion sensor
    private float uiAng;                               // How far icons are turned right now (animated toward the held angle)
    /** The angle the icons should be turned back by: forced by the rotation setting, or following the phone. */
    private int heldAngle() { return rot == 0 ? 0 : rot == 1 ? 270 : devDeg; }
    boolean brightOverride;                             // False: the slider just follows the system brightness
    float zoom = 1f, zx = .5f, zy = .5f;               // Viewfinder-only pinch zoom
    private boolean pinching;
    private float pfx, pfy;
    private final android.view.ScaleGestureDetector pinch = new android.view.ScaleGestureDetector(getContext(), new android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
        @Override public boolean onScaleBegin(android.view.ScaleGestureDetector d) {
            pfx = (d.getFocusX() - ox) / s / 360f; pfy = ((d.getFocusY() - oy) / s - 145) / 480f;
            return true;
        }
        @Override public boolean onScale(android.view.ScaleGestureDetector d) {
            float fx = (d.getFocusX() - ox) / s / 360f, fy = ((d.getFocusY() - oy) / s - 145) / 480f;
            float sx = zx + (pfx - .5f) / zoom, sy = zy + (pfy - .5f) / zoom;   // The point under the fingers
            float z = Math.max(1f, Math.min(8f, zoom * d.getScaleFactor()));
            zx = Math.max(.5f / z, Math.min(1 - .5f / z, sx - (fx - .5f) / z));
            zy = Math.max(.5f / z, Math.min(1 - .5f / z, sy - (fy - .5f) / z));
            zoom = z; pfx = fx; pfy = fy;
            CameraUi.this.host.changed(); invalidate();
            return true;
        }
    });
    String[] lensNames = new String[0], lensKinds = new String[0];
    int lensSel;
    private boolean pressed, lensMenu;

    private final Host host;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private float s = 1, ox, oy;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG),
            text = new Paint(Paint.ANTI_ALIAS_FLAG), bmp = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF r = new RectF();
    private final Path path = new Path();
    private Shader button;

    // Touch state
    private static final int NONE = 0, DIAL = 1, TRACK = 2, TAP = 4, TIMER_SL = 6, BRIGHT = 8, SHUTTER = 9, CROPDIAL = 10, BUFFER = 11, SCROLL = 12;
    private int mode, dialI = -1, trackI = -1;
    private float downX, downY, p0, lastX, vel, bx, bv, maxX, maxY;
    private long lastT, lastTrackTap, lastStatus;
    private boolean fine, dialAuto, aeLongFired;
    private int popI = -1;
    private final ValueAnimator[] anims = new ValueAnimator[6];
    private boolean settingsOpen, cmpMenu, mtMenu, timerMenu;
    private final Runnable hidePop = () -> { popI = -1; invalidate(); CameraUi.this.host.changed(); };
    private boolean holdFired, boxMoved;

    /** The touch turned out to be a swipe or a pinch: the focus box goes back where it was. */
    private void restoreBox() {
        if (!boxMoved) return;
        boxMoved = false;
        afX = prevAfX; afY = prevAfY;
        invalidate();
    }
    // Touch white balance (manual RGB only): press and hold something white or gray
    private float wbX, wbY;       // Where the mark sits
    private String wbMark;        // "WB", or why it could not be read; null = no mark
    private boolean wbArmed;      // A finger is down that may become a hold: the focus box stays put on screen until it is known
    private final Runnable hideWb = () -> { wbMark = null; invalidate(); };
    private final Runnable wbHold = () -> {
        holdFired = true;
        wbArmed = false;
        restoreBox();             // A hold is not a focus touch
        wbX = tapX;
        wbY = tapY;
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        CameraUi.this.host.whiteBalanceAt(tapX / W, (tapY - 145) / 480f);
    };

    /** The answer to whiteBalanceAt: the red, green and blue gains, or why there are none. */
    void whiteBalanceDone(float[] g, String problem) {
        if (rgbAuto || mono) return;
        if (g != null) for (int i = 0; i < 3; i++) gains[i] = rv(g[i]);
        wbMark = g != null ? "WB" : problem;
        handler.removeCallbacks(hideWb);
        handler.postDelayed(hideWb, 1200);
        if (g != null) host.changed();
        invalidate();
    }
    private final Runnable aeHold = () -> {
        if (auto[1] && auto[2]) { aeLock = !aeLock; aeLongFired = true; CameraUi.this.host.changed(); invalidate(); }
    };

    CameraUi(Context c, Host host) {
        super(c);
        this.host = host;
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        text.setTypeface(Typeface.DEFAULT);
    }

    // ---------- state used by MainActivity ----------

    /** Everything the user set, as one string for the preferences. */
    String saveState() {
        return String.format(java.util.Locale.US, "%d,%d,%d,%d,%d,%d|%d,%d,%d|%d,%d,%d,%d|%.2f,%.2f,%.2f|%.2f|%d,%d,%d,%d|%d,%d",
                focus.tick(), shutter.tick(), iso.tick(), power.tick(), speed.tick(), ev.tick(),
                auto[0] ? 1 : 0, auto[1] ? 1 : 0, auto[2] ? 1 : 0,
                rgbAuto ? 1 : 0, mono ? 1 : 0, fc ? 1 : 0, rgbOpen ? 1 : 0,
                gains[0], gains[1], gains[2], bright,
                quick[0] ? 1 : 0, quick[1] ? 1 : 0, quick[3] ? 1 : 0, aeLock ? 1 : 0, wLv, bLv);
    }

    void restoreState(String st) {
        try {
            String[] g = st.split("\\|");
            String[] a = g[0].split(",");
            Ruler[] rs = {focus, shutter, iso, power, speed, ev};
            for (int i = 0; i < 6; i++) rs[i].pos = rs[i].clampPos(Integer.parseInt(a[i]));
            a = g[1].split(",");
            for (int i = 0; i < 3; i++) auto[i] = a[i].equals("1");
            a = g[2].split(",");
            rgbAuto = a[0].equals("1"); mono = a[1].equals("1"); fc = a[2].equals("1"); rgbOpen = a[3].equals("1");
            a = g[3].split(",");
            for (int i = 0; i < 3; i++) gains[i] = rv(Float.parseFloat(a[i]));
            /* brightness follows the system unless the slider is moved */
            a = g[5].split(",");
            quick[0] = a[0].equals("1"); quick[1] = a[1].equals("1"); 
            aeLock = a[3].equals("1") && auto[1] && auto[2];
            if (g.length > 6) { a = g[6].split(","); wLv = Integer.parseInt(a[0]); bLv = Integer.parseInt(a[1]); }
        } catch (RuntimeException e) { /* keep defaults */ }
    }

    boolean gainsManual() { return !rgbAuto; }
    boolean fullManual() { return !auto[1] && !auto[2]; }
    float[] monoGains() { return rgbAuto ? DEFAULT : gains; }
    /** Preview goes gray while shutter, ISO or exposure is being adjusted. */
    boolean grayPreview() { return (mono || ((popI == 1 || popI == 2 || popI == 5) && !fc)); }
    // ---------- video mode (Stage 2: the mode switch only; recording comes in Stage 3) ----------

    boolean rec;                      // Recording right now (set by MainActivity)
    int recSecs;                      // How long, for the clock
    boolean videoMode;                // The shutter is the record button, and the timer button is the video settings button
    boolean videoOk;                  // This phone passed the RAW video checks (set by MainActivity)
    String videoWhy = "";             // Why not, when it did not
    private boolean shutterHeld;      // The current press was held long enough to switch mode
    private String banner = "";
    private final Runnable clearBanner = () -> { banner = ""; invalidate(); };
    /** Holding the shutter (photo) or the record button (video) for this long switches mode. */
    private final Runnable shutterHold = new Runnable() {
        @Override public void run() {
            if (mode != SHUTTER) return;
            shutterHeld = true;
            if (!videoMode && !videoOk) { say(whyNoVideo()); return; }
            if (hap) buzz().click();
            if (!videoMode) {                       // Hold in photo mode: switch to video and start recording
                setVideoMode(true);
                if (videoMode) host.recordToggle();
            } else if (!host.recording()) setVideoMode(false);   // Hold the record button when not recording: back to photo (never while recording)
        }
    };

    /** A short message over the live view. */
    void say(String t) {
        banner = t;
        handler.removeCallbacks(clearBanner);
        handler.postDelayed(clearBanner, 2600);
        invalidate();
    }

    /** A short reason for the banner; the full one is in Settings > RAW video capability. */
    private String whyNoVideo() {
        if (videoWhy.isEmpty()) return "CHECKING THIS PHONE, TRY AGAIN";
        String t = videoWhy.toUpperCase(java.util.Locale.US);
        return t.length() > 46 ? t.substring(0, 45) + "\u2026" : t;   // The full reason is in Settings > RAW video capability
    }

    void setVideoMode(boolean on) {
        if (on == videoMode) return;
        if (!on && host.recording()) return;
        if (on && !videoOk) { say(whyNoVideo()); return; }
        videoMode = on;
        closeMenus();
        host.videoMode(on);
        say(on ? "VIDEO MODE" : "PHOTO MODE");
        host.changed();
        invalidate();
    }

    private void drawBanner(Canvas c) {
        if (rec) label(c, String.format(java.util.Locale.US, "\u25CF REC %02d:%02d", recSecs / 60, recSecs % 60), 180, 168, 13, 0xFFFF3B30, true, Paint.Align.CENTER);
        if (banner.isEmpty()) return;
        box(c, 30, 500, 300, 26, 13, 0xCC000000, AMBER);
        label(c, banner, 180, 518, 12, AMBER, true, Paint.Align.CENTER);
    }

    /** The eye: 0 yellow = the Android viewfinder, 1 rainbow = the RAW viewfinder with all tools, 2 white = viewfinder off. */
    int vf = 1, vfLast = 1;
    /** Yellow shows the Android picture, but these need the RAW (rainbow) picture: tools, the ISO/shutter/focus dials, zoom, a crop. */
    boolean rainbowNeeded() { return fc || mono || grayPreview() || assistMode() != 0 || zoom > 1f || cropPreset != 0 || cropZoom.tick() > 0; }
    /** True when the viewfinder should be the RAW (GPU) picture rather than the Android one. */
    boolean showRaw() { return viewfinder() && (vf == 1 || rainbowNeeded()); }
    /** The eye was tapped: yellow, rainbow, white, yellow... White is the old "viewfinder off". */
    private void nextView() {
        vf = vf == 0 ? 1 : vf == 1 ? 2 : 0;
        if (vf != 2) vfLast = vf;
        boolean was = quick[3];
        quick[3] = vf != 2;
        if (quick[3] != was) host.quick(3, quick[3]);   // Only white <-> on opens or closes the camera
        host.setting("vf");
    }
    private Shader rainbow;
    private Shader rainbowShader() {
        if (rainbow == null)
            rainbow = new LinearGradient(-10, 0, 10, 0, new int[]{0xFFFF3B30, 0xFFFFB000, 0xFFFFE600, 0xFF3DFF6E, 0xFF30B0FF, 0xFFB454FF}, null, Shader.TileMode.CLAMP);
        return rainbow;
    }
    private boolean rainbowEye;

    /** 0 none, 1 focus peaking, 2 zebra, 3 false color. */
    int assistMode() {
        if (fc) return 3;
        if (popI == 0 && peak) return 1;
        if ((popI == 1 || popI == 2 || popI == 5) && zebra) return 2;
        return 0;
    }
    int exposureStops() { return ev.tick() - 50; }          // Tenths of a stop


    // ---------- layout ----------

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        s = Math.min(w / W, h / H);
        ox = (w - W * s) / 2;
        oy = (h - H * s) / 2;
        button = new RadialGradient(172, 740, 40, new int[]{0xFFFFFFFF, 0xFFD9DCE2, 0xFF9EA3AC},
                new float[]{0, .55f, 1}, Shader.TileMode.CLAMP);
        host.previewRect(Math.round(ox), Math.round(oy + 145 * s), Math.round(360 * s), Math.round(480 * s));
    }

    // ---------- drawing helpers ----------

    private void stroke(int color, float width) { line.setColor(color); line.setStrokeWidth(width); }

    private void box(Canvas c, float x, float y, float w, float h, float rad, int fillColor, int strokeColor) {
        r.set(x, y, x + w, y + h);
        fill.setShader(null);
        fill.setColor(fillColor);
        c.drawRoundRect(r, rad, rad, fill);
        stroke(strokeColor, 1.5f);
        c.drawRoundRect(r, rad, rad, line);
    }

    private void box(Canvas c, float x, float y, float w, float h, float rad) { box(c, x, y, w, h, rad, Color.BLACK, GREY); }

    private void label(Canvas c, String t, float x, float y, float size, int color, boolean bold, Paint.Align a) {
        text.setTextSize(size);
        text.setColor(color);
        text.setFakeBoldText(bold);
        text.setTextAlign(a);
        c.drawText(t, x, y, text);
    }

    private void poly(Canvas c, boolean close, float... p) {
        path.reset();
        path.moveTo(p[0], p[1]);
        for (int i = 2; i < p.length; i += 2) path.lineTo(p[i], p[i + 1]);
        if (close) path.close();
        c.drawPath(path, line);
    }

    private static int alpha(int color, float a) {
        return ((int) (Math.max(0, Math.min(1, a)) * 255) << 24) | (color & 0xFFFFFF);
    }

    private static float clamp01(float v) { return Math.max(0, Math.min(1, v)); }

    // ---------- icons (centered on 0,0 after translate) ----------

    private void iconFocus(Canvas c, int col) {
        stroke(col, 1.7f);
        poly(c, false, -9, -3, -9, -9, -3, -9);
        poly(c, false, 3, -9, 9, -9, 9, -3);
        poly(c, false, 9, 3, 9, 9, 3, 9);
        poly(c, false, -3, 9, -9, 9, -9, 3);
        fill.setShader(null);
        fill.setColor(col);
        c.drawCircle(0, 0, 2.2f, fill);
    }

    private void iconShutter(Canvas c) {
        stroke(Color.WHITE, 1.7f);
        c.drawCircle(0, 0, 10, line);
        poly(c, false, 0, -9, 3.12f, -1.8f);
        poly(c, false, 7.79f, -4.5f, 3.12f, 1.8f);
        poly(c, false, 7.79f, 4.5f, 0, 3.6f);
        poly(c, false, 0, 9, -3.12f, 1.8f);
        poly(c, false, -7.79f, 4.5f, -3.12f, -1.8f);
        poly(c, false, -7.79f, -4.5f, 0, -3.6f);
    }

    private void iconIso(Canvas c) {
        stroke(Color.WHITE, 1.7f);
        r.set(-12, -8, 12, 8);
        c.drawRoundRect(r, 4, 4, line);
        label(c, "ISO", 0, 3.6f, 9.5f, Color.WHITE, true, Paint.Align.CENTER);
    }

    private void iconEv(Canvas c, int col) {
        stroke(col, 2f);
        r.set(-11, -11, 11, 11);
        c.drawRoundRect(r, 4, 4, line);
        poly(c, false, -11, 11, 11, -11);
        poly(c, false, -7.5f, -6, -2.5f, -6);
        poly(c, false, -5, -8.5f, -5, -3.5f);
        poly(c, false, 2.5f, 6.5f, 7.5f, 6.5f);
    }

    private void bolt(Canvas c, int col, float dx) {
        stroke(col, 1.7f);
        poly(c, true, 4.5f + dx, -10, -2 + dx, 2, 2 + dx, 2, .5f + dx, 10, 8 + dx, -2, 3.5f + dx, -2);
    }

    private void iconQuick(Canvas c, int j, int col, boolean off) {
        stroke(col, 1.6f);
        line.setShader(j == 3 && rainbowEye ? rainbowShader() : null);
        switch (j) {
            case 0:
                r.set(-6, -4.5f, 6, 4.5f); c.drawRoundRect(r, 2, 2, line);
                c.drawCircle(0, 0, 2.4f, line);
                path.reset(); path.moveTo(-10, -3); path.quadTo(-12.5f, 0, -10, 3);
                path.moveTo(10, -3); path.quadTo(12.5f, 0, 10, 3); c.drawPath(path, line);
                break;
            case 1:
                path.reset(); path.moveTo(0, 10);
                path.cubicTo(-5, 4, -7, 1, -7, -3); path.arcTo(-7, -10, 7, 4, 180, 180, false);
                path.cubicTo(7, 1, 5, 4, 0, 10); path.close(); c.drawPath(path, line);
                c.drawCircle(0, -3, 2.4f, line);
                break;
            case 2:
                if (rot == 2) {           // Auto: phone with turning arrows
                    r.set(-3.5f, -6, 3.5f, 6); c.drawRoundRect(r, 1.5f, 1.5f, line);
                    path.reset(); path.addArc(-10, -10, 10, 10, -50, 100); c.drawPath(path, line);
                    path.reset(); path.addArc(-10, -10, 10, 10, 130, 100); c.drawPath(path, line);
                    poly(c, false, 10.7f, 7.4f, 6.4f, 7.7f, 7.5f, 3.6f);
                    poly(c, false, -7.5f, -3.6f, -6.4f, -7.7f, -10.7f, -7.4f);
                } else if (rot == 1) {    // Landscape: wide phone
                    r.set(-8, -4.5f, 8, 4.5f); c.drawRoundRect(r, 2, 2, line);
                    poly(c, false, 5, -1.5f, 5, 1.5f);
                } else {                  // Portrait: tall phone
                    r.set(-4.5f, -8, 4.5f, 8); c.drawRoundRect(r, 2, 2, line);
                    poly(c, false, -1.5f, 5, 1.5f, 5);
                }
                break;
            default:
                path.reset(); path.moveTo(-10, 0); path.quadTo(0, -9, 10, 0); path.quadTo(0, 9, -10, 0); path.close();
                c.drawPath(path, line);
                c.drawCircle(0, 0, 3, line);
        }
        line.setShader(null);
        if (off) { stroke(TEXT, 1.6f); poly(c, false, -8, 8, 8, -8); }
    }

    private void iconMeter(Canvas c, int m, float cx, float cy, float rad, int col) {
        stroke(col, 1.2f);
        fill.setShader(null);
        fill.setColor(col);
        if (m == 0) {
            c.drawCircle(cx, cy, rad, line);
            poly(c, false, cx - rad, cy, cx + rad, cy);
            poly(c, false, cx, cy - rad, cx, cy + rad);
        } else if (m == 1) {
            c.drawCircle(cx, cy, rad, line);
            c.drawCircle(cx, cy, rad / 2.2f, line);
        } else {
            c.drawCircle(cx, cy, rad, line);
            c.drawCircle(cx, cy, rad / 3.2f, fill);
        }
    }

    // ---------- composition guides ----------

    private Path cmpPath(int m, float x, float y, float w, float h) {
        Path p = new Path();
        float X = x + w, Y = y + h;
        if (m == 1 || m == 2) {
            float a = m == 1 ? 1 / 3f : .382f, b = m == 1 ? 2 / 3f : .618f;
            p.moveTo(x + w * a, y); p.lineTo(x + w * a, Y);
            p.moveTo(x + w * b, y); p.lineTo(x + w * b, Y);
            p.moveTo(x, y + h * a); p.lineTo(X, y + h * a);
            p.moveTo(x, y + h * b); p.lineTo(X, y + h * b);
        } else if (m == 3) {
            p.moveTo(x, y); p.lineTo(X, Y); p.moveTo(X, y); p.lineTo(x, Y);
        } else if (m == 4) {
            float cx = x + w / 2, cy = y + h / 2, R = Math.min(w, h) / 4;
            p.moveTo(cx, y); p.lineTo(cx, Y); p.moveTo(x, cy); p.lineTo(X, cy);
            p.addCircle(cx, cy, R, Path.Direction.CW);
        } else if (m == 5) {
            float dx = X - x, dy = y - Y, k = ((x - x) * dx + (y - Y) * dy) / (dx * dx + dy * dy);
            float f1x = x + k * dx, f1y = Y + k * dy;
            k = ((X - x) * dx + (Y - Y) * dy) / (dx * dx + dy * dy);
            float f2x = x + k * dx, f2y = Y + k * dy;
            p.moveTo(x, Y); p.lineTo(X, y);
            p.moveTo(x, y); p.lineTo(f1x, f1y);
            p.moveTo(X, Y); p.lineTo(f2x, f2y);
        } else if (m == 6) {
            double PHI = 1.618034, ex = x + w * .62, ey = y + h * .42, sc = Math.min(w, h) / 2.1 / Math.pow(PHI, 6);
            for (int k = 0; k <= 96; k++) {
                double t = k / 96.0 * 3.4 * Math.PI, rr = sc * Math.pow(PHI, 2 * t / Math.PI), a = t + Math.PI * .9;
                float px = (float) (ex + rr * Math.cos(a)), py = (float) (ey + rr * Math.sin(a));
                if (k == 0) p.moveTo(px, py); else p.lineTo(px, py);
            }
        } else if (m == 7) {
            for (float f : new float[]{.25f, .5f, .75f}) {
                p.moveTo(x + w * f, y); p.lineTo(x + w * f, Y);
                p.moveTo(x, y + h * f); p.lineTo(X, y + h * f);
            }
        }
        return p;
    }

    // ---------- main drawing ----------

    @Override protected void onDraw(Canvas c) {
        float want = heldAngle(), diff = ((want - uiAng + 540) % 360) - 180;
        if (Math.abs(diff) > .5f) { uiAng = (uiAng + diff * .3f + 360) % 360; postInvalidateOnAnimation(); } else uiAng = want;
        c.save();
        c.translate(ox, oy);
        c.scale(s, s);
        drawStatus(c);
        drawTop(c);
        drawLensRow(c);
        drawOverlay(c);
        if (busy && longShot) {      // Long exposure running: cover the viewfinder with a plain black screen
            fill.setShader(null);
            fill.setColor(Color.BLACK);
            r.set(0, 145, 360, 625);
            c.drawRect(r, fill);
            label(c, "Processing...", 180, 385, 16, Color.WHITE, true, Paint.Align.CENTER);
        }
        drawBottom(c);
        if (lensMenu) drawLensMenu(c);
        if (cmpMenu) drawCmpMenu(c);
        if (mtMenu) drawMeterMenu(c);
        if (timerMenu) drawTimerMenu(c);
        if (cropMenu) drawCropMenu(c);
        if (settingsOpen) drawSettings(c);
        c.restore();
    }

    private void drawStatus(Canvas c) {
        // Brightness: sun + slider
        stroke(brightOverride ? AMBER : TEXT, 1.3f);
        c.drawCircle(20, 17, 3.4f, line);
        for (int i = 0; i < 8; i++) {
            double a = i * Math.PI / 4;
            poly(c, false, 20 + (float) Math.cos(a) * 5.8f, 17 + (float) Math.sin(a) * 5.8f, 20 + (float) Math.cos(a) * 7.8f, 17 + (float) Math.sin(a) * 7.8f);
        }
        float bx1 = 38 + bright * 102;
        stroke(GREY, 2.4f);
        poly(c, false, 38, 17, 140, 17);
        stroke(AMBER, 2.4f);
        poly(c, false, 38, 17, bx1, 17);
        fill.setShader(null);
        fill.setColor(AMBER);
        c.drawCircle(bx1, 17, 5.5f, fill);
        // Temperature, ram, storage, battery
        stroke(TEXT, 1.3f);
        // Thermometer: outlined tube and ring bulb, with the mercury stem and dot inside
        path.reset();
        path.moveTo(161.9f, 18.9f); path.lineTo(161.9f, 11f);
        path.quadTo(161.9f, 8.6f, 164f, 8.6f); path.quadTo(166.1f, 8.6f, 166.1f, 11f);
        path.lineTo(166.1f, 18.9f);
        c.drawPath(path, line);
        c.drawCircle(164, 21.4f, 3.1f, line);
        fill.setShader(null); fill.setColor(TEXT);
        r.set(163.3f, 12.8f, 164.7f, 20.5f);
        c.drawRoundRect(r, .7f, .7f, fill);
        c.drawCircle(164, 21.4f, 1.6f, fill);
        label(c, temp, 170, 20.4f, 9.5f, TEXT, true, Paint.Align.LEFT);
        r.set(203.5f, 13.5f, 210.5f, 20.5f);         // memory chip with pins
        c.drawRoundRect(r, 1.2f, 1.2f, line);
        for (float k = 205.3f; k < 209.5f; k += 1.7f) {
            poly(c, false, k, 11.6f, k, 13.5f); poly(c, false, k, 20.5f, k, 22.4f);
            poly(c, false, 201.6f, k - 190f, 203.5f, k - 190f); poly(c, false, 210.5f, k - 190f, 212.4f, k - 190f);
        }
        label(c, ram, 215, 20.4f, 9.5f, TEXT, true, Paint.Align.LEFT);
        // Memory card: rounded outline with the top right corner cut, and three contact pins
        path.reset();
        path.moveTo(244.6f, 10.5f); path.lineTo(250.1f, 10.5f); path.lineTo(253.5f, 13.9f); path.lineTo(253.5f, 21.9f);
        path.quadTo(253.5f, 23.5f, 251.9f, 23.5f); path.lineTo(244.6f, 23.5f);
        path.quadTo(243, 23.5f, 243, 21.9f); path.lineTo(243, 12.1f);
        path.quadTo(243, 10.5f, 244.6f, 10.5f); path.close();
        c.drawPath(path, line);
        fill.setShader(null); fill.setColor(TEXT);
        for (int k = 0; k < 3; k++) { r.set(245.6f + k * 2f, 12.7f, 246.7f + k * 2f, 15.9f); c.drawRoundRect(r, .5f, .5f, fill); }
        label(c, storage, 256.5f, 20.4f, 9.5f, TEXT, true, Paint.Align.LEFT);
        r.set(302, 12, 319, 22);
        c.drawRoundRect(r, 2.6f, 2.6f, line);
        fill.setColor(TEXT);
        r.set(320.2f, 15, 322.2f, 19);
        c.drawRoundRect(r, .8f, .8f, fill);
        fill.setColor(batt <= .1f ? 0xFFFF3B30 : batt <= .2f ? AMBER : GREEN);
        r.set(303.9f, 13.9f, 303.9f + 13.2f * batt, 20.1f);
        c.drawRoundRect(r, 1.3f, 1.3f, fill);
        if (charging) {
            fill.setColor(Color.BLACK);
            path.reset();
            path.moveTo(311.4f, 12.8f); path.lineTo(307.4f, 17.6f); path.lineTo(310.4f, 17.6f);
            path.lineTo(309.6f, 21.2f); path.lineTo(313.8f, 16.2f); path.lineTo(310.8f, 16.2f); path.close();
            c.drawPath(path, fill);
        }
        label(c, Math.round(batt * 100) + "%", 325.5f, 20.4f, 9.5f, TEXT, true, Paint.Align.LEFT);
    }

    private void drawTop(Canvas c) {
        // Settings button
        box(c, 314, 34, 34, 72, 9);
        stroke(TEXT, 2f);
        poly(c, false, 323, 64, 339, 64); poly(c, false, 323, 70, 339, 70); poly(c, false, 323, 76, 339, 76);
        poly(c, false, 328, 62, 328, 66); poly(c, false, 334, 68, 334, 72); poly(c, false, 327, 74, 327, 78);
        // Quick toggles 2x2
        for (int j = 0; j < 4; j++) {
            float x = 12 + (j % 2) * 38, y = 34 + (j / 2) * 38;
            boolean on = j == 2 ? rot != 0 : quick[j];
            boolean dead = j == 0 && !oisOk;   // Stabilisation not available on this phone: greyed out
            box(c, x, y, 34, 34, 9, Color.BLACK, on && !dead ? AMBER : GREY);
            c.save();
            c.translate(x + 17, y + 17);
            c.rotate(-uiAng);
            rainbowEye = j == 3 && quick[3] && vf == 1;
            iconQuick(c, j, dead ? GREY : on ? AMBER : TEXT, (j == 0 || j == 1 || j == 3) && !quick[j]);
            rainbowEye = false;
            c.restore();
        }
        // Flash panel
        box(c, 90, 34, 218, 72, 9);
        stroke(alpha(GREY, .6f), 1);
        poly(c, false, 98, 70, 300, 70);
        c.save();
        c.clipRect(123, 20, 275, 110);
        drawRuler(c, 4);
        drawRuler(c, 3);
        c.restore();
        c.save(); c.translate(110, 52); c.rotate(-uiAng); bolt(c, Color.WHITE, 0);
        stroke(Color.WHITE, 1.7f);
        poly(c, false, -13, -4, -7, -4); poly(c, false, -14, 0, -7, 0); poly(c, false, -13, 4, -7, 4);
        c.restore();
        c.save(); c.translate(110, 87); c.rotate(-uiAng); bolt(c, power.tick() > 0 ? AMBER : Color.WHITE, -2); c.restore();
    }

    private void drawLensRow(Canvas c) {
        box(c, 12, 115.5f, 104, 20, 8);
        label(c, lens, 54, 129.5f, 11.5f, TEXT, true, Paint.Align.CENTER);
        fill.setShader(null);
        fill.setColor(TEXT);
        poly(c, true, 98, 123.5f, 105, 123.5f, 101.5f, 128);
        c.drawPath(path, fill);
        // Timer pill (in video mode: the video settings button)
        if (videoMode) {
            box(c, 120, 115.5f, 48, 20, 8, Color.BLACK, GREY);
            c.save();
            c.translate(144, 125.5f);
            c.rotate(-uiAng);
            stroke(TEXT, 1.6f);
            poly(c, false, -8, -4, 8, -4); poly(c, false, -8, 0, 8, 0); poly(c, false, -8, 4, 8, 4);
            fill.setShader(null);
            fill.setColor(TEXT);
            c.drawCircle(-3, -4, 1.9f, fill); c.drawCircle(4, 0, 1.9f, fill); c.drawCircle(-1, 4, 1.9f, fill);
            c.restore();
        } else {
        boolean tOn = timer > 0;
        box(c, 120, 115.5f, 48, 20, 8, Color.BLACK, tOn ? AMBER : GREY);
        c.save();
        c.translate(tOn ? 134 : 144, 125.5f);
        c.rotate(-uiAng);
        c.scale(.6f, .6f);
        stroke(tOn ? AMBER : TEXT, 2.2f);
        c.drawCircle(0, 1.5f, 8.5f, line);
        poly(c, false, -3, -10, 3, -10); poly(c, false, 0, -10, 0, -7); poly(c, false, 0, 1.5f, 0, -3.5f); poly(c, false, 6, -5, 7.8f, -6.8f);
        c.restore();
        if (tOn) label(c, timer + "s", 154, 129.2f, 10.5f, AMBER, true, Paint.Align.CENTER);
        }
        // Crop pill
        boolean cOn = cropPreset != 0 || cropZoom.tick() > 0;
        box(c, 172, 115.5f, 40, 20, 8, Color.BLACK, cOn ? AMBER : GREY);
        if (cOn) label(c, cropText(), 192, 129.2f, 9.5f, AMBER, true, Paint.Align.CENTER);
        else {
            c.save();
            c.translate(192, 125.5f);
            c.rotate(-uiAng);
            stroke(TEXT, 1.6f);
            poly(c, false, -4, -7, -4, 3, 6, 3);
            poly(c, false, -7, -3, 3, -3, 3, 7);
            c.restore();
        }
        // Composition pill
        boolean on = cmp > 0;
        box(c, 216, 115.5f, 40, 20, 8, Color.BLACK, on ? AMBER : GREY);
        stroke(on ? AMBER : TEXT, 1.2f);
        r.set(224, 120, 248, 131);
        c.drawRoundRect(r, 2, 2, line);
        if (on) { stroke(on ? AMBER : TEXT, 1); c.drawPath(cmpPath(cmp, 224, 120, 24, 11), line); }
        else poly(c, false, 226, 129, 246, 122);
        // False color pill
        box(c, 262, 115.5f, 40, 20, 8, Color.BLACK, fc ? AMBER : GREY);
        int[] cols = {0xFF7A2FD0, 0xFF2D7DFF, 0xFF2FD05A, 0xFFFFD60A, 0xFFFF3B30};
        c.save();
        r.set(270, 121.5f, 294, 129.5f);
        path.reset();
        path.addRoundRect(r, 3, 3, Path.Direction.CW);
        c.clipPath(path);
        for (int i = 0; i < 5; i++) {
            fill.setColor(alpha(cols[i], fc ? 1 : .6f));
            c.drawRect(270 + i * 4.8f, 121.5f, 270 + i * 4.8f + 4.8f, 129.5f, fill);
        }
        c.restore();
        // Metering pill
        boolean off = fullManual();
        int mc = off ? 0xFF5F636B : fc ? TEXT : AMBER;
        mc = off ? 0xFF5F636B : AMBER;
        box(c, 308, 115.5f, 40, 20, 8, Color.BLACK, off ? 0xFF4A4E55 : AMBER);
        c.save(); c.rotate(-uiAng, 328, 125.5f);
        iconMeter(c, mtM, 328, 125.5f, 6.5f, mc);
        c.restore();
    }

    private void drawOverlay(Canvas c) {
        if (!quick[3]) label(c, "VIEWFINDER OFF", 180, 389, 12, GREY, true, Paint.Align.CENTER);
        drawShutter(c);
        drawBanner(c);
        if (assist != null && assistMode() != 0 && android.os.SystemClock.uptimeMillis() - assistAt < 2000) {
            r.set(0, 145, 360, 625);
            c.drawBitmap(assist, null, r, bmp);
            if (fc) drawFcLegend(c);
        } else if (fc && quick[3]) drawFcLegend(c);
        if (cmp > 0) {
            stroke(0x4DFFFFFF, 1);
            float k = (float) Math.abs(Math.sin(Math.toRadians(uiAng)));   // 0 portrait .. 1 sideways
            android.graphics.RectF f = frameRect();   // Turned sideways, the grid's width runs along the frame's height
            float gw = f.width() + (f.height() - f.width()) * k, gh = f.height() + (f.width() - f.height()) * k;
            c.save();
            c.rotate(-uiAng, 180, 385);
            c.drawPath(cmpPath(cmp, 180 - gw / 2, 385 - gh / 2, gw, gh), line);
            c.restore();
        }
        if (level) {
            float cy = 385;
            // Roll measured from the nearest upright / sideways position, so it also reads right with the phone turned
            float rel = rot == 0 ? tilt : tilt - 90f * Math.round(tilt / 90f);
            boolean flat = Math.abs(rel) < 1;
            float k = (float) Math.abs(Math.sin(Math.toRadians(uiAng)));
            float half = 168 + 52 * k, edge = 152 + 60 * k;
            c.save();
            c.rotate(-uiAng, 180, cy);
            // Fixed reference: a straight line on the grid's middle line, with end ticks
            stroke(0x80FFFFFF, 1.2f);
            poly(c, false, 180 - half, cy, 180 + half, cy);
            stroke(0xFFAEB2BA, 1.4f);
            poly(c, false, 180 - half, cy - 8, 180 - half, cy + 8); poly(c, false, 180 + half, cy - 8, 180 + half, cy + 8);
            // Roll: this line tilts with the phone and snaps onto the reference when level
            c.save();
            c.rotate(rel, 180, cy);
            stroke(flat ? GREEN : AMBER, 2.2f);
            poly(c, false, 70, cy, 290, cy);
            c.restore();
            label(c, String.format(java.util.Locale.US, "%+.0f\u00B0", flat ? 0f : rel), 180, cy - 12, 10, flat ? GREEN : AMBER, true, Paint.Align.CENTER);
            // Pitch: scale at the right, marker moves when the phone tips forward or back
            boolean pflat = Math.abs(pitch) < 1.5f;
            float px = 180 + edge, py = cy - Math.max(-30f, Math.min(30f, pitch)) / 30f * 60f;
            stroke(0x80FFFFFF, 1.2f);
            poly(c, false, px, cy - 60, px, cy + 60);
            for (int q = -2; q <= 2; q++) poly(c, false, px - 4, cy + q * 30, px + 4, cy + q * 30);
            stroke(0xFFFFFFFF, 1.6f);
            poly(c, false, px - 8, cy, px + 8, cy);
            fill.setShader(null);
            fill.setColor(pflat ? GREEN : AMBER);
            c.drawCircle(px, py, 5, fill);
            label(c, String.format(java.util.Locale.US, "%+.0f\u00B0", pflat ? 0f : pitch), px - 12, py + 4, 10, pflat ? GREEN : AMBER, true, Paint.Align.RIGHT);
            c.restore();
        }
        if (zoom > 1f) {
            c.save(); c.rotate(-uiAng, 318, 165);
            box(c, 284, 152, 68, 26, 13, 0xB80B0C0E, AMBER);
            label(c, String.format(java.util.Locale.US, "%.1fx", zoom), 318, 170, 12, AMBER, true, Paint.Align.CENTER);
            c.restore();
        }
        if (auto[0] && focus.enabled && afTouch) {
            float x = wbArmed ? prevAfX : afX, y = wbArmed ? prevAfY : afY;
            c.save(); c.rotate(-uiAng, x, y);
            stroke(afLocked ? GREEN : AMBER, 2);
            poly(c, false, x - 32, y - 20, x - 32, y - 32, x - 20, y - 32);
            poly(c, false, x + 20, y - 32, x + 32, y - 32, x + 32, y - 20);
            poly(c, false, x + 32, y + 20, x + 32, y + 32, x + 20, y + 32);
            poly(c, false, x - 20, y + 32, x - 32, y + 32, x - 32, y + 20);
            c.restore();
        }
        if (wbMark != null) {
            int color = "WB".equals(wbMark) ? GREEN : 0xFFFF3B30;
            c.save(); c.rotate(-uiAng, wbX, wbY);
            stroke(color, 2);
            c.drawCircle(wbX, wbY, 14, line);
            label(c, wbMark, wbX, wbY - 22, 10, color, true, Paint.Align.CENTER);
            c.restore();
        }
    }

    private void drawFcLegend(Canvas c) {
        float x0 = 100, y0 = 596, w = 160;
        fill.setShader(null);
        fill.setColor(0xB8000000);
        r.set(x0 - 8, y0 - 6, x0 + w + 8, y0 + 20);
        c.drawRoundRect(r, 7, 7, fill);
        int[] col = {0xFF7A2FD0, 0xFF2D7DFF, 0xFF808080, 0xFF2FD05A, 0xFFF5A3C0, 0xFF808080, 0xFFFFD60A, 0xFFFF3B30};
        for (int i = 0; i < col.length; i++) {
            fill.setColor(col[i]);
            c.drawRect(x0 + i * w / col.length, y0, x0 + (i + 1) * w / col.length + .4f, y0 + 8, fill);
        }
        label(c, "0", x0, y0 + 17, 7, TEXT, false, Paint.Align.LEFT);
        label(c, "50", x0 + w / 2, y0 + 17, 7, TEXT, false, Paint.Align.CENTER);
        label(c, "100 %", x0 + w, y0 + 17, 7, TEXT, false, Paint.Align.RIGHT);
    }

    // ---------- rulers ----------

    private void drawRuler(Canvas c, int i) {
        Ruler d = dials[i];
        boolean isEv = i == 5;
        if (isEv && fullManual()) { drawMeter(c); return; }
        float top = TOP[i], cx = CX[i], p = d.pos;
        int T = d.snap(p);
        float ty = isEv ? 13 : 20, la = isEv ? 11 : 15, lb = isEv ? 8 : 10, lc = isEv ? 5 : 6;
        float ly = isEv ? 10 : 15, fs = isEv ? 10 : 12, cy0 = isEv ? 12 : 18, ch = isEv ? 12 : 17;
        float dim = (i == 0 && !focus.enabled) || (i == 3 && !power.enabled) || (i == 4 && !speed.enabled) ? .4f : 1;
        final float TP = d.tp > 0 ? d.tp : CameraUi.TP;
        int lo = (int) Math.floor(p - 125 / TP), hi = (int) Math.ceil(p + 125 / TP);
        for (int t = lo; t <= hi; t++) {
            if (!d.ok(t)) continue;
            float ad = Math.abs(t - p) * TP, x = cx + (t - p) * TP;
            float o = clamp01((135 - ad) / 45) * dim;
            if (o <= 0) continue;
            if (d.major(t)) {
                stroke(alpha(Color.WHITE, o), 1.8f);
                poly(c, false, x, top + ty, x, top + ty + la);
                float lo2 = clamp01((ad - 40) / 22) * clamp01((96 - ad) / 20);
                if (lo2 > 0) label(c, d.label(t), x, top + ly, fs, alpha(0xFFF0F2F5, o * lo2), false, Paint.Align.CENTER);
            } else if (d.medium(t)) {
                stroke(alpha(0xFFD3D7DE, o), 1.3f);
                poly(c, false, x, top + ty, x, top + ty + lb);
            } else {
                stroke(alpha(0xFFA9AEB8, o), 1f);
                poly(c, false, x, top + ty, x, top + ty + lc);
            }
        }
        String cur = i == 5 ? ev.label(T) : d.valueText(T);
        label(c, cur, cx, top + ly, fs, alpha(AMBER, dim), true, Paint.Align.CENTER);
        stroke(alpha(AMBER, dim), 3);
        poly(c, false, cx, top + cy0, cx, top + cy0 + ch);
    }

    /** Both shutter and ISO manual: the EV strip is a read-only meter. */
    private void drawMeter(Canvas c) {
        float top = TOP[5], e = meterEv, cc = Math.max(-5, Math.min(5, e)), K = 60;
        for (int k = -50; k <= 50; k++) {
            float x = 180 + (k / 10f - cc) * K, ad = Math.abs(x - 180), o = clamp01((135 - ad) / 45);
            if (o <= 0) continue;
            boolean z = k == 0;
            if (k % 10 == 0) {
                stroke(alpha(z ? GREEN : Color.WHITE, o), z ? 2.4f : 1.8f);
                poly(c, false, x, top + 13, x, top + 24);
                float lo = clamp01((ad - 40) / 22) * clamp01((96 - ad) / 20);
                if (lo > 0) label(c, Ruler.Ev.text(k / 10.0), x, top + 10, 10, alpha(z ? GREEN : 0xFFF0F2F5, o * lo), false, Paint.Align.CENTER);
            } else if (k % 5 == 0) {
                stroke(alpha(0xFFD3D7DE, o), 1.3f);
                poly(c, false, x, top + 13, x, top + 21);
            } else {
                stroke(alpha(0xFFA9AEB8, o), 1f);
                poly(c, false, x, top + 13, x, top + 18);
            }
        }
        label(c, Ruler.Ev.text(e), 180, top + 10, 10, AMBER, true, Paint.Align.CENTER);
        stroke(AMBER, 3);
        poly(c, false, 180, top + 12, 180, top + 24);
    }

    // ---------- bottom panel ----------

    private void drawBottom(Canvas c) {
        box(c, 12, 634, 296, 25, 8);
        c.save();
        c.clipRect(62, 626, 298, 668);
        drawRuler(c, 5);
        c.restore();
        c.save();
        c.translate(30, 646.5f);
        c.rotate(-uiAng);
        c.scale(.8f, .8f);
        iconEv(c, ev.tick() != 50 && (auto[1] || auto[2]) ? AMBER : Color.WHITE);
        c.restore();
        int n = (auto[1] ? 1 : 0) + (auto[2] ? 1 : 0);
        String st = n == 2 ? (aeLock ? "AE-L" : "AE") : n == 1 ? "P" : "M";
        box(c, 314, 634, 34, 25, 8, n > 0 ? AMBER : Color.BLACK, n > 0 ? AMBER : GREY);
        c.save(); c.rotate(-uiAng, 331, 646.5f);
        label(c, st, 331, 651.6f, st.length() > 2 ? 10.5f : 13, n > 0 ? Color.BLACK : TEXT, true, Paint.Align.CENTER);
        c.restore();
        drawControls(c);
    }

    private void drawControls(Canvas c) {
        int[] idx = {1, 2, 0};
        for (int k : idx) {
            float top = TOP[k];
            box(c, 12, top, 296, 38, 9);
            c.save();
            c.clipRect(62, top - 10, 298, top + 40);
            drawRuler(c, k);
            c.restore();
            c.save();
            c.translate(32, top + 19);
            c.rotate(-uiAng);
            if (k == 0) iconFocus(c, Color.WHITE); else if (k == 1) iconShutter(c); else iconIso(c);
            c.restore();
            drawAmBadge(c, 45, top + 29, auto[k], 7.2f, 9);
        }
        drawRgb(c);
        drawKeypad(c);
    }

    private void drawAmBadge(Canvas c, float cx, float cy, boolean a, float rad, float fs) {
        fill.setShader(null);
        fill.setColor(a ? AMBER : Color.BLACK);
        c.drawCircle(cx, cy, rad, fill);
        stroke(a ? Color.BLACK : TEXT, a ? 1.5f : 1.2f);
        c.drawCircle(cx, cy, rad, line);
        c.save(); c.rotate(-uiAng, cx, cy);
        label(c, a ? "A" : "M", cx, cy + fs / 2.9f, fs, a ? Color.BLACK : TEXT, true, Paint.Align.CENTER);
        c.restore();
    }

    private float gx(int i, float v) { return X0 + (v - LO) * PX; }

    private void drawRgb(Canvas c) {
        if (!rgbOpen) {
            box(c, 314, 664, 34, 124, 9);
            for (int i = 0; i < 3; i++) {
                c.save(); c.rotate(-uiAng, 331, 704 + i * 22);
                label(c, RGBL[i], 331, 709 + i * 22, 14, alpha(RGBC[i], rgbAuto ? .65f : 1), false, Paint.Align.CENTER);
                c.restore();
            }
            return;
        }
        c.save();
        box(c, 12, 664, 336, 124, 9);
        label(c, "RGB BALANCE", 28, 683, 9.5f, 0xFFF0F2F5, true, Paint.Align.LEFT);
        box(c, 116, 669, 90, 19, 9.5f, rgbAuto ? AMBER : Color.BLACK, rgbAuto ? AMBER : GREY);
        label(c, rgbAuto ? "AUTO" : "MANUAL", 161, 682.5f, 9, rgbAuto ? Color.BLACK : TEXT, true, Paint.Align.CENTER);
        box(c, 216, 669, 24, 19, 7, mono ? AMBER : Color.BLACK, mono ? AMBER : GREY);
        if (mono) {
            stroke(Color.BLACK, 1.5f);
            c.drawCircle(228, 678.5f, 5, line);
            fill.setColor(Color.BLACK);
            path.reset(); path.addArc(223, 673.5f, 233, 683.5f, 90, 180); path.close(); c.drawPath(path, fill);
        } else {
            stroke(RGBC[0], 1.3f); c.drawCircle(225.5f, 676.8f, 3.4f, line);
            stroke(RGBC[1], 1.3f); c.drawCircle(230.5f, 676.8f, 3.4f, line);
            stroke(RGBC[2], 1.3f); c.drawCircle(228, 681.5f, 3.4f, line);
        }
        label(c, "RESET", 296, 683, 10, !rgbAuto || wLv >= 0 || bLv >= 0 ? AMBER : 0xFF6B7078, true, Paint.Align.RIGHT);   // Dim when there is nothing to reset
        stroke(Color.WHITE, 1.7f);
        poly(c, false, 327, 677, 335, 685); poly(c, false, 335, 677, 327, 685);
        c.restore();
        float k = rgbAuto ? .4f : 1;
        for (int i = 0; i < 3; i++) {
            float y = rowY(i), v = gains[i];
            float x = rowX(i, v), x0 = rowX(i, DEFAULT[i]);
            c.save(); c.rotate(-uiAng, 30, y);
            label(c, RGBL[i], 30, y + 4, 12, alpha(RGBC[i], k), true, Paint.Align.CENTER);
            c.restore();
            stroke(alpha(RGBC[i], .55f * k), 4);
            poly(c, false, 52, y, 282, y);
            stroke(alpha(0xFFB4B9C2, k), 1.2f);
            poly(c, false, x0, y - 6, x0, y + 6);
            stroke(alpha(RGBC[i], k), 4);
            poly(c, false, x0, y, x, y);
            fill.setShader(null);
            fill.setColor(alpha(RGBC[i], k));
            c.drawCircle(x, y, 8, fill);
            stroke(alpha(0xFF101113, k), 2);
            c.drawCircle(x, y, 8, line);
            label(c, String.format(java.util.Locale.US, "%.2f", v), 336, y + 4, 12, alpha(0xFFE8E8E8, k), false, Paint.Align.RIGHT);
        }
        // White level and black level in one row: tap a box, type a raw number on the keypad; blank = Auto
        float yy = rowY(3);
        for (int i = 1; i <= 2; i++) {
            float bx = LV_X[i - 1];
            int v = i == 1 ? wLv : bLv;
            boolean ed = levelEdit == i;
            c.save(); c.rotate(-uiAng, bx - 13, yy);
            label(c, i == 1 ? "W" : "K", bx - 13, yy + 4, 12, i == 1 ? 0xFFF2F2F2 : 0xFF9AA0AA, true, Paint.Align.CENTER);
            c.restore();
            boolean set = v >= 0 || (ed && !levelText.isEmpty());
            box(c, bx, yy - 11, LV_W, 22, 11, set ? 0x33FFB000 : Color.BLACK, ed || set ? AMBER : GREY);
            String t = ed ? levelText + "|" : v >= 0 ? String.valueOf(v) : "AUTO";
            label(c, t, bx + LV_W / 2, yy + 4, 12, ed || v >= 0 ? AMBER : 0xFFC9CED6, true, Paint.Align.CENTER);
        }
    }

    // ---- Keypad for typing the white / black level (drawn in the viewfinder, so nothing floats over the boxes) ----
    private static final String[] KEYS = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "DEL", "0", "OK"};
    private float keyX(int k) { return 54 + (k % 3) * 86; }
    private float keyY(int k) { return 332 + (k / 3) * 50; }   // Below the typed-number display

    private void drawKeypad(Canvas c) {
        if (levelEdit == 0) return;
        box(c, 40, 262, 280, 284, 14, 0xE60B0C0E, GREY);
        label(c, levelEdit == 1 ? "WHITE LEVEL" : levelEdit == 2 ? "BLACK LEVEL" : levelEdit == 3 ? "RATIO WIDTH" : "RATIO HEIGHT", 180, 284, 11, AMBER, true, Paint.Align.CENTER);
        // What is typed so far, big enough to read: empty means Auto
        box(c, 54, 292, 252, 32, 10, Color.BLACK, AMBER);
        c.save(); c.rotate(-uiAng, 180, 313);
        if (levelText.isEmpty()) label(c, levelEdit >= 3 ? "-" : "AUTO", 180, 315, 20, 0xFF6B7078, true, Paint.Align.CENTER);
        else label(c, levelText + "|", 180, 315, 20, AMBER, true, Paint.Align.CENTER);
        c.restore();
        for (int k = 0; k < 12; k++) {
            box(c, keyX(k), keyY(k), 80, 44, 10, k == 11 ? AMBER : 0xFF1A1C20, k == 11 ? AMBER : GREY);
            if (k == 9) { stroke(TEXT, 2); poly(c, false, keyX(k) + 28, keyY(k) + 22, keyX(k) + 40, keyY(k) + 12, keyX(k) + 54, keyY(k) + 12, keyX(k) + 54, keyY(k) + 32, keyX(k) + 40, keyY(k) + 32, keyX(k) + 28, keyY(k) + 22); }
            else label(c, KEYS[k], keyX(k) + 40, keyY(k) + 29, 16, k == 11 ? Color.BLACK : TEXT, true, Paint.Align.CENTER);
        }
    }

    private void startLevelEdit(int which) {
        levelEdit = which;
        int v = which == 1 ? wLv : which == 2 ? bLv : which == 3 ? (cropW > 0 ? cropW : -1) : (cropH > 0 ? cropH : -1);
        levelText = v >= 0 ? String.valueOf(v) : "";
        invalidate();
    }

    private void endLevelEdit() {
        int v = -1;
        try { if (!levelText.isEmpty()) v = Integer.parseInt(levelText); } catch (NumberFormatException ignored) { }
        int which = levelEdit;
        levelEdit = 0;
        if (which >= 3) {   // The custom crop ratio: a whole number from 1 up
            if (v > 0) {
                if (which == 3) cropW = Math.min(v, 999); else cropH = Math.min(v, 999);
                if (cropW > 0 && cropH > 0) cropPreset = CROPR.length;   // The custom ratio applies once both numbers are typed
                host.setting("crop");
            }
            invalidate();
            return;
        }
        setLevel(which == 1, v);
    }

    private void tapKeypad(float x, float y) {
        for (int k = 0; k < 12; k++) {
            if (!in(x, y, keyX(k), keyY(k), 80, 44)) continue;
            if (k == 11) endLevelEdit();
            else if (k == 9) { if (!levelText.isEmpty()) levelText = levelText.substring(0, levelText.length() - 1); invalidate(); }
            else if (levelText.length() < (levelEdit >= 3 ? 3 : 5)) { levelText += KEYS[k]; invalidate(); }
            return;
        }
        if (!in(x, y, 40, 262, 280, 284)) endLevelEdit();   // Tapping outside keeps what was typed
    }

    // Rows of the open RGB panel: R, G, B sliders, then the white level and black level fields
    private float rowY(int i) { return 703 + i * 22; }

    // White / black level boxes: each has its letter just left of it. The pair spans the panel's content width (28 to 336, the same
    // edges as the R/G/B names and values) with a gap in the middle, so a letter never sits under the neighbouring box.
    private static final float[] LV_X = {48, 208};
    private static final float LV_W = 128;
    private float rowX(int i, float v) { return X0 + (v - LO) / (HI - LO) * 230f; }
    private float rowAt(int i, float x) { return LO + (x - X0) / 230f * (HI - LO); }
    private void setRow(int i, float v) { gains[i] = Math.max(LO, Math.min(HI, Math.round(v * 100) / 100f)); }
    private float rowVal(int i) { return gains[i]; }
    private float rowDef(int i) { return DEFAULT[i]; }
    private float rowSpan() { return HI - LO; }

    void setLevel(boolean white, int v) { if (white) wLv = v; else bLv = v; host.changed(); invalidate(); }

    private void drawShutter(Canvas c) {
        float rad = pressed ? 25.2f : 28;
        fill.setShader(new RadialGradient(180, 588, 36, new int[]{0x4D000000, 0x4D000000, 0x00000000}, new float[]{0, .78f, 1}, Shader.TileMode.CLAMP));
        c.drawCircle(180, 588, 36, fill);
        fill.setShader(null);
        fill.setColor(0x1AFFFFFF);
        c.drawCircle(180, 588, rad, fill);
        if (videoMode) {   // Record button: a red ring and dot
            stroke(0xFFFF3B30, 2f);
            c.drawCircle(180, 588, rad, line);
            fill.setColor(0xFFFF3B30);
            if (rec) c.drawRoundRect(167, 575, 193, 601, 5, 5, fill);   // Stop square
            else c.drawCircle(180, 588, pressed ? 11f : 13f, fill);
        } else if (countdown.isEmpty()) {
            fill.setColor(0x80FFFFFF);
            c.drawCircle(180, 588, 3.5f, fill);
        } else label(c, countdown, 180, 597, 24, Color.BLACK, true, Paint.Align.CENTER);
    }

    // ---------- menus ----------

    private void drawCmpMenu(Canvas c) {
        int n = CMPN.length;
        box(c, 62, 141, 200, n * 30 + 12, 12, 0xE60B0C0E, GREY);
        for (int i = 0; i < n; i++) {
            float y = 147 + i * 30;
            boolean sel = cmp == i;
            if (sel) { fill.setColor(alpha(AMBER, .18f)); r.set(68, y, 256, y + 28); c.drawRoundRect(r, 8, 8, fill); }
            label(c, CMPN[i], 82, y + 18.5f, 12, sel ? AMBER : TEXT, true, Paint.Align.LEFT);
            stroke(sel ? AMBER : GREY, 1);
            r.set(218, y + 8.5f, 242, y + 19.5f);
            c.drawRoundRect(r, 2, 2, line);
            if (i > 0) { stroke(sel ? AMBER : 0xFFC9CED6, .9f); c.drawPath(cmpPath(i, 218, y + 8.5f, 24, 11), line); }
            else poly(c, false, 220, y + 17.5f, 240, y + 10.5f);
        }
    }

    private void drawLensMenu(Canvas c) {
        int n = lensNames.length;
        box(c, 12, 141, 190, n * 30 + 12, 12, 0xE60B0C0E, GREY);
        for (int i = 0; i < n; i++) {
            float y = 147 + i * 30;
            boolean sel = lensSel == i;
            if (sel) { fill.setColor(alpha(AMBER, .18f)); r.set(18, y, 196, y + 28); c.drawRoundRect(r, 8, 8, fill); }
            label(c, lensNames[i], 32, y + 18.5f, 12, sel ? AMBER : TEXT, true, Paint.Align.LEFT);
            label(c, lensKinds[i], 188, y + 18, 9, sel ? AMBER : 0xFF8A8F99, true, Paint.Align.RIGHT);
        }
    }

    private void drawMeterMenu(Canvas c) {
        int n = MTN.length;
        box(c, 148, 141, 200, n * 30 + 12, 12, 0xE60B0C0E, GREY);
        for (int i = 0; i < n; i++) {
            float y = 147 + i * 30;
            boolean sel = mtM == i;
            if (sel) { fill.setColor(alpha(AMBER, .18f)); r.set(154, y, 342, y + 28); c.drawRoundRect(r, 8, 8, fill); }
            label(c, MTN[i], 168, y + 18.5f, 12, sel ? AMBER : TEXT, true, Paint.Align.LEFT);
            iconMeter(c, i, 320, y + 14, 6, sel ? AMBER : 0xFFC9CED6);
        }
    }

    private float timerX(int v) { return 160 + (v - 1) / 19f * 116; }

    // ---------- crop ----------

    private static final float CM_X = 12, CM_Y = 146, CM_W = 336, CM_H = 196;

    private float chipX(int i) { return 24 + (i - 1) * 45.2f; }   // Presets 1.. ; "no crop" has no chip of its own

    /** The chip with the sensor's own shape stands for the full frame. */
    private boolean isNative(int i) { return CROPN[i].equals(nativeText()); }

    private void drawCropMenu(Canvas c) {
        box(c, CM_X, CM_Y, CM_W, CM_H, 14, 0xF5111111, GREY);
        label(c, "CROP", 26, 168, 14, TEXT, true, Paint.Align.LEFT);
        boolean any = cropPreset != 0 || cropZoom.tick() > 0;
        label(c, "RESET", 334, 168, 11, any ? AMBER : 0xFF6B7078, true, Paint.Align.RIGHT);
        for (int i = 1; i < CROPR.length; i++) {
            boolean sel = cropPreset == i || (cropPreset == 0 && isNative(i));
            box(c, chipX(i), 178, 41, 26, 8, sel ? AMBER : Color.BLACK, sel ? AMBER : GREY);
            label(c, CROPN[i], chipX(i) + 20.5f, 195.5f, 10f, sel ? Color.BLACK : TEXT, true, Paint.Align.CENTER);
        }
        boolean custom = cropPreset == CROPR.length;
        label(c, "CUSTOM  W : H", 26, 228, 11, TEXT, true, Paint.Align.LEFT);
        box(c, 150, 211, 58, 26, 8, Color.BLACK, custom ? AMBER : GREY);
        label(c, cropW > 0 ? String.valueOf(cropW) : "", 179, 228.5f, 12, custom ? AMBER : TEXT, true, Paint.Align.CENTER);
        label(c, ":", 222, 227.5f, 14, TEXT, true, Paint.Align.CENTER);
        box(c, 236, 211, 58, 26, 8, Color.BLACK, custom ? AMBER : GREY);
        label(c, cropH > 0 ? String.valueOf(cropH) : "", 265, 228.5f, 12, custom ? AMBER : TEXT, true, Paint.Align.CENTER);
        label(c, "ZOOM", 26, 272, 10, 0xFF9AA0AA, true, Paint.Align.LEFT);
        drawCropRuler(c, 246);
        if (srcW > 0) {
            int[] w = cropWindow(srcW, srcH);
            String res = w == null ? srcW + " x " + srcH : w[2] + " x " + w[3] + " px";
            label(c, res, 180, 308, 12, AMBER, true, Paint.Align.CENTER);
        }
    }

    /** The zoom dial of the crop menu, drawn like the other rulers. */
    private void drawCropRuler(Canvas c, float top) {
        Ruler d = cropZoom;
        float p = d.pos, cx = 180, tpx = d.tp;
        int lo = (int) Math.floor(p - 125 / tpx), hi = (int) Math.ceil(p + 125 / tpx);
        for (int t = lo; t <= hi; t++) {
            if (!d.ok(t)) continue;
            float ad = Math.abs(t - p) * tpx, x = cx + (t - p) * tpx;
            float o = clamp01((135 - ad) / 45);
            if (o <= 0) continue;
            if (d.major(t)) {
                stroke(alpha(Color.WHITE, o), 1.8f);
                poly(c, false, x, top + 20, x, top + 37);
                float lo2 = clamp01((ad - 40) / 22) * clamp01((96 - ad) / 20);
                if (lo2 > 0) label(c, d.label(t), x, top + 15, 12, alpha(0xFFF0F2F5, o * lo2), false, Paint.Align.CENTER);
            } else if (d.medium(t)) {
                stroke(alpha(0xFFD3D7DE, o), 1.3f);
                poly(c, false, x, top + 20, x, top + 30);
            } else {
                stroke(alpha(0xFFA9AEB8, o), 1f);
                poly(c, false, x, top + 20, x, top + 26);
            }
        }
        label(c, d.valueText(d.snap(p)), cx, top + 15, 12, AMBER, true, Paint.Align.CENTER);
        stroke(AMBER, 3);
        poly(c, false, cx, top + 18, cx, top + 35);
    }

    /** Where the picture sits in the live view (design units): the saved frame, enlarged to fit the 360 x 480 area. */
    android.graphics.RectF frameRect() {
        float w = 360, h = 480;
        if (srcW > 0 && srcH > 0) {
            int[] cut = cropWindow(srcW, srcH);
            // The view shows the frame upright: the sensor's long side runs along the screen's tall side
            float aspect = cut == null ? (float) srcH / srcW : (float) cut[3] / cut[2];
            if (aspect > w / h) h = w / aspect; else w = h * aspect;
        }
        return new android.graphics.RectF(180 - w / 2, 385 - h / 2, 180 + w / 2, 385 + h / 2);
    }

    private void tapCrop(float x, float y) {
        if (!in(x, y, CM_X, CM_Y, CM_W, CM_H)) { cropMenu = false; invalidate(); return; }
        if (in(x, y, 270, 150, 78, 26)) { cropPreset = 0; cropW = 0; cropH = 0; cropZoom.pos = 0; host.setting("crop"); invalidate(); return; }
        for (int i = 1; i < CROPR.length; i++) {
            if (in(x, y, chipX(i), 178, 41, 26)) { cropPreset = isNative(i) ? 0 : i; cropW = 0; cropH = 0; host.setting("crop"); invalidate(); return; }
        }
        if (in(x, y, 150, 211, 58, 26)) { startLevelEdit(3); return; }
        if (in(x, y, 236, 211, 58, 26)) { startLevelEdit(4); return; }
    }

    private void endCropDial(float x, boolean real) {
        boolean tap = maxX < 4;
        float target;
        if (!real) target = cropZoom.snap(cropZoom.pos);
        else if (tap) target = cropZoom.step(cropZoom.snap(cropZoom.pos), x > 180 ? 1 : -1);
        else target = cropZoom.snap(cropZoom.pos + Math.max(-60, Math.min(60, cdV * 200)));
        final float from = cropZoom.pos;
        android.animation.ValueAnimator a = android.animation.ValueAnimator.ofFloat(from, target);
        a.setDuration(200 + Math.min(500, (long) (Math.abs(target - from) * 6)));
        a.setInterpolator(new android.view.animation.DecelerateInterpolator());
        a.addUpdateListener(v -> { cropZoom.pos = (Float) v.getAnimatedValue(); feel(cropZoom); host.changed(); invalidate(); });
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator an) {
                cropZoom.pos = cropZoom.snap(cropZoom.pos);
                host.setting("crop");
                invalidate();
            }
        });
        a.start();
    }

    private void drawTimerMenu(Canvas c) {
        float Y = 186;
        boolean on = timer > 0;
        int tv = on ? timer : 1;
        box(c, 12, 146, 336, 80, 14, 0xF5111111, GREY);
        label(c, "Timer", 26, Y + 6, 16, TEXT, false, Paint.Align.LEFT);
        box(c, 96, Y - 17, 50, 34, 8, !on ? Color.WHITE : Color.BLACK, GREY);
        label(c, "OFF", 121, Y + 5, 13, !on ? Color.BLACK : TEXT, true, Paint.Align.CENTER);
        float x = timerX(tv);
        stroke(GREY, 3);
        poly(c, false, 160, Y + 8, 276, Y + 8);
        if (on) { stroke(Color.WHITE, 3); poly(c, false, 160, Y + 8, x, Y + 8); }
        fill.setColor(on ? Color.WHITE : GREY);
        path.reset();
        path.moveTo(x - 8, Y - 10); path.lineTo(x + 8, Y - 10); path.lineTo(x, Y + 2); path.close();
        c.drawPath(path, fill);
        box(c, 290, Y - 17, 50, 34, 8, on ? Color.WHITE : Color.BLACK, GREY);
        label(c, on ? tv + "S" : "ON", 315, Y + 5, 13, on ? Color.BLACK : TEXT, true, Paint.Align.CENTER);
    }

    private static final String[][] ROWS = {
            {"a", "savein", "Save in"}, {"p", "prefix", "Name prefix"}, {"f", "format", "Name format"},
            {"t", "level", "Level indicator"}, {"t", "peak", "Focus peaking"}, {"t", "zebra", "Zebra stripes"},
            {"t", "snd", "Shutter sound"}, {"t", "hap", "Dial haptics"},
            {"t", "dng", "Save DNG file"}, {"t", "png", "Save processed PNG"},
            {"r", "rawcap", "RAW video capability"}};
    private static final int ROW = 40;   // Height of a settings row

    private static final String[] FORMATS = {"DATE+MS", "DATE", "DASHES", "NUMBER"};

    private static float rowHeight(String[] row) {
        switch (row[0]) { case "h": return 26; case "a": return 52; case "f": return 92; default: return ROW; }
    }

    /** How far the page can scroll: the buffer slider is its last row. */
    private float maxScroll() { return Math.max(0, bufferY() + 64 - 724); }

    /** Cuts text that would not fit, keeping its end (the part that tells folders apart). */
    private String fit(String t, float size, float width) {
        text.setTextSize(size);
        if (text.measureText(t) <= width) return t;
        while (t.length() > 1 && text.measureText("\u2026" + t) > width) t = t.substring(1);
        return "\u2026" + t;
    }

    private boolean getT(String k) {
        switch (k) { case "level": return level; case "peak": return peak; case "zebra": return zebra;
            case "snd": return snd; case "hap": return hap; case "png": return png; case "dng": return dng; case "afc": return afc; default: return false; }
    }

    private void drawSettings(Canvas c) {
        fill.setShader(null);
        fill.setColor(0x8C000000);
        c.drawRect(0, 0, 360, 800, fill);
        box(c, 12, 72, 336, 658, 16, 0xB80B0C0E, GREY);
        label(c, "SETTINGS", 28, 106, 13, TEXT, true, Paint.Align.LEFT);
        stroke(Color.WHITE, 1.8f);
        poly(c, false, 322, 94, 332, 104); poly(c, false, 332, 94, 322, 104);
        stroke(0x2EFFFFFF, 1);
        poly(c, false, 24, 122, 336, 122);
        c.save();
        c.clipRect(13, 123, 347, 728);
        c.translate(0, -setScroll);
        float y = 130;
        for (String[] row : ROWS) {
            float h = rowHeight(row);
            if (row[0].equals("h")) { label(c, row[1], 28, y + 18, 10, AMBER, true, Paint.Align.LEFT); y += 26; continue; }
            label(c, row[2], 28, y + 25, 14, TEXT, false, Paint.Align.LEFT);
            if (row[0].equals("a")) {
                label(c, fit(saveDir, 11.5f, 270), 28, y + 43, 11.5f, GREY, false, Paint.Align.LEFT);
                label(c, "\u203A", 332, y + 34, 22, AMBER, true, Paint.Align.RIGHT);
            } else if (row[0].equals("p")) {
                box(c, 170, y + 6, 166, 28, 8, 0x80000000, prefixEditing ? AMBER : GREY);
                boolean none = namePrefix.isEmpty() && !prefixEditing;
                label(c, none ? "None" : fit(namePrefix + (prefixEditing ? "|" : ""), 13, 148), 180, y + 25, 13,
                        none ? GREY : TEXT, false, Paint.Align.LEFT);
            } else if (row[0].equals("f")) {
                float w = 304f / FORMATS.length;
                box(c, 28, y + 36, 304, 28, 14, 0x80000000, GREY);
                fill.setColor(AMBER);
                r.set(29 + nameFormat * w, y + 37, 29 + nameFormat * w + w - 2, y + 63);
                c.drawRoundRect(r, 13, 13, fill);
                for (int j = 0; j < FORMATS.length; j++)
                    label(c, FORMATS[j], 28 + j * w + w / 2, y + 54, 10.5f, nameFormat == j ? Color.BLACK : 0xFFC9CED6, true, Paint.Align.CENTER);
                label(c, fit(Saving.name(namePrefix, nameFormat, new java.util.Date(), 1) + ".png", 11.5f, 300), 28, y + 82, 11.5f,
                        GREY, false, Paint.Align.LEFT);
            } else if (row[0].equals("r")) {
                label(c, "\u203A", 332, y + 30, 22, AMBER, true, Paint.Align.RIGHT);
            } else if (row[0].equals("t")) {
                boolean on = getT(row[1]);
                box(c, 296, y + 9, 40, 22, 11, on ? AMBER : 0x80000000, on ? AMBER : GREY);
                fill.setColor(on ? Color.BLACK : 0xFFC9CED6);
                c.drawCircle(on ? 326 : 306, y + 20, 8.5f, fill);
            }
            stroke(0x1AFFFFFF, 1);
            poly(c, false, 24, y + h, 336, y + h);
            y += h;
        }
        // Last: the memory buffer slider
        label(c, "Memory buffer", 28, y + 22, 14, TEXT, false, Paint.Align.LEFT);
        label(c, bufMb + " MB", 332, y + 22, 13, AMBER, true, Paint.Align.RIGHT);
        float knob = 36 + 288f * (bufMb - 256) / 3840f;
        stroke(GREY, 3);
        poly(c, false, 36, y + 46, 324, y + 46);
        stroke(AMBER, 3);
        poly(c, false, 36, y + 46, knob, y + 46);
        fill.setColor(Color.WHITE);
        c.drawCircle(knob, y + 46, 9, fill);
        c.restore();
        float max = maxScroll();
        if (max > 0) {   // Where the page is
            float shown = 600f / (600f + max), top = 126 + (598f - 598f * shown) * setScroll / max;
            stroke(0x66FFFFFF, 2.5f);
            poly(c, false, 343, top, 343, top + 598f * shown);
        }
    }

    /** Top of the slider's row: below every other row. */
    private float bufferY() {
        float y = 130;
        for (String[] row : ROWS) y += rowHeight(row);
        return y;
    }

    private void setBuffer(float x) {
        float f = Math.max(0, Math.min(1, (x - 36) / 288f));
        bufMb = 256 + Math.round(f * 15) * 256;
        invalidate();
    }

    // ---------- touch ----------

    private float tx(MotionEvent e) { return (e.getX() - ox) / s; }
    private float ty(MotionEvent e) { return (e.getY() - oy) / s; }
    private static boolean in(float x, float y, float l, float t, float w, float h) { return x >= l && x <= l + w && y >= t && y <= t + h; }

    private int dialAt(float x, float y) {
        if (in(x, y, 90, 34, 218, 34)) return 4;
        if (in(x, y, 90, 68, 218, 38)) return 3;
        if (in(x, y, 12, 626, 296, 33)) return 5;
        if (rgbOpen) return -1;   // The open RGB panel covers the three bottom dials
        {
            if (in(x, y, 62, 664, 246, 38)) return 1;
            if (in(x, y, 62, 707, 246, 38)) return 2;
            if (in(x, y, 62, 750, 246, 38)) return 0;
        }
        return -1;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        float x = tx(e), y = ty(e);
        boolean modal = settingsOpen || lensMenu || cmpMenu || mtMenu || timerMenu || cropMenu;
        if (e.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN && e.getPointerCount() == 2 && !pinching && !modal
                && mode != DIAL && mode != SHUTTER && mode != TRACK && mode != BRIGHT && in(downX, downY, 0, 145, 360, 480)) {
            pinching = true;
            up(x, y, e.getEventTime(), false);        // Drop the tap / long-press the first finger started
            pinch.onTouchEvent(e);
            return true;
        }
        if (pinching) {
            pinch.onTouchEvent(e);
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) pinching = false;
            return true;
        }
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: return down(x, y, e.getEventTime());
            case MotionEvent.ACTION_MOVE: move(x, y, e.getEventTime()); return true;
            case MotionEvent.ACTION_UP: up(x, y, e.getEventTime(), true); return true;
            case MotionEvent.ACTION_CANCEL: up(x, y, e.getEventTime(), false); return true;
        }
        return true;
    }

    private void closeMenus() { lensMenu = false; cmpMenu = false; mtMenu = false; timerMenu = false; cropMenu = false; }

    private boolean down(float x, float y, long now) {
        downX = lastX = x; downY = y; maxX = maxY = 0; mode = NONE; dialI = -1; aeLongFired = false;
        // Modal layers first
        if (levelEdit != 0) { mode = TAP; return true; }
        if (settingsOpen) {
            if (y > 122 && y < 728 && in(x, y + setScroll, 12, bufferY(), 336, 64)) { mode = BUFFER; setBuffer(x); }
            else { mode = SCROLL; scrollFrom = setScroll; }
            return true;
        }
        if (cmpMenu || lensMenu) { mode = TAP; return true; }
        if (mtMenu) { mode = TAP; return true; }
        if (cropMenu) {
            if (in(x, y, 12, 246, 336, 40)) { mode = CROPDIAL; cdPos = cropZoom.pos; cdV = 0; lastT = now; cropZoom.felt = Integer.MIN_VALUE; return true; }
            mode = TAP; return true;
        }
        if (timerMenu) {
            if (in(x, y, 12, 146, 336, 80)) {
                if (in(x, y, 146, 169, 150, 34) && timer > 0) { mode = TIMER_SL; setTimerFromX(x); return true; }
            } else timerMenu = false;
            mode = TAP; return true;
        }
        // Brightness slider
        if (in(x, y, 28, 4, 122, 26)) { mode = BRIGHT; setBright(x); return true; }
        // Dials
        int d = dialAt(x, y);
        if (d >= 0 && !(d == 5 && fullManual())) {
            Ruler r0 = dials[d];
            if ((d == 0 && !focus.enabled) || (d == 3 && !power.enabled) || (d == 4 && !speed.enabled)) { mode = TAP; return true; }
            dialI = d; mode = DIAL;
            r0.felt = Integer.MIN_VALUE;
            dialAuto = d < 3 && auto[d];
            if (!dialAuto && anims[d] != null) anims[d].cancel();
            p0 = r0.pos; vel = 0; lastT = now;
            popI = d;
            handler.removeCallbacks(hidePop);
            host.changed();
            invalidate();
            return true;
        }
        // RGB panel tracks
        if (rgbOpen && !rgbAuto) {
            for (int i = 0; i < 3; i++) {
                if (in(x, y, 40, rowY(i) - 11, 256, 22)) {
                    if (lastTrackTap > 0 && trackI == i && now - lastTrackTap < 350) { setRow(i, rowDef(i)); lastTrackTap = 0; host.changed(); invalidate(); mode = TAP; return true; }
                    lastTrackTap = now; trackI = i; mode = TRACK; fine = false;
                    setRow(i, rowAt(i, x));
                    bx = x; bv = rowVal(i);
                    host.changed(); invalidate();
                    return true;
                }
            }
        }
        if (zoom > 1f && in(x, y, 284, 152, 68, 26)) { zoom = 1f; zx = zy = .5f; host.changed(); invalidate(); mode = TAP; return true; }
        if (dist(x, y, 180, 588) <= 38 && !(rgbOpen && y > 664)) {
            mode = SHUTTER; pressed = true; shutterHeld = false; invalidate();
            if (videoMode || videoOk) handler.postDelayed(shutterHold, 400);   // A tap acts on release, a hold switches photo <-> video
            else {
                host.shutter();                                                 // No RAW video here: the photo fires on touch-down, as before
                handler.postDelayed(shutterHold, 400);                          // A hold only says why there is no video
            }
            return true;
        }
        holdFired = false;
        boxMoved = false;
        if (in(x, y, 0, 145, 360, 480)) {
            tapX = Math.max(0, Math.min(360, x)); tapY = Math.max(145, Math.min(625, y));
            if (auto[0] && focus.enabled) {
                boxMoved = true;
                prevAfX = afX; prevAfY = afY;          // Where the box was before this touch moves it
                afX = Math.max(32, Math.min(328, x));
                afY = Math.max(177, Math.min(593, y));
            }
            if (!rgbAuto && !mono && viewfinder()) { wbArmed = true; handler.postDelayed(wbHold, 500); }
        }
        mode = TAP;
        return true;
    }

    private float rv(float v) { return Math.max(LO, Math.min(HI, Math.round(v * 100) / 100f)); }

    private void setBright(float x) {
        bright = Math.max(.01f, Math.min(1f, (x - 38) / 102f));
        brightOverride = true;
        host.brightness(bright);
        invalidate();
    }

    private void setTimerFromX(float x) {
        timer = Math.max(1, Math.min(20, Math.round(1 + (x - 160) / 116f * 19)));
        host.setting("timer");
        invalidate();
    }

    private long feltAt;

    /**
     * A light tick each time the finger moves a dial onto a new mark (a firmer one on the long marks and at the
     * ends of the range), when "Dial haptics" is on. The phone's own touch-vibration setting still applies.
     */
    private void feel(Ruler d) {
        if (!hap) return;
        int t = d.snap(d.pos);
        if (t == d.felt) return;
        boolean first = d.felt == Integer.MIN_VALUE;
        d.felt = t;
        long now = android.os.SystemClock.uptimeMillis();
        if (first || now - feltAt < 28) return;   // Start of a drag, or too soon after the last tick
        feltAt = now;
        if (t == d.min || t == d.max) buzz().bump();
        else if (d.major(t)) buzz().click();
        else buzz().tick();
    }

    private Buzz buzz;
    private Buzz buzz() { if (buzz == null) buzz = new Buzz(getContext()); return buzz; }

    private void move(float x, float y, long now) {
        maxX = Math.max(maxX, Math.abs(x - downX));
        maxY = Math.max(maxY, Math.abs(y - downY));
        if (maxX > 28 || maxY > 28) handler.removeCallbacks(wbHold);   // A finger drifts a little while holding
        switch (mode) {
            case BUFFER: setBuffer(x); break;
            case SCROLL:
                if (maxY >= 10) { setScroll = Math.max(0, Math.min(maxScroll(), scrollFrom - (y - downY))); invalidate(); }
                break;
            case DIAL: {
                Ruler d = dials[dialI];
                if (dialAuto) {
                    if (Math.abs(x - downX) < 6 || Math.abs(y - downY) >= Math.abs(x - downX)) return;
                    auto[dialI] = false;
                    onModeChanged(dialI);
                    if (anims[dialI] != null) anims[dialI].cancel();
                    dialAuto = false; p0 = d.pos; downX = x; lastX = x; lastT = now; vel = 0;
                    maxX = 4;
                }
                d.pos = d.clampPos(p0 - (x - downX) / (d.tp > 0 ? d.tp : TP));
                feel(d);
                long dt = now - lastT;
                if (dt > 0) { vel = .7f * vel + .3f * (-(x - lastX) / (d.tp > 0 ? d.tp : TP) / dt); lastX = x; lastT = now; }
                host.changed(); invalidate();
                break;
            }
            case TRACK: {
                boolean f = Math.abs(y - rowY(trackI)) > 32;
                if (f != fine) { fine = f; bx = x; bv = rowVal(trackI); }
                setRow(trackI, bv + (x - bx) / 230f * rowSpan() * (fine ? .15f : 1));
                host.changed(); invalidate();
                break;
            }
            case BRIGHT: setBright(x); break;
            case TIMER_SL: setTimerFromX(x); break;
            case CROPDIAL: {
                cropZoom.pos = cropZoom.clampPos(cdPos - (x - downX) / cropZoom.tp);
                feel(cropZoom);
                long dt = now - lastT;
                if (dt > 0) { cdV = .7f * cdV + .3f * (-(x - lastX) / cropZoom.tp / dt); lastX = x; lastT = now; }
                host.changed(); invalidate();
                break;
            }
            default: break;
        }
    }

    private void onModeChanged(int i) { host.changed(); invalidate(); }

    private void up(float x, float y, long now, boolean real) {
        handler.removeCallbacks(aeHold);
        handler.removeCallbacks(wbHold);
        if (wbArmed) { wbArmed = false; invalidate(); }
        switch (mode) {
            case DIAL: endDial(x, now, real); return;
            case BUFFER: host.setting("buf"); return;
            case SCROLL: if (real && maxX < 10 && maxY < 10) tapSettings(x, y); return;
            case CROPDIAL: endCropDial(x, real); return;
            case TRACK: case BRIGHT: case TIMER_SL: host.changed(); invalidate(); return;
            case SHUTTER: {
                handler.removeCallbacks(shutterHold);
                pressed = false; invalidate();
                if (real && !shutterHeld && (videoMode || videoOk)) {
                    if (videoMode) host.recordToggle();
                    else host.shutter();
                }
                return;
            }
            default: break;
        }
        if (!real) { if (!holdFired) restoreBox(); return; }
        // A finger rolls a little as it lifts: on the live view that is still a tap, so the box never moves without focusing
        boolean tap = maxX < 10 && maxY < 10 || boxMoved && maxX <= 28 && maxY <= 28;
        if (!tap && !holdFired) restoreBox();
        if (!tap && !holdFired && zoom <= 1f && !(settingsOpen || lensMenu || cmpMenu || mtMenu || timerMenu || cropMenu || levelEdit != 0)
                && in(downX, downY, 0, 145, 360, 480) && x - downX > 70 && Math.abs(y - downY) < 70) { host.swipeRight(); return; }
        if (!tap || holdFired) return;
        tap(x, y, now);
    }

    private void endDial(float x, long now, boolean real) {
        int i = dialI;
        Ruler d = dials[i];
        boolean tap = maxX < 4 && maxY < 10;
        int t;
        if (dialAuto) {
            if (!tap) { handler.postDelayed(hidePop, 900); return; }
            auto[i] = false;
            onModeChanged(i);
            if (anims[i] != null) anims[i].cancel();
        }
        if (tap) {
            int sg = downX > (i == 3 || i == 4 ? 199 : 180) ? 1 : -1;
            t = d.step(d.snap(d.pos), sg);
        } else if (maxX < 4) {
            t = d.snap(d.pos);
        } else {
            float m = 150f * d.k, f = 1 + (d.k - 1) * Math.min(1, (float) Math.pow(Math.abs(vel) / .4, 2));
            float ex = Math.max(-m, Math.min(m, vel * 250 * f));
            t = d.snap(d.pos + ex);
        }
        if (tap) d.felt = d.snap(d.pos);   // A tap steps one mark: that tick is felt when it lands
        animate(i, t, 250 + Math.min(900, Math.abs(t - d.pos) * 3), true);
        handler.postDelayed(hidePop, 900);
        dialI = -1;
    }

    /** Moves a dial to a tick with an ease-out curve (also used by the app for auto exposure and auto focus). */
    void animate(int i, float to, float ms) { animate(i, to, ms, false); }

    /** felt = the user let go of the dial and it coasts: tick as it passes the marks. */
    private void animate(int i, float to, float ms, boolean felt) {
        final Ruler d = dials[i];
        if (anims[i] != null) anims[i].cancel();
        final float from = d.pos;
        ValueAnimator a = ValueAnimator.ofFloat(0, 1);
        a.setDuration((long) ms);
        a.addUpdateListener(v -> {
            float u = (float) v.getAnimatedValue(), eased = 1 - (float) Math.pow(1 - u, 3);
            d.pos = from + (to - from) * eased;
            if (felt) feel(d);
            host.changed();
            invalidate();
        });
        anims[i] = a;
        a.start();
    }

    private void tap(float x, float y, long now) {
        if (levelEdit != 0) { tapKeypad(x, y); return; }
        if (settingsOpen) { tapSettings(x, y); return; }
        if (lensMenu) {
            if (in(x, y, 18, 147, 178, lensNames.length * 30)) {
                int k = Math.max(0, Math.min(lensNames.length - 1, (int) ((y - 147) / 30)));
                lensMenu = false; invalidate();
                host.lensPick(k);
            } else { lensMenu = false; invalidate(); }
            return;
        }
        if (cmpMenu) {
            if (in(x, y, 68, 147, 188, CMPN.length * 30)) {
                cmp = Math.max(0, Math.min(CMPN.length - 1, (int) ((y - 147) / 30)));
                host.setting("cmp");
            }
            cmpMenu = false; invalidate(); return;
        }
        if (mtMenu) {
            if (in(x, y, 154, 147, 188, MTN.length * 30)) {
                mtM = Math.max(0, Math.min(MTN.length - 1, (int) ((y - 147) / 30)));
                host.setting("meter");
            }
            mtMenu = false; invalidate(); return;
        }
        if (cropMenu) { tapCrop(x, y); return; }
        if (timerMenu) {
            if (in(x, y, 96, 169, 50, 34)) { timer = 0; host.setting("timer"); }
            else if (in(x, y, 290, 169, 50, 34)) { if (timer == 0) timer = 1; host.setting("timer"); }
            invalidate(); return;
        }
        if (in(x, y, 6, 4, 28, 26)) { brightOverride = false; host.brightness(-1); invalidate(); return; }
        if (in(x, y, 314, 34, 34, 72)) { settingsOpen = true; setScroll = 0; invalidate(); return; }
        for (int j = 0; j < 4; j++) {
            if (in(x, y, 12 + (j % 2) * 38, 34 + (j / 2) * 38, 34, 34)) {
                if (j == 2) { rot = (rot + 1) % 3; host.setting("rot"); }
                else if (j == 0 && !oisOk) return;   // Greyed out: nothing to switch
                else if (j == 3) nextView();        // The eye: yellow, rainbow, white (quick() is called there, only when the camera must open or close)
                else quick[j] = !quick[j];
                if (j != 3) host.quick(j, j == 2 ? rot != 0 : quick[j]);
                host.changed();
                invalidate();
                return;
            }
        }
        if (in(x, y, 12, 111, 104, 29)) { closeMenus(); lensMenu = !lensMenu; invalidate(); return; }
        if (videoMode && in(x, y, 116, 111, 54, 29)) {
            closeMenus();
            if (host.recording()) say("STOP RECORDING FIRST"); else host.videoSettings();
            invalidate();
            return;
        }   // The photo timer is left alone
        if (in(x, y, 116, 111, 54, 29)) { boolean o = timerMenu; closeMenus(); timerMenu = !o && countdown.isEmpty(); invalidate(); return; }
        if (in(x, y, 170, 111, 44, 29)) { boolean o = cropMenu; closeMenus(); cropMenu = !o; invalidate(); return; }
        if (in(x, y, 214, 111, 42, 29)) { closeMenus(); cmpMenu = true; invalidate(); return; }
        if (in(x, y, 256, 111, 52, 29)) { closeMenus(); fc = !fc; host.changed(); invalidate(); return; }
        if (in(x, y, 308, 111, 44, 29)) { if (!fullManual()) { closeMenus(); mtMenu = true; invalidate(); } return; }
        if (in(x, y, 314, 634, 34, 25)) {
            if (!aeLongFired) { boolean both = !(auto[1] || auto[2]); auto[1] = both; auto[2] = both; aeLock = false; host.changed(); invalidate(); }
            return;
        }
        int[] ks = {1, 2, 0};
        for (int k : ks) if (!rgbOpen && in(x, y, 14, TOP[k], 46, 38)) {
            if (k == 0 && !focus.enabled) return;   // Fixed focus / no manual focus: nothing to switch
            auto[k] = !auto[k]; if (k == 0) afTouch = false;
            if (!(auto[1] && auto[2])) aeLock = false;
            if (k == 0 && auto[0]) {   // Manual -> automatic focus: continuous focus, as if the focus box had been tapped
                afc = true; afLocked = false;
                host.setting("afc");
            }
            host.changed(); invalidate();
            return;
        }
        if (auto[0] && focus.enabled && in(x, y, 0, 145, 360, 480)) {
            // Tap on the focus box itself: back to continuous focus. A tap anywhere else focuses there instead.
            if (afTouch && !afc && Math.abs(afX - prevAfX) < 40 && Math.abs(afY - prevAfY) < 40) {
                afTouch = false; afc = true; afLocked = false;
                host.setting("afc");
                invalidate();
                return;
            }
            afLocked = false;
            afTouch = true;                             // First tap: touch focus at the point
            afc = false;
            host.focusAt(tapX / W, (tapY - 145) / 480f);
            invalidate();
            return;
        }
        tapRgb(x, y);
    }

    private static float dist(float x, float y, float a, float b) { return (float) Math.hypot(x - a, y - b); }

    private void tapRgb(float x, float y) {
        if (!rgbOpen) {
            if (in(x, y, 314, 664, 34, 124)) { rgbOpen = true; invalidate(); }
            return;
        }
        if (in(x, y, LV_X[0], rowY(3) - 11, LV_W, 22)) { startLevelEdit(1); return; }
        if (in(x, y, LV_X[1], rowY(3) - 11, LV_W, 22)) { startLevelEdit(2); return; }
        if (in(x, y, 319, 674, 26, 26)) { rgbOpen = false; invalidate(); return; }
        if (in(x, y, 112, 665, 98, 27)) { setRgbAuto(!rgbAuto); return; }
        if (in(x, y, 212, 665, 32, 27)) { mono = !mono; host.changed(); invalidate(); return; }
        if (in(x, y, 250, 670, 50, 18)) {
            if (!rgbAuto) System.arraycopy(DEFAULT, 0, gains, 0, 3);   // Auto picks the gains itself, but the white and black level are yours either way
            wLv = -1; bLv = -1; host.changed(); invalidate();
        }
    }

    void setRgbAuto(boolean a) {
        if (a && !rgbAuto) System.arraycopy(gains, 0, savedGains, 0, 3);
        else if (!a && rgbAuto) System.arraycopy(autoGains, 0, gains, 0, 3);
        rgbAuto = a;
        host.changed();
        invalidate();
    }

    private void tapSettings(float x, float y) {
        if (in(x, y, 314, 86, 26, 26) || !in(x, y, 12, 72, 336, 658)) {
            settingsOpen = false;
            if (prefixEditing) host.setting("prefixDone");
            invalidate();
            return;
        }
        if (y < 123 || y > 728) return;
        y += setScroll;
        float yy = 130;
        for (String[] row : ROWS) {
            float h = rowHeight(row);
            if (row[0].equals("h")) { yy += h; continue; }
            if (y >= yy && y < yy + h) {
                if (row[0].equals("a") || row[0].equals("p") || row[0].equals("r")) {
                    host.setting(row[1]);
                    return;
                }
                if (prefixEditing) host.setting("prefixDone");
                if (row[0].equals("f")) {
                    if (y < yy + 30 || y > yy + 70) return;   // Only the four choices
                    nameFormat = Math.max(0, Math.min(FORMATS.length - 1, (int) ((x - 28) / (304f / FORMATS.length))));
                }
                if (row[0].equals("t")) {
                    switch (row[1]) {
                        case "level": level = !level; break;
                        case "peak": peak = !peak; break;
                        case "zebra": zebra = !zebra; break;
                        case "snd": snd = !snd; break;
                        case "hap": hap = !hap; if (hap) buzz().click(); break;   // A sample tap
                        case "png": png = !png; if (!png) dng = true; break;
                        case "afc": afc = !afc; break;
                        case "dng": dng = !dng; if (!dng) png = true; break;
                    }
                }
                host.setting(row[1]);
                invalidate();
                return;
            }
            yy += h;
        }
    }
}
