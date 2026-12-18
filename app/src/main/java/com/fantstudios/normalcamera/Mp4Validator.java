package com.fantstudios.normalcamera;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * Reads a finished MP4 back and says what it really contains. Nothing here is assumed from what the recorder asked for:
 * a tag that is missing shows as FAIL, one that cannot be read shows as NOT VERIFIED.
 */
class Mp4Validator {
    private Mp4Validator() { }

    static void validate(Context ctx, Uri uri, RecordingStatusModel r, int expectW, int expectH, int expectFps, boolean eightBit) {
        r.section("FILE CHECK (read back from the MP4)");
        MediaExtractor ex = new MediaExtractor();
        ParcelFileDescriptor pfd = null;
        try {
            pfd = ctx.getContentResolver().openFileDescriptor(uri, "r");
            if (pfd == null) { r.add(RecordingStatusModel.Level.NV, "The file could not be opened for checking"); return; }
            ex.setDataSource(pfd.getFileDescriptor());
            int track = -1;
            MediaFormat f = null;
            for (int i = 0; i < ex.getTrackCount() && track < 0; i++) {
                MediaFormat t = ex.getTrackFormat(i);
                String m = t.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("video/")) { track = i; f = t; }
            }
            if (f == null) { r.add(RecordingStatusModel.Level.FAIL, "No video track in the file"); return; }
            String mime = f.getString(MediaFormat.KEY_MIME);
            r.add(MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime) ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.FAIL, "Codec: " + mime);
            int w = f.containsKey(MediaFormat.KEY_WIDTH) ? f.getInteger(MediaFormat.KEY_WIDTH) : 0, h = f.containsKey(MediaFormat.KEY_HEIGHT) ? f.getInteger(MediaFormat.KEY_HEIGHT) : 0;
            r.add(w == expectW && h == expectH ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.FAIL, "Size in the file: " + w + "x" + h);

            // The container's own colour tags
            tag(r, "Container colour standard", f, MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709, "BT.709");
            tag(r, "Container transfer", f, MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO, "BT.709 / SDR video");
            tag(r, "Container range", f, MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED, "limited");

            // The HEVC bitstream's own description of itself
            sps(r, f.getByteBuffer("csd-0"), eightBit);

            // The samples
            ex.selectTrack(track);
            long count = 0, first = -1, last = 0;
            do {
                long t = ex.getSampleTime();
                if (t < 0) break;
                if (first < 0) first = t;
                last = t;
                count++;
            } while (ex.advance());
            r.info("Samples in the file: " + count);
            if (count > 1 && last > first) {
                double secs = (last - first) / 1e6;
                r.info(String.format(Locale.US, "Frame rate in the file: %.2f fps (asked for %d)", (count - 1) / secs, expectFps));
            }
        } catch (Throwable t) {
            r.add(RecordingStatusModel.Level.NV, "The file could not be fully read back: " + t);
        } finally {
            ex.release();
            try { if (pfd != null) pfd.close(); } catch (Throwable ignored) { }
        }
    }

    private static void tag(RecordingStatusModel r, String name, MediaFormat f, String key, int expected, String label) {
        if (!f.containsKey(key)) { r.add(RecordingStatusModel.Level.NV, name + ": not exposed by the container reader"); return; }
        int v = f.getInteger(key);
        r.add(v == expected ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.FAIL, name + ": " + (v == expected ? label : "code " + v + " (expected " + label + ")"));
    }

    // ---------- HEVC sequence parameter set ----------

    private static void sps(RecordingStatusModel r, ByteBuffer csd, boolean eightBit) {
        if (csd == null) { r.add(RecordingStatusModel.Level.NV, "Bitstream: no codec configuration found to read"); return; }
        byte[] all = new byte[csd.remaining()];
        csd.duplicate().get(all);
        byte[] nal = findSps(all);
        if (nal == null) { r.add(RecordingStatusModel.Level.NV, "Bitstream: no SPS found in the configuration"); return; }
        try {
            Bits b = new Bits(unescape(nal, 2));
            b.skip(4);                              // vps id
            int maxSub = b.u(3);
            b.skip(1);
            b.skip(2 + 1);                          // profile space, tier
            int profile = b.u(5);
            b.skip(32 + 4 + 43 + 1);                // compatibility flags, source flags, reserved
            b.skip(8);                              // level
            boolean[] subProfile = new boolean[8], subLevel = new boolean[8];
            for (int i = 0; i < maxSub; i++) { subProfile[i] = b.u(1) == 1; subLevel[i] = b.u(1) == 1; }
            if (maxSub > 0) for (int i = maxSub; i < 8; i++) b.skip(2);
            for (int i = 0; i < maxSub; i++) { if (subProfile[i]) b.skip(88); if (subLevel[i]) b.skip(8); }
            b.ue();                                 // sps id
            int chroma = b.ue();
            if (chroma == 3) b.skip(1);
            b.ue(); b.ue();                         // width, height
            if (b.u(1) == 1) { b.ue(); b.ue(); b.ue(); b.ue(); }   // conformance window
            int bitLuma = b.ue() + 8, bitChroma = b.ue() + 8;
            int pocBits = b.ue() + 4;
            boolean ordering = b.u(1) == 1;
            for (int i = ordering ? 0 : maxSub; i <= maxSub; i++) { b.ue(); b.ue(); b.ue(); }
            b.ue(); b.ue(); b.ue(); b.ue(); b.ue(); b.ue();
            if (b.u(1) == 1 && b.u(1) == 1) scalingLists(b);
            b.skip(2);                              // amp, sao
            if (b.u(1) == 1) { b.skip(8); b.ue(); b.ue(); b.skip(1); }   // pcm
            int sets = b.ue();
            int[] deltas = new int[Math.max(1, sets)];
            for (int i = 0; i < sets; i++) deltas[i] = refPicSet(b, i, deltas);
            if (b.u(1) == 1) { int n = b.ue(); for (int i = 0; i < n; i++) { b.skip(pocBits); b.skip(1); } }
            b.skip(2);                              // temporal mvp, strong intra smoothing

            final int wantProfile = eightBit ? 1 : 2, wantBits = eightBit ? 8 : 10;
            final String wantName = eightBit ? "Main" : "Main10";
            r.add(profile == wantProfile ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.FAIL, "Bitstream profile: " + (profile == wantProfile ? wantName : "profile " + profile + " (expected " + wantName + ")"));
            boolean ten = bitLuma == wantBits && bitChroma == wantBits;
            r.add(ten ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.FAIL, "Bitstream bit depth: " + bitLuma + " luma, " + bitChroma + " chroma" + (ten ? "" : " (expected " + wantBits + ")"));

            if (b.u(1) == 0) { r.add(RecordingStatusModel.Level.FAIL, "Bitstream colour tags: no VUI, so nothing is signalled"); return; }
            if (b.u(1) == 1 && b.u(8) == 255) b.skip(32);   // aspect ratio
            if (b.u(1) == 1) b.skip(1);                      // overscan
            if (b.u(1) == 0) { r.add(RecordingStatusModel.Level.FAIL, "Bitstream colour tags: the video signal type is not signalled"); return; }
            b.skip(3);
            int full = b.u(1);
            r.add(full == 0 ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.FAIL, "Bitstream range: " + (full == 0 ? "limited" : "full (expected limited)"));
            if (b.u(1) == 0) { r.add(RecordingStatusModel.Level.FAIL, "Bitstream colour description: primaries, transfer and matrix are not signalled"); return; }
            int prim = b.u(8), trans = b.u(8), matrix = b.u(8);
            r.add(prim == 1 ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.FAIL, "Bitstream primaries: " + (prim == 1 ? "BT.709" : "code " + prim + " (expected 1, BT.709)"));
            r.add(trans == 1 ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.FAIL, "Bitstream transfer: " + (trans == 1 ? "BT.709" : "code " + trans + " (expected 1, BT.709)"));
            r.add(matrix == 1 ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.FAIL, "Bitstream matrix: " + (matrix == 1 ? "BT.709" : "code " + matrix + " (expected 1, BT.709)"));
        } catch (Throwable t) {
            r.add(RecordingStatusModel.Level.NV, "Bitstream: the SPS could not be read (" + t.getMessage() + ")");
        }
    }

    private static void scalingLists(Bits b) {
        for (int size = 0; size < 4; size++) {
            for (int m = 0; m < 6; m += size == 3 ? 3 : 1) {
                if (b.u(1) == 0) { b.ue(); continue; }
                int coefs = Math.min(64, 1 << (4 + (size << 1)));
                if (size > 1) b.se();
                for (int i = 0; i < coefs; i++) b.se();
            }
        }
    }

    /** Reads one short-term reference picture set; returns how many delta POCs it holds. */
    private static int refPicSet(Bits b, int idx, int[] deltas) {
        boolean inter = idx != 0 && b.u(1) == 1;
        if (inter) {
            b.skip(1);       // delta_rps_sign
            b.ue();          // abs_delta_rps_minus1
            int ref = deltas[idx - 1], kept = 0;
            for (int j = 0; j <= ref; j++) {
                boolean used = b.u(1) == 1;
                boolean useDelta = used || b.u(1) == 1;
                if (useDelta) kept++;
            }
            return kept;
        }
        int neg = b.ue(), pos = b.ue();
        for (int i = 0; i < neg + pos; i++) { b.ue(); b.skip(1); }
        return neg + pos;
    }

    /** The SPS NAL unit (type 33) inside an Annex B configuration, header included. */
    private static byte[] findSps(byte[] d) {
        int i = 0;
        while (i + 3 < d.length) {
            int start = -1;
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) start = i + 3;
            else if (i + 4 < d.length && d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 0 && d[i + 3] == 1) start = i + 4;
            if (start < 0) { i++; continue; }
            int end = start;
            while (end + 2 < d.length && !(d[end] == 0 && d[end + 1] == 0 && (d[end + 2] == 1 || (d[end + 2] == 0 && end + 3 < d.length && d[end + 3] == 1)))) end++;
            if (end + 2 >= d.length) end = d.length;
            if (start < d.length && ((d[start] >> 1) & 0x3f) == 33) {
                byte[] out = new byte[end - start];
                System.arraycopy(d, start, out, 0, out.length);
                return out;
            }
            i = Math.max(end, i + 1);
        }
        return null;
    }

    /** Drops the 0x03 emulation-prevention bytes and the NAL header. */
    private static byte[] unescape(byte[] nal, int header) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int zeros = 0;
        for (int i = header; i < nal.length; i++) {
            int v = nal[i] & 0xff;
            if (zeros >= 2 && v == 3) { zeros = 0; continue; }
            o.write(v);
            zeros = v == 0 ? zeros + 1 : 0;
        }
        return o.toByteArray();
    }

    private static final class Bits {
        private final byte[] d;
        private int pos;
        Bits(byte[] d) { this.d = d; }
        int u(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) {
                if (pos >> 3 >= d.length) throw new IllegalStateException("ran out of data");
                v = (v << 1) | ((d[pos >> 3] >> (7 - (pos & 7))) & 1);
                pos++;
            }
            return v;
        }
        void skip(int n) { pos += n; if (pos >> 3 > d.length) throw new IllegalStateException("ran out of data"); }
        int ue() {
            int zeros = 0;
            while (u(1) == 0) { if (++zeros > 31) throw new IllegalStateException("bad number"); }
            return zeros == 0 ? 0 : (int) (((1L << zeros) - 1) + (zeros >= 31 ? 0 : u(zeros)));
        }
        int se() { int k = ue(); return (k & 1) == 1 ? (k + 1) / 2 : -(k / 2); }
    }
}
