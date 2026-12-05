package com.joshua.rawcam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/** Grid, level line and histogram drawn over the preview. */
class Overlay extends View {
    boolean grid = true, level = true, histogram = true;
    float roll = 0;
    final int[] hist = new int[64];
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

    Overlay(Context c) { super(c); }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight(), d = getResources().getDisplayMetrics().density;
        p.setStrokeWidth(d);
        if (grid) {
            p.setColor(0x66FFFFFF);
            for (int i = 1; i < 3; i++) {
                c.drawLine(w * i / 3, 0, w * i / 3, h, p);
                c.drawLine(0, h * i / 3, w, h * i / 3, p);
            }
        }
        if (level) {
        p.setStrokeWidth(2 * d);
        p.setColor(Math.abs(roll) < 1 ? 0xFF3DFF6E : 0xFFFFFFFF);
        c.save();
        c.rotate(-roll, w / 2, h / 2);
        c.drawLine(w / 2 - 70 * d, h / 2, w / 2 - 25 * d, h / 2, p);
        c.drawLine(w / 2 + 25 * d, h / 2, w / 2 + 70 * d, h / 2, p);
        c.restore();
        }
        if (!histogram) return;

        float bw = 128 * d, bh = 48 * d, left = w - bw - 8 * d, top = 32 * d;
        p.setColor(0xBF000000);
        c.drawRect(left, top, left + bw, top + bh, p);
        int max = 1;
        for (int v : hist) max = Math.max(max, v);
        p.setColor(0xFFD0D0D0);
        for (int i = 0; i < hist.length; i++) {
            float x = left + i * bw / hist.length;
            c.drawRect(x, top + bh - bh * hist[i] / max, x + bw / hist.length, top + bh, p);
        }
    }
}
