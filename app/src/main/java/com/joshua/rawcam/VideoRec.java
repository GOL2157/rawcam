package com.joshua.rawcam;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.DngCreator;
import android.hardware.camera2.TotalCaptureResult;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.Image;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.os.SystemClock;
import android.util.Size;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Locale;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Records RAW video as a folder of numbered frames plus a separate WAV (32-bit float, unprocessed microphone).
 *
 * While recording, every core packs frames to the sensor's own bit depth (10 bit for white level 1023, 12 bit for 4095 ...)
 * and writes them out; frames wait in a RAM buffer of adjustable size. After recording, each frame is turned into a DNG
 * whose BitsPerSample, white level and black level match the packed data.
 */
final class VideoRec {
    interface Show { void show(Image img); }

    final File dir;
    final int fps;
    final long frameNs;
    final int bits;                     // Bit depth of the stored samples
    private final boolean hw;           // Frames arrive already packed by the camera hardware (RAW10 / RAW12)
    private final CameraCharacteristics chars;
    private final int orientation;
    private final Show show;
    private final long ramBytes;
    private final Object lock = new Object();
    private final TreeMap<Long, Image> images = new TreeMap<>();
    private final TreeMap<Long, TotalCaptureResult> results = new TreeMap<>();
    static final int THREADS = Math.max(2, Runtime.getRuntime().availableProcessors());
    private final ExecutorService writers = Executors.newFixedThreadPool(THREADS);
    private final ConcurrentHashMap<Integer, TotalCaptureResult> kept = new ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentLinkedQueue<ByteBuffer> free = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private int allocated, maxBuffers;
    private long lastShow, t0 = -1, firstTs = -1;
    private int lastSlot = -1;
    private final boolean realtimeClock;
    volatile boolean open = true;
    volatile int written, dropped, lastWritten;
    volatile String error;
    private volatile int rawW, rawH, rowBytes, packedSize;
    final long startedAt = SystemClock.elapsedRealtime();
    int levelBlack = -1, levelWhite = -1;   // Typed levels for the DNG tags, -1 = as the camera wrote them

    // Audio
    File wav;
    int wavBits = 32, wavRate = 48000, wavCh = 1;
    boolean wavFloat = true;
    String audioSource = "";
    private AudioRecord audio;
    private Thread audioThread;
    private volatile boolean audioOn;
    private long audioT0, tsPos, tsNano;
    private volatile boolean tsOk;
    private final ArrayList<AudioEffect> effects = new ArrayList<>();

    VideoRec(File dir, int fps, CameraCharacteristics chars, int orientation, int ramMb, boolean hw, Show show) {
        this.hw = hw;
        this.dir = dir; this.fps = fps; this.chars = chars; this.orientation = orientation; this.show = show;
        this.frameNs = Math.round(1e9 / fps);
        this.ramBytes = ramMb * 1024L * 1024L;
        Integer wl = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
        int white = wl == null ? 65535 : wl;
        this.bits = Math.max(8, Math.min(16, 32 - Integer.numberOfLeadingZeros(Math.max(1, white))));
        Integer src = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
        realtimeClock = src != null && src == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;
        dir.mkdirs();
    }

    // ---------- frames (main thread) ----------

    void onImage(Image img) {
        long ts = img.getTimestamp();
        TotalCaptureResult r;
        synchronized (lock) {
            r = results.remove(ts);
            if (r == null) {
                images.put(ts, img);
                while (images.size() > 3) { images.pollFirstEntry().getValue().close(); dropped++; }
                return;
            }
        }
        submit(img, r);
    }

    void onResult(TotalCaptureResult r) {
        Long ts = r.get(CaptureResult.SENSOR_TIMESTAMP);
        if (ts == null) return;
        Image img;
        synchronized (lock) {
            img = images.remove(ts);
            if (img == null) {
                results.put(ts, r);
                while (results.size() > 12) results.pollFirstEntry();
                return;
            }
        }
        submit(img, r);
    }

    private ByteBuffer buffer(int bytes) {
        ByteBuffer b = free.poll();
        if (b != null) return b;
        if (allocated >= maxBuffers) return null;
        try {
            b = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
            allocated++;
            return b;
        } catch (OutOfMemoryError e) {
            maxBuffers = allocated;   // The phone has no more to give: this is the buffer size
            return null;
        }
    }

    /** The picture is copied into the RAM buffer at once and the camera's image is given back; the cores pack and write it from there. */
    private void submit(Image img, TotalCaptureResult r) {
        long ts = img.getTimestamp();
        int w = img.getWidth(), h = img.getHeight();
        if (rawW == 0) {
            rawW = w; rawH = h;
            rowBytes = (w * bits + 7) / 8;
            packedSize = rowBytes * h;
            maxBuffers = (int) Math.max(THREADS + 1, ramBytes / (hw ? packedSize : (long) w * h * 2));
        }
        int slot;
        ByteBuffer buf = null;
        synchronized (lock) {
            if (t0 < 0) { t0 = ts; firstTs = ts; }
            slot = (int) Math.round((ts - t0) / (double) frameNs);
            if (slot <= lastSlot) slot = lastSlot + 1;
            if (open && error == null) buf = buffer(hw ? packedSize : w * h * 2);
            if (buf == null) {
                img.close();
                if (open) dropped++;
                return;
            }
            lastSlot = slot;
        }
        Image.Plane pl = img.getPlanes()[0];
        int rs = pl.getRowStride();
        ByteBuffer src = pl.getBuffer();
        buf.clear();
        if (hw) {   // Already packed; only the row padding is removed
            for (int row = 0; row < h; row++) {
                ByteBuffer d = src.duplicate();
                d.limit(row * rs + rowBytes).position(row * rs);
                buf.put(d);
            }
        } else if (rs == w * 2) {
            ByteBuffer d = src.duplicate();
            d.position(0).limit(w * h * 2);
            buf.put(d);
        } else {
            for (int row = 0; row < h; row++) {
                ByteBuffer d = src.duplicate();
                d.limit(row * rs + w * 2).position(row * rs);
                buf.put(d);
            }
        }
        long now = SystemClock.elapsedRealtime();
        if (show != null && now - lastShow > 90) { lastShow = now; show.show(img); }   // The live view needs only some of the frames
        else img.close();
        final ByteBuffer fb = buf;
        final int s = slot;
        writers.execute(() -> write(fb, r, s));
    }

    private static final ThreadLocal<ByteBuffer> OUT = new ThreadLocal<>();

    private void write(ByteBuffer src, TotalCaptureResult r, int slot) {
        File f = frame(slot);
        try {
            ByteBuffer out = OUT.get();
            if (out == null || out.capacity() != packedSize) { out = ByteBuffer.allocateDirect(packedSize); OUT.set(out); }
            float[] fix = clipParams(r);   // Blown highlights go white, as in the viewfinder, instead of magenta
            if (hw) {   // The camera packed it: only the bit order changes
                if (fix != null && (bits == 10 || bits == 12)) Raw.mipiToPackedFix(src, out, rawW, rawH, bits, cfaMap, fix);
                else Raw.mipiToPacked(src, out, rawW, rawH, bits);
            } else {
                if (fix != null) Raw.fixClip(src, rawW, rawH, cfaMap, fix);
                Raw.packRaw(src, out, rawW, rawH, bits);           // Native code does the packing
            }
            out.clear();
            try (FileOutputStream fo = new FileOutputStream(f); java.nio.channels.FileChannel ch = fo.getChannel()) {
                while (out.hasRemaining()) ch.write(out);
            }
            kept.put(slot, r);
            written++;
            lastWritten = slot;
        } catch (Exception | OutOfMemoryError e) {
            error = e.getMessage() == null ? e.toString() : e.getMessage();
            f.delete();
        } finally {
            free.offer(src);
        }
    }

    private static final int[][] CFA = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};
    private int[] cfaMap = CFA[0];

    /** {black x4, white, red gain, green gain, blue gain} for the highlight fix, or null when the sensor does not describe them. */
    private float[] clipParams(TotalCaptureResult r) {
        try {
            android.hardware.camera2.params.BlackLevelPattern bp = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
            Integer wl = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
            Integer cf = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
            android.hardware.camera2.params.RggbChannelVector g = r.get(CaptureResult.COLOR_CORRECTION_GAINS);
            if (bp == null || wl == null || cf == null || cf < 0 || cf > 3 || g == null) return null;
            cfaMap = CFA[cf];
            float green = (g.getGreenEven() + g.getGreenOdd()) / 2f;
            if (green <= 0) return null;
            float white = levelWhite >= 0 ? levelWhite : wl;   // The same levels the DNG tags carry
            float[] p = new float[8];
            for (int k = 0; k < 4; k++) p[k] = levelBlack >= 0 ? levelBlack : bp.getOffsetForIndex(k & 1, k >> 1);
            p[4] = white;
            p[5] = g.getRed() / green; p[6] = 1f; p[7] = g.getBlue() / green;
            return white > p[0] + 1 ? p : null;
        } catch (RuntimeException e) { return null; }
    }

    private void unpack(byte[] in, byte[] out) {
        final int w = rawW, h = rawH, b = bits;
        int p = 0, o = 0;
        for (int row = 0; row < h; row++) {
            long acc = 0;
            int nb = 0;
            for (int col = 0; col < w; col++) {
                while (nb < b) { acc = (acc << 8) | (in[p++] & 255); nb += 8; }
                nb -= b;
                int v = (int) (acc >> nb) & ((1 << b) - 1);
                acc &= (1L << nb) - 1;
                out[o++] = (byte) v;
                out[o++] = (byte) (v >> 8);
            }
            nb = 0; acc = 0;
        }
    }

    String bufferText() { return (allocated - free.size()) + "/" + Math.max(allocated, maxBuffers); }

    // ---------- after recording ----------

    /**
     * One frame as a DNG. The camera's own DNG writer produces all metadata (it is given empty pixels, which are thrown away);
     * then BitsPerSample and the strip size are set to the packed format and the packed pixels follow the header.
     */
    void writeDng(int slot, OutputStream out0) throws IOException {
        OutputStream out = DngPatch.wrap(out0, levelBlack, levelWhite);
        TotalCaptureResult r = kept.get(slot);
        if (r == null) throw new IOException("no metadata for frame " + slot);
        final int w = rawW, h = rawH;
        final long pixels = (long) w * h * 2;
        // 1. Header from the camera's DNG writer
        final byte[] head = new byte[1 << 20];
        final long[] total = {0};
        OutputStream sink = new OutputStream() {
            @Override public void write(int x) { if (total[0] < head.length) head[(int) total[0]] = (byte) x; total[0]++; }
            @Override public void write(byte[] b, int off, int len) {
                if (total[0] < head.length) System.arraycopy(b, off, head, (int) total[0], (int) Math.min(len, head.length - total[0]));
                total[0] += len;
            }
        };
        InputStream zeros = new InputStream() {
            long left = pixels;
            @Override public int read() { return left-- > 0 ? 0 : -1; }
            @Override public int read(byte[] b, int off, int len) {
                if (left <= 0) return -1;
                int c = (int) Math.min(len, left);
                java.util.Arrays.fill(b, off, off + c, (byte) 0);
                left -= c;
                return c;
            }
        };
        try (DngCreator d = new DngCreator(chars, r)) {
            d.setOrientation(orientation);
            d.writeInputStream(sink, new Size(w, h), zeros, 0);
        }
        File f = frame(slot);
        int[] where = bits < 16 ? locate(head, (int) Math.min(total[0], head.length), w, h) : null;
        if (where != null && where[2] + pixels == total[0]) {
            int stripOffset = where[2];
            put16(head, where[0], bits);
            if (where[1] >= 0) {   // StripByteCounts: a SHORT is too small for a big frame, so the entry becomes a LONG
                int e = where[3];
                boolean le = head[0] == 'I';
                put16at(head, e + 2, 4, le);
                put32at(head, e + 8, packedSize, le);
            }
            out.write(head, 0, stripOffset);
            try (FileInputStream in = new FileInputStream(f)) {
                byte[] chunk = new byte[1 << 18];
                for (int n; (n = in.read(chunk)) > 0; ) out.write(chunk, 0, n);
            }
        } else {
            // Unusual layout or 16-bit sensor: store plain 16-bit samples
            byte[] packed = new byte[(int) f.length()];
            try (FileInputStream in = new FileInputStream(f)) {
                int off = 0;
                for (int n; off < packed.length && (n = in.read(packed, off, packed.length - off)) > 0; ) off += n;
            }
            byte[] plain = new byte[(int) pixels];
            if (bits < 16) unpack(packed, plain);
            else System.arraycopy(packed, 0, plain, 0, plain.length);
            try (DngCreator d = new DngCreator(chars, r)) {
                d.setOrientation(orientation);
                d.writeInputStream(out, new Size(w, h), new java.io.ByteArrayInputStream(plain), 0);
            }
        }
        out.flush();
        out.close();
    }

    private boolean leOf(byte[] b) { return b[0] == 'I'; }

    private static int rd16(byte[] b, int p, boolean le) { return le ? (b[p] & 255) | (b[p + 1] & 255) << 8 : (b[p] & 255) << 8 | (b[p + 1] & 255); }
    private static long rd32(byte[] b, int p, boolean le) {
        return le ? (b[p] & 255L) | (b[p + 1] & 255L) << 8 | (b[p + 2] & 255L) << 16 | (b[p + 3] & 255L) << 24
                : (b[p] & 255L) << 24 | (b[p + 1] & 255L) << 16 | (b[p + 2] & 255L) << 8 | (b[p + 3] & 255L);
    }
    private static void put16at(byte[] b, int p, int v, boolean le) { if (le) { b[p] = (byte) v; b[p + 1] = (byte) (v >> 8); } else { b[p] = (byte) (v >> 8); b[p + 1] = (byte) v; } }
    private static void put32at(byte[] b, int p, long v, boolean le) { for (int i = 0; i < 4; i++) b[p + (le ? i : 3 - i)] = (byte) (v >> (8 * i)); }
    private void put16(byte[] b, int p, int v) { put16at(b, p, v, leOf(b)); }

    /** Finds the raw image's IFD: returns {position of BitsPerSample value, StripByteCounts present (0/1 as >=0), strip offset, StripByteCounts entry}, or null. */
    private int[] locate(byte[] hd, int len, int w, int h) {
        if (len < 16) return null;
        boolean le = hd[0] == 'I';
        try { return scan(hd, len, le, (int) rd32(hd, 4, le), w, h, 0); } catch (RuntimeException e) { return null; }
    }

    private int[] scan(byte[] hd, int len, boolean le, int ifd, int w, int h, int depth) {
        if (depth > 3 || ifd <= 0 || ifd + 2 > len) return null;
        int n = rd16(hd, ifd, le);
        if (ifd + 2 + n * 12 > len) return null;
        int bitsAt = -1, bcEntry = -1, offset = -1, bcCount = 0, offCount = 0;
        long iw = 0, ih = 0;
        int bpsCount = 0, bpsVal = 0;
        for (int i = 0; i < n; i++) {
            int e = ifd + 2 + i * 12;
            int tag = rd16(hd, e, le), type = rd16(hd, e + 2, le);
            long count = rd32(hd, e + 4, le);
            long val = type == 3 ? rd16(hd, e + 8, le) : rd32(hd, e + 8, le);
            if (tag == 256) iw = val;
            else if (tag == 257) ih = val;
            else if (tag == 258) { bitsAt = e + 8; bpsCount = (int) count; bpsVal = (int) val; }
            else if (tag == 273) { offset = (int) val; offCount = (int) count; }
            else if (tag == 279) { bcEntry = e; bcCount = (int) count; }
            else if (tag == 330) {
                int sub = count == 1 ? e + 8 : (int) rd32(hd, e + 8, le);
                for (int k = 0; k < count && sub + 4 * k + 4 <= len; k++) {
                    int[] r = scan(hd, len, le, (int) rd32(hd, sub + 4 * k, le), w, h, depth + 1);
                    if (r != null) return r;
                }
            }
        }
        if (iw == w && ih == h && bpsCount == 1 && bpsVal == 16 && offCount == 1 && bcCount == 1 && offset > 0 && bcEntry > 0)
            return new int[]{bitsAt, 1, offset, bcEntry};
        return null;
    }

    File frame(int slot) { return new File(dir, String.format(Locale.US, "%06d.raw", slot)); }

    boolean accepting() { return open; }

    /** No more frames are taken. Frames already in the buffer are still written by finish(). */
    void stopAccepting() {
        open = false;
        synchronized (lock) {
            for (Image i : images.values()) i.close();
            images.clear();
            results.clear();
        }
        stopAudio();
    }

    /** Waits for the writers; returns the frame slots found, in order. */
    int[] finish() {
        writers.shutdown();
        try { writers.awaitTermination(10, TimeUnit.MINUTES); } catch (InterruptedException ignored) { }
        free.clear();
        File[] files = dir.listFiles((d, n) -> n.endsWith(".raw"));
        if (files == null) return new int[0];
        int[] slots = new int[files.length];
        for (int i = 0; i < files.length; i++) slots[i] = Integer.parseInt(files[i].getName().replace(".raw", ""));
        java.util.Arrays.sort(slots);
        return slots;
    }

    // ---------- audio: unprocessed, 32-bit float ----------

    void startAudio(boolean unprocessedOk) {
        // Float first, then 16-bit when the phone cannot record float; the unprocessed source first, then the plain microphone
        for (int pass = 0; pass < 2; pass++) {
            boolean fl = pass == 0;
            for (int ch = 2; ch >= 1; ch--) {
                int enc = fl ? AudioFormat.ENCODING_PCM_FLOAT : AudioFormat.ENCODING_PCM_16BIT;
                int mask = ch == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
                int min = AudioRecord.getMinBufferSize(48000, mask, enc);
                if (min <= 0) continue;
                try {
                    AudioRecord a = null;
                    if (unprocessedOk) {
                        a = new AudioRecord(MediaRecorder.AudioSource.UNPROCESSED, 48000, mask, enc, min * 4);
                        if (a.getState() != AudioRecord.STATE_INITIALIZED) { a.release(); a = null; }
                    }
                    audioSource = a != null ? "unprocessed" : "MIC (processed)";
                    if (a == null) a = new AudioRecord(MediaRecorder.AudioSource.MIC, 48000, mask, enc, min * 4);
                    if (a.getState() != AudioRecord.STATE_INITIALIZED) { a.release(); continue; }
                    audio = a; wavFloat = fl; wavBits = fl ? 32 : 16; wavCh = ch; wavRate = 48000;
                    switchOffEffects(a.getAudioSessionId());
                    startAudioThread(min * 2);
                    return;
                } catch (SecurityException | IllegalArgumentException ignored) { }
            }
        }
    }

    /** No gain control, noise suppression or echo cancellation, whatever the source. */
    private void switchOffEffects(int session) {
        try { if (AutomaticGainControl.isAvailable()) { AudioEffect e = AutomaticGainControl.create(session); if (e != null) { e.setEnabled(false); effects.add(e); } } } catch (RuntimeException ignored) { }
        try { if (NoiseSuppressor.isAvailable()) { AudioEffect e = NoiseSuppressor.create(session); if (e != null) { e.setEnabled(false); effects.add(e); } } } catch (RuntimeException ignored) { }
        try { if (AcousticEchoCanceler.isAvailable()) { AudioEffect e = AcousticEchoCanceler.create(session); if (e != null) { e.setEnabled(false); effects.add(e); } } } catch (RuntimeException ignored) { }
    }

    private void startAudioThread(int chunk) {
        final File out = new File(dir.getParentFile(), dir.getName() + ".wav");
        wav = out;
        audioOn = true;
        audioT0 = SystemClock.elapsedRealtimeNanos();
        audio.startRecording();
        audioThread = new Thread(() -> {
            byte[] buf = new byte[chunk];
            float[] fbuf = new float[chunk / 4];
            long total = 0;
            try (RandomAccessFile f = new RandomAccessFile(out, "rw")) {
                f.setLength(0);
                f.write(new byte[44]);
                while (audioOn) {
                    int n;
                    if (wavFloat) {
                        n = audio.read(fbuf, 0, fbuf.length, AudioRecord.READ_BLOCKING);
                        if (n > 0) {
                            ByteBuffer bb = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN);
                            bb.asFloatBuffer().put(fbuf, 0, n);
                            f.write(bb.array());
                            total += n * 4L;
                        }
                    } else {
                        n = audio.read(buf, 0, buf.length);
                        if (n > 0) { f.write(buf, 0, n); total += n; }
                    }
                    if (n < 0) break;
                    if (!tsOk && n > 0) {   // Pairs a sample position with the camera's clock
                        AudioTimestamp t = new AudioTimestamp();
                        if (audio.getTimestamp(t, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) { tsPos = t.framePosition; tsNano = t.nanoTime; tsOk = true; }
                    }
                }
                writeHeader(f, total);
            } catch (Exception ignored) { }
        }, "wav");
        audioThread.start();
    }

    private void writeHeader(RandomAccessFile f, long data) throws IOException {
        int byteRate = wavRate * wavCh * wavBits / 8;
        ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        h.put("RIFF".getBytes()).putInt((int) (36 + data)).put("WAVE".getBytes());
        h.put("fmt ".getBytes()).putInt(16).putShort((short) (wavFloat ? 3 : 1)).putShort((short) wavCh).putInt(wavRate).putInt(byteRate)
                .putShort((short) (wavCh * wavBits / 8)).putShort((short) wavBits);
        h.put("data".getBytes()).putInt((int) data);
        f.seek(0);
        f.write(h.array());
    }

    private void stopAudio() {
        if (!audioOn && audio == null) return;
        audioOn = false;
        try { if (audio != null) audio.stop(); } catch (IllegalStateException ignored) { }
        try { if (audioThread != null) audioThread.join(3000); } catch (InterruptedException ignored) { }
        if (audio != null) { audio.release(); audio = null; }
        for (AudioEffect e : effects) { try { e.release(); } catch (RuntimeException ignored) { } }
        effects.clear();
        try { alignWav(); } catch (Exception ignored) { }
    }

    /** The WAV starts exactly at the first video frame: earlier audio is cut off, and missing audio at the start is filled with silence. */
    private void alignWav() throws IOException {
        if (wav == null || !realtimeClock || firstTs <= 0 || !wav.exists()) return;
        long first;   // Sample (counted from when the microphone started) that is heard when the first frame's exposure begins
        if (tsOk) first = tsPos + Math.round((firstTs - tsNano) * (double) wavRate / 1e9);
        else first = Math.round((firstTs - audioT0) * (double) wavRate / 1e9);
        if (first == 0) return;
        int frameBytes = wavCh * wavBits / 8;
        File tmp = new File(wav.getPath() + ".tmp");
        long dataLen = wav.length() - 44;
        long skip = Math.max(0, first) * frameBytes;
        long pad = Math.max(0, -first) * frameBytes;
        if (skip >= dataLen) return;
        long newLen = dataLen - skip + pad;
        try (RandomAccessFile in = new RandomAccessFile(wav, "r"); RandomAccessFile o = new RandomAccessFile(tmp, "rw")) {
            o.setLength(0);
            in.seek(0);
            byte[] head = new byte[44];
            in.readFully(head);
            o.write(head);
            byte[] zeros = new byte[1 << 16];
            for (long left = pad; left > 0; ) { int c = (int) Math.min(zeros.length, left); o.write(zeros, 0, c); left -= c; }
            in.seek(44 + skip);
            byte[] chunk = new byte[1 << 18];
            for (int n; (n = in.read(chunk)) > 0; ) o.write(chunk, 0, n);
            writeHeader(o, newLen);
        }
        if (!wav.delete() || !tmp.renameTo(wav)) tmp.delete();
    }
}
