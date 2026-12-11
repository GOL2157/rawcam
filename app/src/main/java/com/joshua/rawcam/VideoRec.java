package com.joshua.rawcam;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.DngCreator;
import android.hardware.camera2.TotalCaptureResult;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.Image;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.SystemClock;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.Locale;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Records RAW video as a folder of numbered DNG frames (the file name is the frame slot, so a dropped frame leaves a gap)
 * plus an optional WAV. VideoMaker turns that folder into a video afterwards.
 */
final class VideoRec {
    interface Show { void show(Image img); }

    final File dir;
    final int fps;
    final long frameNs;
    private final CameraCharacteristics chars;
    private final int orientation;
    private final Show show;
    private final Object lock = new Object();
    private final TreeMap<Long, Image> images = new TreeMap<>();
    private final TreeMap<Long, TotalCaptureResult> results = new TreeMap<>();
    private static final int THREADS = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
    private final ExecutorService writers = Executors.newFixedThreadPool(THREADS);
    private final AtomicInteger pending = new AtomicInteger();
    private long t0 = -1, firstTs = -1;
    private int lastSlot = -1;
    private boolean realtimeClock;
    volatile boolean open = true;
    volatile int written, dropped, lastWritten;
    volatile String error;
    final long startedAt = SystemClock.elapsedRealtime();

    // Audio
    File wav;
    int wavBits = 16, wavRate = 48000, wavCh = 1;
    private AudioRecord audio;
    private Thread audioThread;
    private volatile boolean audioOn;
    private long audioT0;

    VideoRec(File dir, int fps, CameraCharacteristics chars, int orientation, Show show) {
        this.dir = dir; this.fps = fps; this.chars = chars; this.orientation = orientation; this.show = show;
        this.frameNs = Math.round(1e9 / fps);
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

    private void submit(Image img, TotalCaptureResult r) {
        long ts = img.getTimestamp();
        int slot;
        synchronized (lock) {
            if (t0 < 0) { t0 = ts; firstTs = ts; }
            slot = (int) Math.round((ts - t0) / (double) frameNs);
            if (slot <= lastSlot) slot = lastSlot + 1;
            if (!open || error != null || pending.get() >= THREADS + 2) {
                img.close();
                if (open) dropped++;
                return;
            }
            lastSlot = slot;
            pending.incrementAndGet();
        }
        final int s = slot;
        writers.execute(() -> write(img, r, s));
    }

    private final java.util.concurrent.ConcurrentHashMap<Integer, TotalCaptureResult> kept = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile int rawW, rawH;

    /** While recording a frame is only copied to disk as it is (16-bit pixels, no DNG building), which is as fast as the storage allows. */
    private void write(Image img, TotalCaptureResult r, int slot) {
        File f = new File(dir, String.format(Locale.US, "%06d.raw", slot));
        try (java.io.FileOutputStream fo = new java.io.FileOutputStream(f); java.nio.channels.FileChannel ch = fo.getChannel()) {
            Image.Plane pl = img.getPlanes()[0];
            int w = img.getWidth(), h = img.getHeight(), rs = pl.getRowStride();
            java.nio.ByteBuffer b = pl.getBuffer();
            rawW = w; rawH = h;
            if (rs == w * 2) {
                java.nio.ByteBuffer d = b.duplicate();
                d.position(0).limit(w * h * 2);
                while (d.hasRemaining()) ch.write(d);
            } else {
                for (int row = 0; row < h; row++) {
                    java.nio.ByteBuffer d = b.duplicate();
                    d.limit(row * rs + w * 2).position(row * rs);
                    while (d.hasRemaining()) ch.write(d);
                }
            }
            kept.put(slot, r);
            written++;
            lastWritten = slot;
        } catch (Exception | OutOfMemoryError e) {
            error = e.getMessage() == null ? e.toString() : e.getMessage();
            f.delete();
        }
        // The live view shows this frame, but only when nothing newer is waiting
        if (pending.decrementAndGet() == 0 && open && error == null && show != null) show.show(img);
        else img.close();
    }

    /** After recording: builds the DNG for one frame straight into the output, then removes the raw dump. */
    int levelBlack = -1, levelWhite = -1;   // Typed levels for the DNG tags, -1 = as the camera wrote them

    void writeDng(int slot, OutputStream out0) throws java.io.IOException {
        OutputStream out = DngPatch.wrap(out0, levelBlack, levelWhite);
        TotalCaptureResult r = kept.get(slot);
        if (r == null) throw new java.io.IOException("no metadata for frame " + slot);
        File f = frame(slot);
        try (DngCreator d = new DngCreator(chars, r); java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            d.setOrientation(orientation);
            d.writeInputStream(out, new android.util.Size(rawW, rawH), in, 0);
        }
        out.flush();
        out.close();
    }

    boolean accepting() { return open; }

    /** No more frames are taken. Frames already queued are still written by finish(). */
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
        File[] files = dir.listFiles((d, n) -> n.endsWith(".raw"));
        if (files == null) return new int[0];
        int[] slots = new int[files.length];
        for (int i = 0; i < files.length; i++) slots[i] = Integer.parseInt(files[i].getName().replace(".raw", ""));
        java.util.Arrays.sort(slots);
        return slots;
    }

    File frame(int slot) { return new File(dir, String.format(Locale.US, "%06d.raw", slot)); }

    /** Audio start relative to the first frame, in microseconds (0 when the camera clock is unrelated to the audio clock). */
    long audioOffsetUs() { return realtimeClock && firstTs > 0 && audioT0 > 0 ? (audioT0 - firstTs) / 1000 : 0; }

    // ---------- audio ----------

    boolean wavFloat;

    String audioSource = "";

    void startAudio(boolean unprocessedOk) {
        // 32-bit float first (WAV32F), then 16-bit if the phone cannot record float
        for (int pass = 0; pass < 2; pass++) {
            boolean fl = pass == 0;
            for (int ch = 2; ch >= 1; ch--) {
                int enc = fl ? AudioFormat.ENCODING_PCM_FLOAT : AudioFormat.ENCODING_PCM_16BIT;
                int mask = ch == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
                int min = AudioRecord.getMinBufferSize(48000, mask, enc);
                if (min <= 0) continue;
                try {
                    AudioRecord a = null;
                    if (unprocessedOk) {   // No gain control, noise suppression or EQ
                        a = new AudioRecord(MediaRecorder.AudioSource.UNPROCESSED, 48000, mask, enc, min * 4);
                        if (a.getState() != AudioRecord.STATE_INITIALIZED) { a.release(); a = null; }
                    }
                    audioSource = a != null ? "unprocessed" : "MIC (processed)";
                    if (a == null) a = new AudioRecord(MediaRecorder.AudioSource.MIC, 48000, mask, enc, min * 4);
                    if (a.getState() != AudioRecord.STATE_INITIALIZED) { a.release(); continue; }
                    audio = a; wavFloat = fl; wavBits = fl ? 32 : 16; wavCh = ch; wavRate = 48000;
                    startAudioThread(min * 2);
                    return;
                } catch (SecurityException | IllegalArgumentException ignored) { }
            }
        }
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
                    if (wavFloat) {
                        int n = audio.read(fbuf, 0, fbuf.length, AudioRecord.READ_BLOCKING);
                        if (n > 0) {
                            java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocate(n * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                            bb.asFloatBuffer().put(fbuf, 0, n);
                            f.write(bb.array());
                            total += n * 4L;
                        } else if (n < 0) break;
                    } else {
                        int n = audio.read(buf, 0, buf.length);
                        if (n > 0) { f.write(buf, 0, n); total += n; }
                        else if (n < 0) break;
                    }
                }
                writeHeader(f, total);
            } catch (Exception ignored) { }
        }, "wav");
        audioThread.start();
    }

    private void writeHeader(RandomAccessFile f, long data) throws java.io.IOException {
        int byteRate = wavRate * wavCh * wavBits / 8;
        java.nio.ByteBuffer h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN);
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
    }
}
