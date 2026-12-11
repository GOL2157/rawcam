package com.joshua.rawcam;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Writes the White / Black level typed in RGB Balance into the DNG's own tags (BlackLevel 50714, WhiteLevel 50717 and the
 * dynamic ones 51044 / 51045). Only those tag values change; the pixel data is not touched.
 */
final class DngPatch {
    private static final int HEAD = 1 << 17;   // The tags sit in the first IFDs, well before the pixels

    private DngPatch() { }

    /** black / white < 0: leave that tag as the camera wrote it. */
    static void patch(byte[] b, int len, int black, int white) {
        if (black < 0 && white < 0) return;
        if (len < 16) return;
        boolean le = b[0] == 'I';
        if (white >= 0 && black >= 0) white = Math.max(white, black + 1);
        try { walk(b, len, le, (int) u32(b, 4, le), black, white, 0); } catch (RuntimeException ignored) { }
    }

    private static void walk(byte[] b, int len, boolean le, int ifd, int black, int white, int depth) {
        if (depth > 4) return;
        while (ifd > 0 && ifd + 2 <= len) {
            int n = u16(b, ifd, le);
            if (ifd + 2 + n * 12 + 4 > len) return;
            for (int i = 0; i < n; i++) {
                int e = ifd + 2 + i * 12;
                int tag = u16(b, e, le), type = u16(b, e + 2, le);
                int count = (int) u32(b, e + 4, le);
                if (tag == 330) {   // SubIFDs: the raw image has its own IFD
                    int where = count == 1 ? e + 8 : (int) u32(b, e + 8, le);
                    for (int k = 0; k < count && where + 4 * k + 4 <= len; k++) walk(b, len, le, (int) u32(b, where + 4 * k, le), black, white, depth + 1);
                } else if ((tag == 50714 || tag == 51044) && black >= 0) set(b, len, le, e, type, count, black);
                else if ((tag == 50717 || tag == 51045) && white >= 0) set(b, len, le, e, type, count, white);
            }
            ifd = (int) u32(b, ifd + 2 + n * 12, le);
            if (depth > 0) return;
        }
    }

    private static void set(byte[] b, int len, boolean le, int e, int type, int count, int v) {
        int size;
        switch (type) {
            case 3: size = 2; break;        // SHORT
            case 4: case 11: size = 4; break; // LONG, FLOAT
            case 5: size = 8; break;        // RATIONAL
            case 12: size = 8; break;       // DOUBLE
            default: return;
        }
        long total = (long) size * count;
        int at = total <= 4 ? e + 8 : (int) u32(b, e + 8, le);
        if (at < 0 || at + total > len) return;
        for (int i = 0; i < count; i++) {
            int p = at + i * size;
            switch (type) {
                case 3: put(b, p, Math.min(v, 65535), 2, le); break;
                case 4: put(b, p, v, 4, le); break;
                case 11: put(b, p, Float.floatToIntBits(v), 4, le); break;
                case 5: put(b, p, v, 4, le); put(b, p + 4, 1, 4, le); break;
                default: {
                    long bits = Double.doubleToLongBits(v);
                    put(b, p, (int) (le ? bits : bits >>> 32), 4, le);
                    put(b, p + 4, (int) (le ? bits >>> 32 : bits), 4, le);
                }
            }
        }
    }

    private static int u16(byte[] b, int p, boolean le) {
        return le ? (b[p] & 255) | (b[p + 1] & 255) << 8 : (b[p] & 255) << 8 | (b[p + 1] & 255);
    }

    private static long u32(byte[] b, int p, boolean le) {
        long x = le ? (b[p] & 255L) | (b[p + 1] & 255L) << 8 | (b[p + 2] & 255L) << 16 | (b[p + 3] & 255L) << 24
                : (b[p] & 255L) << 24 | (b[p + 1] & 255L) << 16 | (b[p + 2] & 255L) << 8 | (b[p + 3] & 255L);
        return x;
    }

    private static void put(byte[] b, int p, int v, int bytes, boolean le) {
        for (int i = 0; i < bytes; i++) b[p + (le ? i : bytes - 1 - i)] = (byte) (v >>> (8 * i));
    }

    /** Streams a DNG through, patching the tags in the first part; everything after that passes unchanged. */
    static OutputStream wrap(OutputStream out, int black, int white) {
        if (black < 0 && white < 0) return out;
        return new OutputStream() {
            private final byte[] head = new byte[HEAD];
            private int n;
            private boolean flushed;

            private void release() throws IOException {
                if (flushed) return;
                flushed = true;
                patch(head, n, black, white);
                out.write(head, 0, n);
            }

            @Override public void write(int x) throws IOException {
                if (flushed) { out.write(x); return; }
                head[n++] = (byte) x;
                if (n == HEAD) release();
            }

            @Override public void write(byte[] b, int off, int len) throws IOException {
                if (!flushed) {
                    int c = Math.min(len, HEAD - n);
                    System.arraycopy(b, off, head, n, c);
                    n += c; off += c; len -= c;
                    if (n == HEAD) release();
                }
                if (len > 0) out.write(b, off, len);
            }

            @Override public void flush() throws IOException { if (flushed) out.flush(); }

            @Override public void close() throws IOException { release(); out.close(); }
        };
    }
}
