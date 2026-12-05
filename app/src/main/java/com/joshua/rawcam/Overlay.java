package com.joshua.rawcam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/** Grid and level line drawn over the preview. */
class Overlay extends View {
    boolean grid = true, level = true;
    float roll = 0;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

    Overlay(Context c) { super(c); }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight(), d = getResources().getDisplayMetrics().density;
        p.setStrokeWidth(d);
        if (grid) {
            p.setColor(0x4DFFFFFF);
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
    }
}
