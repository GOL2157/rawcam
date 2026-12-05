package com.joshua.rawcam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/** Solid continuous bar: the filled part shows the value. */
class Slider extends View {
    interface Listener { void changed(double position); }

    Listener listener;
    private double position;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    Slider(Context c) { super(c); }

    void setPosition(double p) {
        position = Math.max(0, Math.min(1, p));
        invalidate();
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) getParent().requestDisallowInterceptTouchEvent(true);
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
            float pad = 12 * getResources().getDisplayMetrics().density;
            setPosition((e.getX() - pad) / Math.max(1, getWidth() - 2 * pad));
            if (listener != null) listener.changed(position);
        }
        return true;
    }

    @Override protected void onDraw(Canvas c) {
        float d = getResources().getDisplayMetrics().density;
        float left = 12 * d, right = getWidth() - 12 * d;
        float top = getHeight() / 2f - 12 * d, bottom = getHeight() / 2f + 12 * d, round = 6 * d;
        float x = left + (float) position * (right - left);
        paint.setColor(0xFF444444);
        c.drawRoundRect(left, top, right, bottom, round, round, paint);
        paint.setColor(0xFFFFB000);
        c.drawRoundRect(left, top, x, bottom, round, round, paint);
        paint.setColor(0xFFFFFFFF);
        c.drawRoundRect(x - 3 * d, top - 6 * d, x + 3 * d, bottom + 6 * d, 3 * d, 3 * d, paint);
    }
}
