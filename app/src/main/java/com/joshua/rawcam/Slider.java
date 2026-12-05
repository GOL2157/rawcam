package com.joshua.rawcam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.widget.OverScroller;

/** Continuous scrolling ruler: no steps, relative drag for precision, fling to travel far. */
class Slider extends View {
    interface Listener { void changed(double position); }

    Listener listener;
    private double position;
    private float lastX;
    private VelocityTracker velocity;
    private final OverScroller scroller;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    Slider(Context c) {
        super(c);
        scroller = new OverScroller(c);
    }

    /** Length of the whole range in pixels. */
    private float span() { return Math.max(1, getWidth() * 2.5f); }

    void setPosition(double p) {
        scroller.forceFinished(true);
        position = Math.max(0, Math.min(1, p));
        invalidate();
    }

    private void move(double p) {
        position = Math.max(0, Math.min(1, p));
        invalidate();
        if (listener != null) listener.changed(position);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            scroller.forceFinished(true);
            velocity = VelocityTracker.obtain();
            lastX = e.getX();
            getParent().requestDisallowInterceptTouchEvent(true);
        }
        if (velocity == null) return true;
        velocity.addMovement(e);
        if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
            move(position - (e.getX() - lastX) / span());
            lastX = e.getX();
        } else if (e.getActionMasked() == MotionEvent.ACTION_UP) {
            velocity.computeCurrentVelocity(1000);
            scroller.fling((int) (position * span()), 0, (int) -velocity.getXVelocity(), 0, 0, (int) span(), 0, 0);
            velocity.recycle();
            velocity = null;
            postInvalidateOnAnimation();
        } else if (e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            velocity.recycle();
            velocity = null;
        }
        return true;
    }

    @Override public void computeScroll() {
        if (scroller.computeScrollOffset()) {
            move(scroller.getCurrX() / (double) span());
            postInvalidateOnAnimation();
        }
    }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight(), d = getResources().getDisplayMetrics().density;
        paint.setStrokeWidth(d);
        for (int i = 0; i <= 100; i++) {
            float x = w / 2 + (float) (i / 100.0 - position) * span();
            if (x < 0 || x > w) continue;
            boolean major = i % 10 == 0;
            paint.setColor(major ? 0xFFF2F2F2 : 0xFF888888);
            c.drawLine(x, h * (major ? 0.2f : 0.35f), x, h * (major ? 0.8f : 0.65f), paint);
        }
        paint.setStrokeWidth(3 * d);
        paint.setColor(0xFFFFB000);
        c.drawLine(w / 2, 0, w / 2, h, paint);
    }
}
