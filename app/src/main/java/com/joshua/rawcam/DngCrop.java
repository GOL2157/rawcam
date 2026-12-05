package com.joshua.rawcam;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Crop zoom for DNG: narrows the DefaultCrop tags. All sensor data stays in the file. */
final class DngCrop {
    private static final int SUB_IFDS = 330, ORIGIN = 50719, SIZE = 50720;

    static void apply(byte[] dng, double zoom) {
        if (zoom <= 1.01) return;
        ByteBuffer b = ByteBuffer.wrap(dng);
        b.order(dng[0] == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        walk(b, b.getInt(4), zoom, 0);
    }

    private static void walk(ByteBuffer b, int ifd, double zoom, int depth) {
        if (ifd <= 0 || ifd + 2 > b.limit() || depth > 4) return;
        int count = b.getShort(ifd) & 0xFFFF;
        int origin = -1, size = -1;
        for (int i = 0; i < count; i++) {
            int entry = ifd + 2 + i * 12;
            int tag = b.getShort(entry) & 0xFFFF;
            if (tag == ORIGIN) origin = entry;
            if (tag == SIZE) size = entry;
            if (tag == SUB_IFDS) {
                int n = b.getInt(entry + 4);
                for (int k = 0; k < n; k++)
                    walk(b, n == 1 ? b.getInt(entry + 8) : b.getInt(b.getInt(entry + 8) + 4 * k), zoom, depth + 1);
            }
        }
        if (origin >= 0 && size >= 0) {
            for (int axis = 0; axis < 2; axis++) {
                double start = read(b, origin, axis), length = read(b, size, axis);
                double cropped = Math.floor(length / zoom / 2) * 2;
                write(b, size, axis, cropped);
                write(b, origin, axis, start + Math.floor((length - cropped) / 4) * 2);
            }
        }
        walk(b, b.getInt(ifd + 2 + count * 12), zoom, depth + 1);
    }

    /** Position of one of the two values; small values are stored inside the entry itself. */
    private static int at(ByteBuffer b, int entry, int index) {
        int type = b.getShort(entry + 2);
        int width = type == 3 ? 2 : type == 4 ? 4 : 8;
        return (width * 2 <= 4 ? entry + 8 : b.getInt(entry + 8)) + index * width;
    }

    private static double read(ByteBuffer b, int entry, int index) {
        int type = b.getShort(entry + 2), p = at(b, entry, index);
        if (type == 3) return b.getShort(p) & 0xFFFF;
        if (type == 4) return b.getInt(p);
        return (double) b.getInt(p) / b.getInt(p + 4);
    }

    private static void write(ByteBuffer b, int entry, int index, double v) {
        int type = b.getShort(entry + 2), p = at(b, entry, index);
        if (type == 3) b.putShort(p, (short) v);
        else if (type == 4) b.putInt(p, (int) v);
        else { b.putInt(p, (int) v); b.putInt(p + 4, 1); }
    }
}
