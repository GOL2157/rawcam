package com.joshua.rawcam;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Rewrites tags of a finished DNG in place: BlackLevel, WhiteLevel and the image size / crop tags.
 * Only the tag values change. The raw pixel data is never touched.
 */
final class DngPatch {
    private DngPatch() { }

    private static final int PHOTOMETRIC = 262, WIDTH = 256, LENGTH = 257, SUB_IFDS = 330;
    private static final int BLACK = 50714, WHITE = 50717, ACTIVE = 50829, CROP_ORIGIN = 50719, CROP_SIZE = 50720;
    private static final int CFA = 32803, LINEAR_RAW = 34892;

    private static final class Ifd {
        int entries;       // Offset of the first entry
        int count;
        int find(ByteBuffer b, int tag) {
            for (int i = 0; i < count; i++) if ((b.getShort(entries + i * 12) & 0xFFFF) == tag) return entries + i * 12;
            return -1;
        }
    }

    /**
     * black / white: new levels, or -1 to leave them. cropW / cropH: the size of the new image, or 0 when it was not cropped.
     * Returns null when everything asked for was written, otherwise a short note on what was missing.
     */
    static String apply(byte[] file, int black, int white, int cropW, int cropH) {
        if (file == null || file.length < 16) return "not a DNG";
        ByteBuffer b = ByteBuffer.wrap(file);
        if (file[0] == 'I' && file[1] == 'I') b.order(ByteOrder.LITTLE_ENDIAN);
        else if (file[0] == 'M' && file[1] == 'M') b.order(ByteOrder.BIG_ENDIAN);
        else return "not a TIFF";
        if ((b.getShort(2) & 0xFFFF) != 42) return "not a TIFF";

        List<Ifd> all = new ArrayList<>();
        List<Ifd> raw = new ArrayList<>();
        List<Integer> todo = new ArrayList<>();
        List<Integer> seen = new ArrayList<>();
        todo.add(b.getInt(4));
        while (!todo.isEmpty() && seen.size() < 16) {
            int off = todo.remove(0);
            if (off <= 0 || off + 2 > file.length || seen.contains(off)) continue;
            seen.add(off);
            Ifd d = new Ifd();
            d.count = b.getShort(off) & 0xFFFF;
            d.entries = off + 2;
            if (d.entries + d.count * 12 + 4 > file.length) continue;
            all.add(d);
            int p = d.find(b, PHOTOMETRIC);
            int photo = p >= 0 ? (int) readValue(b, p, 0) : -1;
            if (photo == CFA || photo == LINEAR_RAW) raw.add(d);
            int sub = d.find(b, SUB_IFDS);
            if (sub >= 0) {
                int n = b.getInt(sub + 4);
                for (int i = 0; i < n && i < 8; i++) todo.add((int) readValue(b, sub, i));
            }
            todo.add(b.getInt(d.entries + d.count * 12));   // Next IFD
        }
        if (raw.isEmpty() && cropW > 0) return "no raw image in the DNG";

        StringBuilder missing = new StringBuilder();
        // The level and crop tags go wherever the file keeps them. The image size only in the raw image itself
        if (black >= 0) fillAll(b, all, BLACK, black, missing, "BlackLevel");
        if (white >= 0) fillAll(b, all, WHITE, white, missing, "WhiteLevel");
        if (cropW > 0 && cropH > 0) {
            setAll(b, raw, WIDTH, new long[]{cropW}, missing, "ImageWidth");
            setAll(b, raw, LENGTH, new long[]{cropH}, missing, "ImageLength");
            setAll(b, all, ACTIVE, new long[]{0, 0, cropH, cropW}, missing, "ActiveArea");
            setAll(b, all, CROP_ORIGIN, new long[]{0, 0}, missing, "DefaultCropOrigin");
            setAll(b, all, CROP_SIZE, new long[]{cropW, cropH}, missing, "DefaultCropSize");
        }
        return missing.length() == 0 ? null : missing.toString().trim();
    }

    private static int typeSize(int type) {
        switch (type) {
            case 1: case 2: case 6: case 7: return 1;
            case 3: case 8: return 2;
            case 4: case 9: case 11: return 4;
            case 5: case 10: case 12: return 8;
            default: return 0;
        }
    }

    /** Where the data of an entry starts: inside the entry when it fits in 4 bytes, otherwise at the offset it holds. */
    private static int dataAt(ByteBuffer b, int entry) {
        int type = b.getShort(entry + 2) & 0xFFFF;
        long count = b.getInt(entry + 4) & 0xFFFFFFFFL;
        long size = typeSize(type) * count;
        return size <= 4 ? entry + 8 : b.getInt(entry + 8);
    }

    /** The i-th value of an entry as a whole number (a rational is divided). */
    private static long readValue(ByteBuffer b, int entry, int i) {
        int type = b.getShort(entry + 2) & 0xFFFF;
        int at = dataAt(b, entry) + i * typeSize(type);
        switch (type) {
            case 3: return b.getShort(at) & 0xFFFF;
            case 4: return b.getInt(at) & 0xFFFFFFFFL;
            case 1: return b.get(at) & 0xFF;
            case 5: { long n = b.getInt(at) & 0xFFFFFFFFL, d = b.getInt(at + 4) & 0xFFFFFFFFL; return d == 0 ? 0 : n / d; }
            default: return 0;
        }
    }

    /** Writes one value into every slot of a tag (BlackLevel has one per color of the pattern), in every IFD that has the tag. */
    private static void fillAll(ByteBuffer b, List<Ifd> ifds, int tag, long v, StringBuilder missing, String name) {
        boolean found = false;
        for (Ifd d : ifds) {
            int e = d.find(b, tag);
            if (e < 0) continue;
            found = true;
            long[] vals = new long[b.getInt(e + 4)];
            java.util.Arrays.fill(vals, v);
            set(b, e, vals, missing, name);
        }
        if (!found) missing.append(name).append(" missing. ");
    }

    private static void setAll(ByteBuffer b, List<Ifd> ifds, int tag, long[] vals, StringBuilder missing, String name) {
        boolean found = false;
        for (Ifd d : ifds) {
            int e = d.find(b, tag);
            if (e < 0) continue;
            found = true;
            set(b, e, vals, missing, name);
        }
        if (!found) missing.append(name).append(" missing. ");
    }

    /** Writes values into a tag that is already in the file. The type and the count stay as they were. */
    private static void set(ByteBuffer b, int e, long[] vals, StringBuilder missing, String name) {
        int type = b.getShort(e + 2) & 0xFFFF;
        int count = b.getInt(e + 4);
        if (count != vals.length || typeSize(type) == 0) { missing.append(name).append(" has another layout. "); return; }
        int at = dataAt(b, e);
        for (int i = 0; i < count; i++) {
            long v = vals[i];
            int p = at + i * typeSize(type);
            switch (type) {
                case 3: if (v > 0xFFFF) { missing.append(name).append(" does not fit 16 bits. "); return; } b.putShort(p, (short) v); break;
                case 4: b.putInt(p, (int) v); break;
                case 5: b.putInt(p, (int) v); b.putInt(p + 4, 1); break;
                default: missing.append(name).append(" has an unusual type. "); return;
            }
        }
    }
}
