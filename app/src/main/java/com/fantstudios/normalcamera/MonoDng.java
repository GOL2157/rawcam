package com.fantstudios.normalcamera;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Turns a finished 16-bit Bayer DNG into a one-channel monochrome LinearRaw DNG, in place (both are 16 bits per pixel, so
 * the layout does not move). Each pixel: black level off, lens shading (the DNG's own gain maps), white balance
 * (AsShotNeutral), the two missing colors from the 3x3 neighbours, then the MONO mix of R, G and B.
 */
final class MonoDng {
    private MonoDng() { }

    private static final int WIDTH = 256, LENGTH = 257, BITS = 258, COMPRESSION = 259, PHOTOMETRIC = 262, STRIPS = 273, SPP = 277,
            ROWS_PER_STRIP = 278, CFA_DIM = 33421, CFA_PATTERN = 33422, BLACK_DIM = 50713, BLACK = 50714, WHITE = 50717,
            NEUTRAL = 50728, ACTIVE = 50829, OPCODES_2 = 51009, OPCODES_3 = 51022;
    private static final int CFA = 32803, LINEAR_RAW = 34892;
    /** Tags that only make sense for a color sensor. */
    private static final int[] DROP = {CFA_DIM, CFA_PATTERN, 50710, 50711, 50715, 50716, 50721, 50722, 50723, 50724, 50725, 50726,
            50727, NEUTRAL, 50729, 50733, 50778, 50779, 50964, 50965, 51008, OPCODES_2, 51041};

    /** One lens shading gain map (DNG opcode 9). */
    private static final class Gain {
        int top, left, bottom, right, rowPitch, colPitch, pv, ph;
        double sv, sh, ov, oh;
        float[] map;

        float at(int row, int col, int w, int h) {
            double v = sv > 0 ? ((row + .5) / h - ov) / sv : 0, u = sh > 0 ? ((col + .5) / w - oh) / sh : 0;
            v = Math.max(0, Math.min(pv - 1, v));
            u = Math.max(0, Math.min(ph - 1, u));
            int i = (int) v, j = (int) u, i1 = Math.min(pv - 1, i + 1), j1 = Math.min(ph - 1, j + 1);
            float fv = (float) (v - i), fu = (float) (u - j);
            float a = map[i * ph + j] + (map[i * ph + j1] - map[i * ph + j]) * fu;
            float b = map[i1 * ph + j] + (map[i1 * ph + j1] - map[i1 * ph + j]) * fu;
            return a + (b - a) * fv;
        }
    }

    /**
     * mix: weights of R, G, B. offX, offY: where this image starts in the frame the shading map covers, fullW x fullH its size.
     * Returns null when done, otherwise why the file could not be converted (it is then left as it was).
     */
    static String apply(byte[] file, float[] mix, int offX, int offY, int fullW, int fullH) {
        try { return convert(file, mix, offX, offY, fullW, fullH); }
        catch (RuntimeException e) { return "unreadable DNG"; }
    }

    private static String convert(byte[] file, float[] mix, int offX, int offY, int fullW, int fullH) {
        ByteBuffer b = ByteBuffer.wrap(file);
        b.order(file[0] == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        if ((b.getShort(2) & 0xFFFF) != 42) return "not a TIFF";

        // The raw image is in IFD0 or in one of its SubIFDs
        List<Integer> todo = new ArrayList<>();
        todo.add(b.getInt(4));
        int ifd = 0, first = b.getInt(4);
        for (int k = 0; k < todo.size() && k < 16; k++) {
            int off = todo.get(k);
            if (off <= 0) continue;
            int p = find(b, off, PHOTOMETRIC);
            if (p >= 0 && value(b, p, 0) == CFA) { ifd = off; break; }
            int sub = find(b, off, 330);
            if (sub >= 0) for (int i = 0; i < Math.min(8, b.getInt(sub + 4)); i++) todo.add((int) value(b, sub, i));
        }
        if (ifd == 0) return "no Bayer image";

        int w = (int) number(b, ifd, WIDTH, 0), h = (int) number(b, ifd, LENGTH, 0);
        if (number(b, ifd, BITS, 0) != 16 || number(b, ifd, COMPRESSION, 1) != 1 || number(b, ifd, SPP, 1) != 1 || w < 2 || h < 2)
            return "not uncompressed 16-bit";
        int pattern = find(b, ifd, CFA_PATTERN), dim = find(b, ifd, CFA_DIM);
        if (pattern < 0 || dim < 0 || value(b, dim, 0) != 2 || value(b, dim, 1) != 2) return "not a 2x2 Bayer pattern";
        int[] cfa = new int[4];
        for (int i = 0; i < 4; i++) {
            cfa[i] = (int) value(b, pattern, i);
            if (cfa[i] > 2) return "not an RGB sensor";
        }

        int blackAt = find(b, ifd, BLACK);
        if (blackAt < 0) return "no BlackLevel";
        float[] black = new float[4];
        float blackSum = 0;
        for (int i = 0; i < 4; i++) {
            black[i] = (float) real(b, blackAt, i % b.getInt(blackAt + 4));
            blackSum += black[i];
        }
        int white = (int) number(b, ifd, WHITE, 65535);
        int blackOut = Math.round(blackSum / 4);
        for (float v : black) if (white <= v) return "white level is not above black level";

        // White balance: AsShotNeutral is the camera color of gray
        int neutral = find(b, ifd, NEUTRAL);
        if (neutral < 0) neutral = find(b, first, NEUTRAL);
        float[] wb = {1, 1, 1};
        if (neutral >= 0) {
            double top = 0;
            for (int c = 0; c < 3; c++) top = Math.max(top, real(b, neutral, c));
            for (int c = 0; c < 3; c++) if (real(b, neutral, c) > 0) wb[c] = (float) (top / real(b, neutral, c));
        }

        // Image rows. CFA pattern, black level and shading count from the top left of the active area
        int strips = find(b, ifd, STRIPS);
        if (strips < 0) return "no image data";
        int perStrip = (int) Math.min(h, number(b, ifd, ROWS_PER_STRIP, h));
        int[] rowAt = new int[h];
        for (int y = 0; y < h; y++) {
            rowAt[y] = (int) value(b, strips, y / perStrip) + (y % perStrip) * w * 2;
            if (rowAt[y] < 0 || rowAt[y] + (long) w * 2 > file.length) return "image data is cut short";
        }
        int active = find(b, ifd, ACTIVE);
        int top = active < 0 ? 0 : (int) value(b, active, 0), left = active < 0 ? 0 : (int) value(b, active, 1);
        List<Gain> gains = gainMaps(file, b, find(b, ifd, OPCODES_2));

        // 3x3 weights for each of the four places in the Bayer pattern
        float[][] kernel = new float[4][9];
        for (int at = 0; at < 4; at++) {
            int[] color = new int[9], count = new int[3];
            for (int k = 0; k < 9; k++) {
                color[k] = cfa[((at / 2 + k / 3 + 1) & 1) * 2 + ((at % 2 + k % 3 + 1) & 1)];
                if (k != 4) count[color[k]]++;
            }
            int own = color[4];
            for (int k = 0; k < 9; k++) kernel[at][k] = k == 4 ? mix[own] : color[k] == own ? 0 : mix[color[k]] / count[color[k]];
        }

        // Three rows of prepared samples are kept, because the image is overwritten as we go
        float[][] ring = new float[3][w];
        load(b, rowAt[0], ring[0], 0, w, top, left, cfa, black, white, wb, gains, offX, offY, fullW, fullH);
        load(b, rowAt[1], ring[1], 1, w, top, left, cfa, black, white, wb, gains, offX, offY, fullW, fullH);
        for (int y = 0; y < h; y++) {
            if (y > 0 && y + 1 < h) load(b, rowAt[y + 1], ring[(y + 1) % 3], y + 1, w, top, left, cfa, black, white, wb, gains, offX, offY, fullW, fullH);
            float[] up = ring[(y == 0 ? 1 : y - 1) % 3], mid = ring[y % 3], down = ring[(y == h - 1 ? h - 2 : y + 1) % 3];
            int row = ((y - top) & 1) * 2;
            for (int x = 0; x < w; x++) {
                int l = x == 0 ? 1 : x - 1, r = x == w - 1 ? w - 2 : x + 1;
                float[] k = kernel[row + ((x - left) & 1)];
                float v = k[0] * up[l] + k[1] * up[x] + k[2] * up[r] + k[3] * mid[l] + k[4] * mid[x] + k[5] * mid[r]
                        + k[6] * down[l] + k[7] * down[x] + k[8] * down[r];
                int out = Math.round(blackOut + v * (white - blackOut));
                b.putShort(rowAt[y] + x * 2, (short) Math.max(0, Math.min(white, out)));
            }
        }

        retag(b, ifd, blackOut);
        if (first != ifd) retag(b, first, -1);
        return null;
    }

    /** One row as white balanced values where 0 = black and 1 = white. Below black stays negative so noise is not biased. */
    private static void load(ByteBuffer b, int at, float[] to, int y, int w, int top, int left, int[] cfa, float[] black, int white,
                             float[] wb, List<Gain> gains, int offX, int offY, int fullW, int fullH) {
        int gy = y + offY - top;
        for (int x = 0; x < w; x++) {
            int place = ((y - top) & 1) * 2 + ((x - left) & 1);
            float v = ((b.getShort(at + x * 2) & 0xFFFF) - black[place]) / (white - black[place]);
            int gx = x + offX - left;
            for (Gain g : gains)
                if (gy >= g.top && gy < g.bottom && gx >= g.left && gx < g.right && (gy - g.top) % g.rowPitch == 0 && (gx - g.left) % g.colPitch == 0)
                    v *= g.at(gy, gx, fullW, fullH);
            to[x] = Math.min(1f, Math.min(1f, v) * wb[cfa[place]]);
        }
    }

    /** The gain maps of an opcode list. The list is always big endian, whatever the file is. */
    private static List<Gain> gainMaps(byte[] file, ByteBuffer b, int entry) {
        List<Gain> out = new ArrayList<>();
        if (entry < 0) return out;
        ByteBuffer o = ByteBuffer.wrap(file, b.getInt(entry + 8), b.getInt(entry + 4)).slice();
        for (int n = o.getInt(); n > 0; n--) {
            int id = o.getInt();
            o.getInt();                       // DNG version
            o.getInt();                       // Flags
            int size = o.getInt(), next = o.position() + size;
            if (id == 9) {
                Gain g = new Gain();
                g.top = o.getInt(); g.left = o.getInt(); g.bottom = o.getInt(); g.right = o.getInt();
                o.getInt(); o.getInt();       // Plane, planes
                g.rowPitch = Math.max(1, o.getInt()); g.colPitch = Math.max(1, o.getInt());
                g.pv = o.getInt(); g.ph = o.getInt();
                g.sv = o.getDouble(); g.sh = o.getDouble(); g.ov = o.getDouble(); g.oh = o.getDouble();
                int planes = o.getInt();
                g.map = new float[g.pv * g.ph];
                for (int i = 0; i < g.map.length; i++) {
                    g.map[i] = o.getFloat();
                    for (int p = 1; p < planes; p++) o.getFloat();
                }
                out.add(g);
            }
            o.position(next);
        }
        return out;
    }

    /** Removes the color tags and, for the raw image (black >= 0), declares one LinearRaw channel. The IFD only gets shorter. */
    private static void retag(ByteBuffer b, int ifd, int black) {
        int n = b.getShort(ifd) & 0xFFFF, next = b.getInt(ifd + 2 + n * 12), kept = 0;
        byte[] entry = new byte[12];
        for (int i = 0; i < n; i++) {
            int e = ifd + 2 + i * 12, tag = b.getShort(e) & 0xFFFF;
            boolean drop = false;
            for (int d : DROP) drop |= d == tag;
            // A distortion correction with one set of numbers per color cannot apply to one channel
            if (tag == OPCODES_3) drop = !onePlane(b, e);
            if (drop) continue;
            if (black >= 0) {
                if (tag == PHOTOMETRIC) put(b, e + 8, b.getShort(e + 2), LINEAR_RAW);
                else if (tag == BLACK_DIM) { b.putShort(e + 8, (short) 1); b.putShort(e + 10, (short) 1); }
                else if (tag == BLACK) {
                    int type = b.getShort(e + 2) & 0xFFFF, at = size(type) <= 4 ? e + 8 : dataAt(b, e);
                    b.putInt(e + 4, 1);
                    put(b, at, type, black);
                }
            }
            int to = ifd + 2 + kept++ * 12;
            for (int k = 0; k < 12; k++) entry[k] = b.get(e + k);
            for (int k = 0; k < 12; k++) b.put(to + k, entry[k]);
        }
        b.putShort(ifd, (short) kept);
        b.putInt(ifd + 2 + kept * 12, next);
    }

    private static boolean onePlane(ByteBuffer b, int e) {
        ByteBuffer o = ByteBuffer.wrap(b.array(), b.getInt(e + 8), b.getInt(e + 4)).slice();
        for (int n = o.getInt(); n > 0; n--) {
            int id = o.getInt();
            o.getInt();
            o.getInt();
            int size = o.getInt(), next = o.position() + size;
            if ((id == 1 || id == 2) && o.getInt() != 1) return false;   // WarpRectilinear / WarpFisheye: number of planes
            o.position(next);
        }
        return true;
    }

    private static void put(ByteBuffer b, int at, int type, int v) {
        if (type == 3) b.putShort(at, (short) v);
        else if (type == 5 || type == 10) { b.putInt(at, v); b.putInt(at + 4, 1); }
        else b.putInt(at, v);
    }

    private static int find(ByteBuffer b, int ifd, int tag) {
        int n = b.getShort(ifd) & 0xFFFF;
        for (int i = 0; i < n; i++) if ((b.getShort(ifd + 2 + i * 12) & 0xFFFF) == tag) return ifd + 2 + i * 12;
        return -1;
    }

    private static int size(int type) {
        return type == 3 || type == 8 ? 2 : type == 4 || type == 9 || type == 11 ? 4 : type == 5 || type == 10 || type == 12 ? 8 : 1;
    }

    private static int dataAt(ByteBuffer b, int e) {
        long total = (long) size(b.getShort(e + 2) & 0xFFFF) * b.getInt(e + 4);
        return total <= 4 ? e + 8 : b.getInt(e + 8);
    }

    private static double real(ByteBuffer b, int e, int i) {
        int type = b.getShort(e + 2) & 0xFFFF, at = dataAt(b, e) + i * size(type);
        switch (type) {
            case 3: return b.getShort(at) & 0xFFFF;
            case 4: return b.getInt(at) & 0xFFFFFFFFL;
            case 5: return (b.getInt(at) & 0xFFFFFFFFL) / (double) Math.max(1, b.getInt(at + 4) & 0xFFFFFFFFL);
            default: return b.get(at) & 0xFF;
        }
    }

    private static long value(ByteBuffer b, int e, int i) { return (long) real(b, e, i); }

    private static long number(ByteBuffer b, int ifd, int tag, long otherwise) {
        int e = find(b, ifd, tag);
        return e < 0 ? otherwise : value(b, e, 0);
    }
}
