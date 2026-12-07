package com.joshua.rawcam;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.*;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/**
 * The whole camera screen, drawn in a 360 x 800 design space (a mirrorless-style layout):
 * last photo | flash dials | settings, lens tag, live view with grid, level and histogram,
 * then shutter, ISO and focus rulers and the RGB balance panel.
 */
class CameraUi extends View {
    interface Host {
        void changed();
        void shutter();
        void settings();
        void lenses();
        void lastPhoto();
        void terminal();
        void previewRect(int left, int top, int width, int height);
    }

    static final float W = 360f, H = 800f, TP = 6f;
    static final int AMBER = 0xFFFFB000, GREY = 0xFF8A8F99, TEXT = 0xFFF2F2F2;
    static final float LO = 0.1f, HI = 4f, X0 = 52f, PX = 230f / (HI - LO);
    static final float[] DEFAULT = {2f, 1f, 2f};
    private static final int[] RGBC = {0xFFFF5252, 0xFF4CD964, 0xFF4D8DFF};
    private static final String[] RGBL = {"R", "G", "B"};
    // dial order: focus, shutter, ISO, flash power, flash speed
    private static final float[] DIAL_Y = {742, 656, 699, 68, 34};

    final Ruler.Focus focus = new Ruler.Focus();
    final Ruler.Shutter shutter = new Ruler.Shutter();
    final Ruler.Iso iso = new Ruler.Iso();
    final Ruler.Power power = new Ruler.Power();
    final Ruler.Speed speed = new Ruler.Speed();
    final Ruler[] dials = {focus, shutter, iso, power, speed};

    final float[] gains = {2f, 1f, 2f};
    final float[] autoGains = {2f, 1f, 2f};
    boolean gainsManual, mono, rgbOpen, grid = true, level = true, showHist = true;
    String lens = "", status = "", countdown = "";
    Bitmap thumb, assist;
    float tilt;
    boolean busy;
    final int[][] hist = new int[3][32];

    private final Host host;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private float s = 1, ox, oy;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG),
            text = new Paint(Paint.ANTI_ALIAS_FLAG), add = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final Path path = new Path();
    private Shader button;

    // touch state
    private int mode, target;               // mode: 1 dial, 2 rgb track, 3 button
    private float x0, p0, lx, vel, bx, bv;
    private long lt, lastRgbTap, firstStatusTap;
    private int lastRgbTrack = -1, statusTaps;
    private boolean fine, moved;
    private float maxMove;
    private int popI = -1;
    private final ValueAnimator[] anims = new ValueAnimator[5];
    private final Runnable hidePop = new Runnable() { public void run() { popI = -1; invalidate(); CameraUi.this.host.changed(); } };

    CameraUi(Context c, Host host) {
        super(c);
        this.host = host;
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        text.setTypeface(Typeface.DEFAULT);
        add.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.ADD));
    }

    /** 0 none, 1 focus peaking (focus dial), 2 zebra (shutter or ISO dial). */
    int assistMode() {
        if (popI < 0) return 0;
        return popI == 0 ? 1 : (popI == 1 || popI == 2) ? 2 : 0;
    }

    float[] activeGains() { return gains; }

    // ---------- layout ----------

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        s = Math.min(w / W, h / H);
        ox = (w - W * s) / 2;
        oy = (h - H * s) / 2;
        button = new RadialGradient(172, 580, 40, new int[]{0xFFFFFFFF, 0xFFD9DCE2, 0xFF9EA3AC},
                new float[]{0, .55f, 1}, Shader.TileMode.CLAMP);
        host.previewRect(Math.round(ox), Math.round(oy + 145 * s), Math.round(360 * s), Math.round(480 * s));
    }

    // ---------- drawing helpers ----------

    private void stroke(int color, float width) { line.setColor(color); line.setStrokeWidth(width); }

    private void panel(Canvas c, float x, float y, float w, float h) {
        fill.setShader(null);
        fill.setColor(Color.BLACK);
        r.set(x, y, x + w, y + h);
        c.drawRoundRect(r, 9, 9, fill);
        stroke(GREY, 1.5f);
        c.drawRoundRect(r, 9, 9, line);
    }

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

    private static int withAlpha(int color, float a) {
        return ((int) (Math.max(0, Math.min(1, a)) * 255) << 24) | (color & 0xFFFFFF);
    }

    // ---------- drawing ----------

    @Override protected void onDraw(Canvas c) {
        c.save();
        c.translate(ox, oy);
        c.scale(s, s);
        drawTop(c);
        drawLensRow(c);
        drawLiveOverlay(c);
        drawBody(c);
        if (rgbOpen) drawRgbOpen(c); else drawRgbClosed(c);
        drawPop(c);
        c.restore();
    }

    private void drawTop(Canvas c) {
        // last photo
        r.set(12, 34, 84, 106);
        fill.setShader(null);
        fill.setColor(0xFF1B1D21);
        c.drawRoundRect(r, 9, 9, fill);
        if (thumb != null) {
            c.save();
            path.reset();
            path.addRoundRect(r, 9, 9, Path.Direction.CW);
            c.clipPath(path);
            c.drawBitmap(thumb, null, r, null);
            c.restore();
        } else {
            stroke(GREY, 1.6f);
            c.save();
            c.translate(48, 70);
            r.set(-14, -11, 14, 11);
            c.drawRoundRect(r, 2, 2, line);
            poly(c, false, -14, 8, -6, 0, 0, 6, 5, 1, 14, 10);
            c.restore();
        }
        r.set(12, 34, 84, 106);
        stroke(GREY, 1.5f);
        c.drawRoundRect(r, 9, 9, line);

        // flash panel
        panel(c, 90, 34, 218, 72);
        stroke(withAlpha(GREY, .6f), 1);
        c.drawLine(98, 70, 300, 70, line);
        drawRuler(c, 4);
        drawRuler(c, 3);
        stroke(0xFFFFFFFF, 1.7f);
        c.save();
        c.translate(110, 52);
        poly(c, true, 4.5f, -10, -2, 2, 2, 2, 0.5f, 10, 8, -2, 3.5f, -2);
        poly(c, false, -13, -4, -7, -4);
        poly(c, false, -14, 0, -7, 0);
        poly(c, false, -13, 4, -7, 4);
        c.restore();
        c.save();
        c.translate(110, 87);
        stroke(power.tick() > 0 ? AMBER : 0xFFFFFFFF, 1.7f);
        poly(c, true, 2.5f, -10, -6, 2, -0.5f, 2, -2.5f, 10, 6, -2, 0.5f, -2);
        c.restore();

        // settings
        panel(c, 314, 34, 34, 72);
        stroke(TEXT, 2);
        c.save();
        c.translate(319, 58);
        poly(c, false, 4, 6, 20, 6);
        poly(c, false, 4, 12, 20, 12);
        poly(c, false, 4, 18, 20, 18);
        poly(c, false, 9, 4, 9, 8);
        poly(c, false, 15, 10, 15, 14);
        poly(c, false, 8, 16, 8, 20);
        c.restore();
    }

    private void drawLensRow(Canvas c) {
        panel(c, 12, 115.5f, 104, 20);
        label(c, lens, 54, 129.5f, 11.5f, TEXT, true, Paint.Align.CENTER);
        fill.setColor(TEXT);
        path.reset();
        path.moveTo(98, 123.5f);
        path.rLineTo(7, 0);
        path.rLineTo(-3.5f, 4.5f);
        path.close();
        c.drawPath(path, fill);
        label(c, status, 348, 129.5f, 11, 0xFFBBBBBB, false, Paint.Align.RIGHT);
    }

    private void drawLiveOverlay(Canvas c) {
        c.save();
        c.clipRect(0, 145, 360, 625);
        if (assist != null && assistMode() != 0) {
            r.set(0, 145, 360, 625);
            c.drawBitmap(assist, null, r, null);
        }
        if (grid) {
            stroke(0x4DFFFFFF, 1);
            c.drawLine(120, 145, 120, 625, line);
            c.drawLine(240, 145, 240, 625, line);
            c.drawLine(0, 305, 360, 305, line);
            c.drawLine(0, 465, 360, 465, line);
            stroke(0xFFAEB2BA, 1.4f);
            for (float d : new float[]{-53, -26, 27, 54}) {
                c.drawLine(121, 385 + d, 127, 385 + d, line);
                c.drawLine(239, 385 + d, 233, 385 + d, line);
            }
        }
        if (level) {
            c.save();
            c.rotate(tilt, 180, 385);
            stroke(Math.abs(tilt) < 1 ? 0xFF3DFF6E : 0xFFFFFFFF, 2);
            c.drawLine(120, 385, 240, 385, line);
            stroke(0xFFFFFFFF, 1.6f);
            line.setStrokeCap(Paint.Cap.SQUARE);
            poly(c, false, 127, 378, 120, 378, 120, 392, 127, 392);
            poly(c, false, 233, 378, 240, 378, 240, 392, 233, 392);
            line.setStrokeCap(Paint.Cap.ROUND);
            c.restore();
        }
        if (showHist) drawHistogram(c);
        c.restore();
        drawShutterButton(c);
    }

    private void drawHistogram(Canvas c) {
        fill.setShader(null);
        fill.setColor(0x66000000);
        r.set(256, 573, 344, 609);
        c.drawRoundRect(r, 6, 6, fill);
        int max = 1;
        for (int[] ch : hist) for (int v : ch) max = Math.max(max, v);
        c.saveLayerAlpha(256, 573, 344, 609, 178);
        for (int k = 0; k < 3; k++) {
            add.setColor(k == 0 ? 0xFFFF0000 : k == 1 ? 0xFF00FF00 : 0xFF0000FF);
            add.setStyle(Paint.Style.FILL);
            path.reset();
            path.moveTo(264, 595);
            for (int i = 0; i < 32; i++)
                path.lineTo(264 + i * 72f / 31, 595 - 20f * (float) Math.sqrt((double) hist[k][i] / max));
            path.lineTo(336, 595);
            path.close();
            c.drawPath(path, add);
        }
        c.restore();
        stroke(0x59FFFFFF, 1);
        c.drawLine(264, 598, 336, 598, line);
    }

    private void drawShutterButton(Canvas c) {
        fill.setShader(button);
        fill.setAlpha(busy ? 100 : 255);
        c.drawCircle(180, 589, 27, fill);
        fill.setShader(null);
        stroke(busy ? 0x66000000 : 0x99000000, 2.5f);
        c.drawCircle(180, 589, 27, line);
        if (!countdown.isEmpty()) label(c, countdown, 180, 597, 24, Color.BLACK, true, Paint.Align.CENTER);
    }

    private void drawBody(Canvas c) {
        for (int i = 0; i < 3; i++) {
            float y = DIAL_Y[i];
            panel(c, 12, y, 296, 38);
            drawRuler(c, i);
            c.save();
            c.translate(32, y + 19);
            stroke(0xFFFFFFFF, 1.7f);
            if (i == 0) {
                poly(c, false, -9, -3, -9, -9, -3, -9);
                poly(c, false, 3, -9, 9, -9, 9, -3);
                poly(c, false, 9, 3, 9, 9, 3, 9);
                poly(c, false, -3, 9, -9, 9, -9, 3);
                fill.setColor(0xFFFFFFFF);
                c.drawCircle(0, 0, 2.2f, fill);
            } else if (i == 1) {
                c.drawCircle(0, 0, 10, line);
                poly(c, false, 0, -9, 3.12f, -1.8f);
                poly(c, false, 7.79f, -4.5f, 3.12f, 1.8f);
                poly(c, false, 7.79f, 4.5f, 0, 3.6f);
                poly(c, false, 0, 9, -3.12f, 1.8f);
                poly(c, false, -7.79f, 4.5f, -3.12f, -1.8f);
                poly(c, false, -7.79f, -4.5f, 0, -3.6f);
            } else {
                r.set(-12, -8, 12, 8);
                c.drawRoundRect(r, 4, 4, line);
                label(c, "ISO", 0, 3.6f, 9.5f, 0xFFFFFFFF, true, Paint.Align.CENTER);
            }
            c.restore();
        }
    }

    private float fade(float x) { return Math.max(0, Math.min(1, (135 - Math.abs(x - 180)) / 45)); }

    private void drawRuler(Canvas c, int i) {
        Ruler d = dials[i];
        float offX = i >= 3 ? 19 : 0, y = DIAL_Y[i];
        c.save();
        if (i >= 3) c.clipRect(123, 20, 275, 110); else c.clipRect(62, 640, 298, 780);
        if (!d.enabled) {
            label(c, i == 0 ? "FIXED FOCUS" : "NO FLASH", offX + 180, y + 24, 12, 0xFF888888, false, Paint.Align.CENTER);
            c.restore();
            return;
        }
        float p = d.pos;
        int lo = (int) Math.floor(p - 125 / TP), hi = (int) Math.ceil(p + 125 / TP);
        for (int t = lo; t <= hi; t++) {
            if (!d.ok(t)) continue;
            float x = 180 + (t - p) * TP, o = fade(x);
            if (o <= 0) continue;
            float ax = offX + x;
            if (d.major(t)) {
                stroke(withAlpha(0xFFFFFF, o), 1.8f);
                c.drawLine(ax, y + 20, ax, y + 35, line);
                float ad = Math.abs(x - 180);
                float a2 = Math.min(1, Math.max(0, (ad - 40) / 22)) * Math.min(1, Math.max(0, (96 - ad) / 20));
                if (a2 > 0) label(c, d.label(t), ax, y + 15, 12, withAlpha(0xF0F2F5, o * a2), false, Paint.Align.CENTER);
            } else if (d.medium(t)) {
                stroke(withAlpha(0xD3D7DE, o), 1.3f);
                c.drawLine(ax, y + 20, ax, y + 30, line);
            } else {
                stroke(withAlpha(0xA9AEB8, o), 1f);
                c.drawLine(ax, y + 20, ax, y + 26, line);
            }
        }
        label(c, d.valueText(d.tick()), offX + 180, y + 15, 12, AMBER, true, Paint.Align.CENTER);
        stroke(AMBER, 3);
        line.setStrokeCap(Paint.Cap.BUTT);
        c.drawLine(offX + 180, y + 18, offX + 180, y + 35, line);
        line.setStrokeCap(Paint.Cap.ROUND);
        c.restore();
    }

    private void drawRgbClosed(Canvas c) {
        panel(c, 314, 656, 34, 124);
        for (int i = 0; i < 3; i++) label(c, RGBL[i], 331, 691 + i * 22, 14, RGBC[i], false, Paint.Align.CENTER);
    }

    private float rgbX(float v) { return X0 + (v - LO) * PX; }

    private void drawRgbOpen(Canvas c) {
        panel(c, 12, 656, 336, 124);
        label(c, "RGB BALANCE", 28, 665, 10, 0xFFF0F2F5, true, Paint.Align.LEFT);
        // colour / mono switch
        fill.setShader(null);
        fill.setColor(Color.BLACK);
        r.set(136, 651, 236, 670);
        c.drawRoundRect(r, 9.5f, 9.5f, fill);
        stroke(GREY, 1.2f);
        c.drawRoundRect(r, 9.5f, 9.5f, line);
        fill.setColor(AMBER);
        r.set(mono ? 186 : 137, 652, mono ? 235 : 186, 669);
        c.drawRoundRect(r, 8.5f, 8.5f, fill);
        label(c, "COLOR", 161, 664.5f, 9.5f, mono ? 0xFFC9CED6 : Color.BLACK, true, Paint.Align.CENTER);
        label(c, "MONO", 211, 664.5f, 9.5f, mono ? Color.BLACK : 0xFFC9CED6, true, Paint.Align.CENTER);
        label(c, "RESET", 296, 665, 10, AMBER, true, Paint.Align.RIGHT);
        stroke(0xFFFFFFFF, 1.7f);
        c.drawLine(327, 659, 335, 667, line);
        c.drawLine(335, 659, 327, 667, line);
        for (int i = 0; i < 3; i++) {
            float y = 696 + i * 28;
            label(c, RGBL[i], 30, y + 4, 12, RGBC[i], true, Paint.Align.CENTER);
            stroke(withAlpha(RGBC[i], .55f), 4);
            c.drawLine(52, y, 282, y, line);
            stroke(0xFFB4B9C2, 1.2f);
            c.drawLine(rgbX(DEFAULT[i]), y - 6, rgbX(DEFAULT[i]), y + 6, line);
            stroke(RGBC[i], 4);
            c.drawLine(rgbX(DEFAULT[i]), y, rgbX(gains[i]), y, line);
            fill.setColor(RGBC[i]);
            c.drawCircle(rgbX(gains[i]), y, 8, fill);
            stroke(0xFF101113, 2);
            c.drawCircle(rgbX(gains[i]), y, 8, line);
            label(c, String.format(java.util.Locale.US, "%.2f", gains[i]), 336, y + 4, 12, 0xFFE8E8E8, false, Paint.Align.RIGHT);
        }
    }

    private void drawPop(Canvas c) {
        if (popI < 0) return;
        Ruler d = dials[popI];
        String t = d.valueText(d.tick());
        boolean up = DIAL_Y[popI] < 200;
        float w = Math.max(60, t.length() * 13 + 24), cx = popI >= 3 ? 199 : 180;
        float y = up ? DIAL_Y[popI] + 42 : DIAL_Y[popI] - 48;
        fill.setShader(null);
        fill.setColor(0xFFFFFFFF);
        r.set(cx - w / 2, y, cx + w / 2, y + 34);
        c.drawRoundRect(r, 9, 9, fill);
        path.reset();
        if (up) { path.moveTo(cx - 8, y); path.rLineTo(8, -8); path.rLineTo(8, 8); }
        else { path.moveTo(cx - 8, y + 34); path.rLineTo(8, 8); path.rLineTo(8, -8); }
        path.close();
        c.drawPath(path, fill);
        label(c, t, cx, y + 25, 20, Color.BLACK, true, Paint.Align.CENTER);
    }

    // ---------- touch ----------

    private boolean in(float x, float y, float rx, float ry, float rw, float rh) {
        return x >= rx && x <= rx + rw && y >= ry && y <= ry + rh;
    }

    private int dialAt(float x, float y) {
        if (in(x, y, 12, 742, 296, 38)) return 0;
        if (in(x, y, 12, 656, 296, 38)) return 1;
        if (in(x, y, 12, 699, 296, 38)) return 2;
        if (in(x, y, 90, 68, 218, 38)) return 3;
        if (in(x, y, 90, 34, 218, 34)) return 4;
        return -1;
    }

    private int buttonAt(float x, float y) {
        if (in(x, y, 12, 34, 72, 72)) return 1;
        if (in(x, y, 314, 34, 34, 72)) return 2;
        if (in(x, y, 12, 112, 104, 26)) return 3;
        if (in(x, y, 124, 112, 224, 26)) return 4;
        if (Math.hypot(x - 180, y - 589) < 34) return 5;
        return 0;
    }

    private float clampGain(float v) { return Math.max(LO, Math.min(HI, Math.round(v * 100) / 100f)); }

    @Override public boolean onTouchEvent(MotionEvent e) {
        float x = (e.getX() - ox) / s, y = (e.getY() - oy) / s;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: down(x, y, e.getEventTime()); break;
            case MotionEvent.ACTION_MOVE: move(x, y, e.getEventTime()); break;
            case MotionEvent.ACTION_UP: up(x, y, e.getEventTime()); break;
            case MotionEvent.ACTION_CANCEL: if (mode == 1) release(); mode = 0; break;
            default: break;
        }
        return true;
    }

    private void down(float x, float y, long time) {
        mode = 0;
        if (rgbOpen) {
            if (in(x, y, 319, 650, 26, 26)) { rgbOpen = false; invalidate(); return; }
            if (in(x, y, 132, 647, 108, 27)) { mono = !mono; invalidate(); host.changed(); return; }
            if (in(x, y, 250, 652, 50, 18)) {
                gainsManual = false;
                System.arraycopy(mono ? DEFAULT : autoGains, 0, gains, 0, 3);
                invalidate();
                host.changed();
                return;
            }
            for (int i = 0; i < 3; i++) {
                if (!in(x, y, 40, 696 + i * 28 - 13, 256, 26)) continue;
                if (lastRgbTrack == i && time - lastRgbTap < 350) {      // double tap: back to default
                    gains[i] = DEFAULT[i];
                    lastRgbTrack = -1;
                    gainsManual = true;
                    invalidate();
                    host.changed();
                    return;
                }
                lastRgbTrack = i;
                lastRgbTap = time;
                mode = 2;
                target = i;
                gains[i] = clampGain(LO + (x - X0) / PX);
                gainsManual = true;
                fine = false;
                bx = x;
                bv = gains[i];
                invalidate();
                host.changed();
                return;
            }
            return;
        }
        if (in(x, y, 314, 656, 34, 124)) { rgbOpen = true; invalidate(); return; }
        int d = dialAt(x, y);
        if (d >= 0 && dials[d].enabled) {
            mode = 1;
            target = d;
            if (anims[d] != null) anims[d].cancel();
            x0 = x;
            p0 = dials[d].pos;
            lx = x;
            lt = time;
            vel = 0;
            maxMove = 0;
            popI = d;
            handler.removeCallbacks(hidePop);
            invalidate();
            host.changed();
            return;
        }
        int b = buttonAt(x, y);
        if (b != 0) { mode = 3; target = b; }
    }

    private void move(float x, float y, long time) {
        if (mode == 1) {
            Ruler d = dials[target];
            maxMove = Math.max(maxMove, Math.abs(x - x0));
            d.pos = d.clampPos(p0 - (x - x0) / TP);
            long dt = time - lt;
            if (dt > 0) {
                vel = .7f * vel + .3f * (-(x - lx) / TP / dt);
                lx = x;
                lt = time;
            }
            invalidate();
            host.changed();
        } else if (mode == 2) {
            boolean f = Math.abs(y - (706 + target * 28)) > 32;
            if (f != fine) { fine = f; bx = x; bv = gains[target]; }
            gains[target] = clampGain(bv + (x - bx) / PX * (fine ? .15f : 1f));
            invalidate();
            host.changed();
        }
    }

    private void up(float x, float y, long time) {
        if (mode == 1) release();
        else if (mode == 3 && buttonAt(x, y) == target) {
            switch (target) {
                case 1: host.lastPhoto(); break;
                case 2: host.settings(); break;
                case 3: host.lenses(); break;
                case 4: {
                    long now = SystemClock.uptimeMillis();
                    if (now - firstStatusTap > 2500) { statusTaps = 0; firstStatusTap = now; }
                    if (++statusTaps >= 5) { statusTaps = 0; host.terminal(); }
                    break;
                }
                case 5: host.shutter(); break;
                default: break;
            }
        }
        mode = 0;
    }

    private void release() {
        final int i = target;
        Ruler d = dials[i];
        int t;
        if (maxMove < 4) {                                              // tap: one tick towards the tap
            t = d.step(d.snap(d.pos), x0 > (i >= 3 ? 199 : 180) ? 1 : -1);
        } else {                                                        // slow drag stays put, a hard flick travels far
            float m = 150f * d.k;
            float f = 1 + (d.k - 1) * Math.min(1f, (float) Math.pow(Math.abs(vel) / .4f, 2));
            float ex = Math.max(-m, Math.min(m, vel * 250 * f));
            t = d.snap(d.pos + ex);
        }
        glide(i, t, 250 + Math.min(900, Math.abs(t - d.pos) * 3));
        handler.removeCallbacks(hidePop);
        handler.postDelayed(hidePop, 900);
    }

    private void glide(final int i, final int t, float duration) {
        final Ruler d = dials[i];
        if (anims[i] != null) anims[i].cancel();
        ValueAnimator a = ValueAnimator.ofFloat(d.pos, t);
        a.setDuration((long) duration);
        a.setInterpolator(new DecelerateInterpolator(1.5f));
        a.addUpdateListener(v -> {
            d.pos = (float) v.getAnimatedValue();
            invalidate();
            host.changed();
        });
        anims[i] = a;
        a.start();
    }
}
