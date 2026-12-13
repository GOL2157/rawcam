package com.fantstudios.normalcamera;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Crops a finished DNG: the pixels outside the window are removed from the file, and everything that is tied to pixel
 * positions is moved with them (size tags, ActiveArea, default crop, lens shading maps, bad pixel list, distortion).
 * DngCreator only accepts the full sensor size, so this works on the file it wrote.
 */
final class DngCrop {
    private DngCrop() { }

    private static final int WIDTH = 256, LENGTH = 257, BITS = 258, COMPRESSION = 259, STRIPS = 273, SPP = 277, ROWS_PER_STRIP = 278,
            STRIP_BYTES = 279, CROP_ORIGIN = 50719, CROP_SIZE = 50720, ACTIVE = 50829, OPCODES_1 = 51008, OPCODES_2 = 51009,
            OPCODES_3 = 51022;

    interface Window {
        /** {x, y, width, height} inside a frame of w x h with even numbers, or null for the whole frame. */
        int[] in(int w, int h);
    }

    static final class Result {
        byte[] file;
        int width, height;
        String problem;   // null when cropped
    }

    /** The frame the window is measured in is the DNG's ActiveArea. On a problem the input is not changed. */
    static Result apply(byte[] input, Window window) {
        Result r = new Result();
        try {
            byte[] file = input.clone();
            r.problem = crop(file, window, r);
        } catch (RuntimeException e) { r.problem = "unreadable DNG"; }
        catch (OutOfMemoryError e) { r.problem = "out of memory"; }
        return r;
    }

    private static String crop(byte[] file, Window window, Result r) {
        ByteBuffer b = ByteBuffer.wrap(file);
        b.order(file[0] == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        if ((b.getShort(2) & 0xFFFF) != 42) return "not a TIFF";
        int ifd = b.getInt(4);   // DngCreator keeps the raw image in the first IFD
        int width = find(b, ifd, WIDTH), length = find(b, ifd, LENGTH), strips = find(b, ifd, STRIPS),
                stripBytes = find(b, ifd, STRIP_BYTES), perStripAt = find(b, ifd, ROWS_PER_STRIP),
                active = find(b, ifd, ACTIVE), origin = find(b, ifd, CROP_ORIGIN), size = find(b, ifd, CROP_SIZE);
        if (width < 0 || length < 0 || strips < 0 || stripBytes < 0 || perStripAt < 0 || active < 0 || origin < 0 || size < 0)
            return "a size tag is missing";
        int w = get(b, width, 0), h = get(b, length, 0);
        if (number(b, ifd, BITS, 0) != 16 || number(b, ifd, COMPRESSION, 1) != 1 || number(b, ifd, SPP, 1) != 1)
            return "not uncompressed 16-bit";

        int top = get(b, active, 0), left = get(b, active, 1);
        int areaW = get(b, active, 3) - left, areaH = get(b, active, 2) - top;
        if (top < 0 || left < 0 || areaW < 2 || areaH < 2 || left + areaW > w || top + areaH > h) return "bad ActiveArea";
        int[] win = window.in(areaW, areaH);
        if (win == null) return "the window is the whole frame";
        int x0 = win[0], y0 = win[1], cw = win[2], ch = win[3];

        // Move the wanted part of each row to the front of the image data, in place
        int perStrip = Math.min(h, get(b, perStripAt, 0));
        int[] rowAt = new int[h];
        for (int y = 0; y < h; y++) rowAt[y] = get(b, strips, y / perStrip) + (y % perStrip) * w * 2;
        int start = rowAt[0];
        for (int y = 0; y < h; y++)
            if (rowAt[y] < start + (long) y * w * 2 || rowAt[y] + (long) w * 2 > file.length) return "unusual image layout";
        boolean atEnd = file.length - (rowAt[h - 1] + w * 2) < 4;
        if (!atEnd) return "image data is not at the end of the file";

        // Corrections first: they live before the pixels
        String problem = opcodes(file, b, find(b, ifd, OPCODES_1), x0, y0, cw, ch, areaW, areaH);
        if (problem == null) problem = opcodes(file, b, find(b, ifd, OPCODES_2), x0, y0, cw, ch, areaW, areaH);
        if (problem == null) problem = opcodes(file, b, find(b, ifd, OPCODES_3), x0, y0, cw, ch, areaW, areaH);
        if (problem != null) return problem;

        for (int y = 0; y < ch; y++) System.arraycopy(file, rowAt[top + y0 + y] + (left + x0) * 2, file, start + y * cw * 2, cw * 2);

        put(b, width, 0, cw);
        put(b, length, 0, ch);
        put(b, active, 0, 0); put(b, active, 1, 0); put(b, active, 2, ch); put(b, active, 3, cw);
        put(b, origin, 0, 0); put(b, origin, 1, 0);
        put(b, size, 0, cw); put(b, size, 1, ch);
        put(b, perStripAt, 0, ch);
        single(b, strips, start);
        single(b, stripBytes, cw * ch * 2);

        r.file = Arrays.copyOf(file, start + cw * ch * 2);
        r.width = cw;
        r.height = ch;
        return null;
    }

    /** Moves the opcodes that hold positions to the cropped image. An opcode list is always big endian. */
    private static String opcodes(byte[] file, ByteBuffer tiff, int entry, int x0, int y0, int cw, int ch, int areaW, int areaH) {
        if (entry < 0) return null;
        int at = tiff.getInt(entry + 8), total = tiff.getInt(entry + 4);
        ByteBuffer in = ByteBuffer.wrap(Arrays.copyOfRange(file, at, at + total));
        ByteBuffer out = ByteBuffer.wrap(file, at, total).slice();
        int count = in.getInt();
        out.putInt(count);
        for (int n = 0; n < count; n++) {
            int id = in.getInt(), version = in.getInt(), flags = in.getInt(), size = in.getInt(), next = in.position() + size;
            byte[] p = new byte[size];
            in.get(p);
            ByteBuffer q = ByteBuffer.wrap(p);
            if (id == 9) gainMap(q, x0, y0, cw, ch, areaW, areaH);
            else if (id == 1) warp(q, x0, y0, cw, ch, areaW, areaH);
            else if (id == 5) p = badPixels(q, x0, y0, cw, ch);
            else if (id != 4) return "a correction (opcode " + id + ") cannot be cropped";   // 4: constant bad value, no position
            out.putInt(id).putInt(version).putInt(flags).putInt(p.length).put(p);
            in.position(next);
        }
        tiff.putInt(entry + 4, out.position());
        return null;
    }

    /** Same map, same pixels: the origin and spacing are re-expressed in the cropped image's 0..1 coordinates. */
    private static void gainMap(ByteBuffer q, int x0, int y0, int cw, int ch, int areaW, int areaH) {
        int top = q.getInt(0), left = q.getInt(4), bottom = q.getInt(8), right = q.getInt(12);
        int rowPitch = Math.max(1, q.getInt(24)), colPitch = Math.max(1, q.getInt(28));
        q.putInt(0, top >= y0 ? top - y0 : Math.floorMod(top - y0, rowPitch));
        q.putInt(4, left >= x0 ? left - x0 : Math.floorMod(left - x0, colPitch));
        q.putInt(8, Math.max(0, Math.min(ch, bottom - y0)));
        q.putInt(12, Math.max(0, Math.min(cw, right - x0)));
        q.putDouble(40, q.getDouble(40) * areaH / ch);                 // Spacing V, H
        q.putDouble(48, q.getDouble(48) * areaW / cw);
        q.putDouble(56, (q.getDouble(56) * areaH - y0) / ch);          // Origin V, H
        q.putDouble(64, (q.getDouble(64) * areaW - x0) / cw);
    }

    /** WarpRectilinear: the center moves, and the radius unit (center to farthest corner) gets shorter. */
    private static void warp(ByteBuffer q, int x0, int y0, int cw, int ch, int areaW, int areaH) {
        int planes = q.getInt(0), c = 4 + planes * 48;
        double cx = q.getDouble(c) * areaW, cy = q.getDouble(c + 8) * areaH;
        double before = Math.hypot(Math.max(cx, areaW - cx), Math.max(cy, areaH - cy));
        double nx = cx - x0, ny = cy - y0;
        double s = Math.hypot(Math.max(nx, cw - nx), Math.max(ny, ch - ny)) / before;
        for (int p = 0; p < planes; p++) {
            int k = 4 + p * 48;
            for (int i = 1; i < 4; i++) q.putDouble(k + i * 8, q.getDouble(k + i * 8) * Math.pow(s, 2 * i));   // Radial terms
            for (int i = 4; i < 6; i++) q.putDouble(k + i * 8, q.getDouble(k + i * 8) * s);                    // Tangential terms
        }
        q.putDouble(c, nx / cw);
        q.putDouble(c + 8, ny / ch);
    }

    /** FixBadPixelsList: shift the points and rectangles, drop those that were cut off. */
    private static byte[] badPixels(ByteBuffer q, int x0, int y0, int cw, int ch) {
        int phase = q.getInt(), points = q.getInt(), rects = q.getInt(), keptPoints = 0, keptRects = 0;
        ByteBuffer out = ByteBuffer.allocate(q.capacity());
        out.position(12);
        for (int i = 0; i < points; i++) {
            int row = q.getInt() - y0, col = q.getInt() - x0;
            if (row >= 0 && row < ch && col >= 0 && col < cw) { out.putInt(row).putInt(col); keptPoints++; }
        }
        for (int i = 0; i < rects; i++) {
            int t = Math.max(0, q.getInt() - y0), l = Math.max(0, q.getInt() - x0), bt = Math.min(ch, q.getInt() - y0), rt = Math.min(cw, q.getInt() - x0);
            if (t < bt && l < rt) { out.putInt(t).putInt(l).putInt(bt).putInt(rt); keptRects++; }
        }
        out.putInt(0, phase).putInt(4, keptPoints).putInt(8, keptRects);
        return Arrays.copyOf(out.array(), out.position());
    }

    private static int find(ByteBuffer b, int ifd, int tag) {
        int n = b.getShort(ifd) & 0xFFFF;
        for (int i = 0; i < n; i++) if ((b.getShort(ifd + 2 + i * 12) & 0xFFFF) == tag) return ifd + 2 + i * 12;
        return -1;
    }

    /** Position of the i-th value of a SHORT or LONG entry. */
    private static int slot(ByteBuffer b, int e, int i) {
        int each = b.getShort(e + 2) == 3 ? 2 : 4;
        return ((long) each * b.getInt(e + 4) <= 4 ? e + 8 : b.getInt(e + 8)) + i * each;
    }

    private static int get(ByteBuffer b, int e, int i) {
        return b.getShort(e + 2) == 3 ? b.getShort(slot(b, e, i)) & 0xFFFF : b.getInt(slot(b, e, i));
    }

    private static void put(ByteBuffer b, int e, int i, int v) {
        if (b.getShort(e + 2) == 3) b.putShort(slot(b, e, i), (short) v);
        else b.putInt(slot(b, e, i), v);
    }

    /** Turns a strip table into one LONG value held in the entry itself. */
    private static void single(ByteBuffer b, int e, int v) {
        b.putShort(e + 2, (short) 4);
        b.putInt(e + 4, 1);
        b.putInt(e + 8, v);
    }

    private static int number(ByteBuffer b, int ifd, int tag, int otherwise) {
        int e = find(b, ifd, tag);
        return e < 0 ? otherwise : get(b, e, 0);
    }
}
