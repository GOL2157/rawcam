package com.fantstudios.normalcamera;

import android.media.Image;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One RAW camera frame that the recorder and the GPU viewfinder can read at once. Each reader gets its own handle with its own buffer
 * position and closes it as usual; the camera's frame is given back only when the last handle is closed. Nothing is copied.
 */
final class RawFrame {
    static final class Plane {
        private final ByteBuffer buf;
        private final int rowStride, pixelStride;
        Plane(Image.Plane p) {
            ByteBuffer b = p.getBuffer();
            buf = b.duplicate().order(b.order());   // Same pixels, its own position: two threads never disturb each other
            rowStride = p.getRowStride();
            pixelStride = p.getPixelStride();
        }
        ByteBuffer getBuffer() { return buf; }
        int getRowStride() { return rowStride; }
        int getPixelStride() { return pixelStride; }
    }

    private final Image base;
    private final AtomicInteger refs;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Plane[] planes;
    private final int width, height;
    private final long timestamp;

    private RawFrame(Image base, AtomicInteger refs) {
        this.base = base;
        this.refs = refs;
        width = base.getWidth();
        height = base.getHeight();
        timestamp = base.getTimestamp();
        Image.Plane[] src = base.getPlanes();
        planes = new Plane[src.length];
        for (int i = 0; i < src.length; i++) planes[i] = new Plane(src[i]);
    }

    /** One handle that owns the frame. */
    static RawFrame of(Image base) { return share(base, 1)[0]; }

    /** {@code n} handles on one frame. The original image must not be used or closed after this. */
    static RawFrame[] share(Image base, int n) {
        AtomicInteger refs = new AtomicInteger(n);
        RawFrame[] out = new RawFrame[n];
        for (int i = 0; i < n; i++) out[i] = new RawFrame(base, refs);
        return out;
    }

    int getWidth() { return width; }
    int getHeight() { return height; }
    long getTimestamp() { return timestamp; }
    Plane[] getPlanes() { return planes; }
    void close() { if (closed.compareAndSet(false, true) && refs.decrementAndGet() == 0) base.close(); }
}
