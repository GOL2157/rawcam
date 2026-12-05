package com.joshua.rawcam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

class Histogram extends View {
    final int[] bins = new int[64];
    private final Paint p = new Paint();

    Histogram(Context c) { super(c); }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        int max = 1;
        for (int v : bins) max = Math.max(max, v);
        p.setColor(0xFFBBBBBB);
        for (int i = 0; i < bins.length; i++)
            c.drawRect(i * w / bins.length, h - h * bins[i] / max, (i + 1) * w / bins.length, h, p);
    }
}
