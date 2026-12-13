package com.fantstudios.normalcamera;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;

/**
 * Reads shutter time, ISO and orientation from a DNG (or any TIFF-based file) without loading it.
 * The tags are searched in every directory of the file (main, Exif, sub-directories), because cameras and
 * writers do not agree on where they put them, and Android's ExifInterface only looks in the Exif directory.
 * Only a few kilobytes are read, however big the file is.
 */
final class DngInfo {
    private DngInfo() { }

    static final class Info {
        double exposure;       // Seconds, 0 = not found
        int iso;               // 0 = not found
        int orientation = 1;   // EXIF orientation of the main image, 1 = upright

        /** Clockwise quarter turns, in degrees, that make the stored pixels upright. Mirrored files are left as they are. */
        int degrees() { return orientation == 6 ? 90 : orientation == 3 ? 180 : orientation == 8 ? 270 : 0; }
    }

    private static final int ORIENTATION = 0x0112, SUB_IFDS = 0x014A, EXPOSURE = 0x829A, EXIF_IFD = 0x8769, ISO = 0x8827, ISO_SPEED = 0x8833;

    /** Returns what was found (fields keep their "not found" values otherwise), or null if this is not a TIFF-based file. */
    static Info read(FileChannel ch) throws IOException {
        ByteBuffer head = fill(ch, 0, 8);
        if (head == null) return null;
        if (head.get(0) == 'I' && head.get(1) == 'I') head.order(ByteOrder.LITTLE_ENDIAN);
        else if (head.get(0) == 'M' && head.get(1) == 'M') head.order(ByteOrder.BIG_ENDIAN);
        else return null;
        if ((head.getShort(2) & 0xFFFF) != 42) return null;
        ByteOrder order = head.order();
        long size = ch.size();

        Info info = new Info();
        boolean gotOrientation = false;
        ArrayDeque<Long> todo = new ArrayDeque<>();
        Set<Long> seen = new HashSet<>();
        todo.add(head.getInt(4) & 0xFFFFFFFFL);
        boolean first = true;
        while (!todo.isEmpty() && seen.size() < 32) {
            long off = todo.poll();
            if (off < 8 || off + 2 > size || !seen.add(off)) continue;
            ByteBuffer n = fill(ch, off, 2);
            if (n == null) continue;
            int count = n.order(order).getShort(0) & 0xFFFF;
            if (count == 0 || count > 1024) continue;
            ByteBuffer e = fill(ch, off + 2, count * 12 + 4);
            if (e == null) continue;
            e.order(order);
            for (int i = 0; i < count; i++) {
                int at = i * 12, tag = e.getShort(at) & 0xFFFF, type = e.getShort(at + 2) & 0xFFFF;
                long cnt = e.getInt(at + 4) & 0xFFFFFFFFL;
                switch (tag) {
                    case ORIENTATION:
                        if (first && !gotOrientation && cnt >= 1) { info.orientation = (int) number(ch, order, e, at, type, 0, size); gotOrientation = true; }
                        break;
                    case EXPOSURE:
                        if (info.exposure <= 0 && cnt >= 1 && type == 5) {
                            ByteBuffer r = fill(ch, e.getInt(at + 8) & 0xFFFFFFFFL, 8);
                            if (r != null) {
                                r.order(order);
                                long num = r.getInt(0) & 0xFFFFFFFFL, den = r.getInt(4) & 0xFFFFFFFFL;
                                if (den != 0) info.exposure = (double) num / den;
                            }
                        }
                        break;
                    case ISO:
                    case ISO_SPEED:
                        if (info.iso <= 0 && cnt >= 1) info.iso = (int) number(ch, order, e, at, type, 0, size);
                        break;
                    case EXIF_IFD:
                        todo.add(e.getInt(at + 8) & 0xFFFFFFFFL);
                        break;
                    case SUB_IFDS:
                        for (int k = 0; k < cnt && k < 8; k++) todo.add(number(ch, order, e, at, type, k, size));
                        break;
                    default:
                }
            }
            todo.add(e.getInt(count * 12) & 0xFFFFFFFFL);   // The next directory in the chain
            first = false;
        }
        return info;
    }

    /** The k-th value of an entry as a whole number (SHORT, LONG or BYTE). Values wider than 4 bytes sit elsewhere in the file. */
    private static long number(FileChannel ch, ByteOrder order, ByteBuffer e, int at, int type, int k, long size) throws IOException {
        int w = type == 3 ? 2 : type == 4 ? 4 : type == 1 ? 1 : 0;
        if (w == 0) return 0;
        long count = e.getInt(at + 4) & 0xFFFFFFFFL;
        ByteBuffer src;
        int pos;
        if (w * count <= 4) { src = e; pos = at + 8 + k * w; }
        else {
            src = fill(ch, (e.getInt(at + 8) & 0xFFFFFFFFL) + (long) k * w, w);
            if (src == null) return 0;
            src.order(order);
            pos = 0;
        }
        return w == 2 ? src.getShort(pos) & 0xFFFF : w == 4 ? src.getInt(pos) & 0xFFFFFFFFL : src.get(pos) & 0xFF;
    }

    private static ByteBuffer fill(FileChannel ch, long at, int len) throws IOException {
        if (at < 0 || at + len > ch.size()) return null;
        ByteBuffer b = ByteBuffer.allocate(len);
        long p = at;
        while (b.hasRemaining()) {
            int r = ch.read(b, p);
            if (r < 0) return null;
            p += r;
        }
        return b;
    }
}
