package com.fantstudios.normalcamera;

import android.media.Image;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One RAW camera frame read by two consumers at once (the recorder and the GPU viewfinder). Each consumer gets its own handle with its own
 * buffer position and closes it as usual; the camera's frame is given back only when the last handle is closed. Nothing is copied.
 */
final class SharedRaw extends Image {
    private final Image base;
    private final AtomicInteger refs;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Plane[] planes;

    private SharedRaw(Image base, AtomicInteger refs) {
        this.base = base;
        this.refs = refs;
        Plane[] src = base.getPlanes();
        planes = new Plane[src.length];
        for (int i = 0; i < src.length; i++) planes[i] = new Own(src[i]);
    }

    /** Splits one frame into {@code n} handles. The original must not be used or closed after this. */
    static Image[] share(Image base, int n) {
        AtomicInteger refs = new AtomicInteger(n);
        Image[] out = new Image[n];
        for (int i = 0; i < n; i++) out[i] = new SharedRaw(base, refs);
        return out;
    }

    @Override public int getFormat() { return base.getFormat(); }
    @Override public int getWidth() { return base.getWidth(); }
    @Override public int getHeight() { return base.getHeight(); }
    @Override public long getTimestamp() { return base.getTimestamp(); }
    @Override public Plane[] getPlanes() { return planes; }
    @Override public void close() { if (closed.compareAndSet(false, true) && refs.decrementAndGet() == 0) base.close(); }

    private static final class Own extends Plane {
        private final Plane p;
        private final ByteBuffer buf;
        Own(Plane p) {
            this.p = p;
            ByteBuffer b = p.getBuffer();
            this.buf = b.duplicate().order(b.order());   // Same pixels, its own position: two threads never disturb each other
        }
        @Override public int getRowStride() { return p.getRowStride(); }
        @Override public int getPixelStride() { return p.getPixelStride(); }
        @Override public ByteBuffer getBuffer() { return buf; }
    }
}
