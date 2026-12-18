package com.fantstudios.normalcamera;

import android.content.ContentValues;
import android.content.Context;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * RAW frames in, a 10-bit HEVC Main10 MP4 out: GPU development on its own thread, the encoder's input surface as the 10-bit target,
 * a drain thread into the muxer. Frames are never invented, repeated or retimed; the numbers below say what was and was not delivered.
 */
class HevcRecorder {
    /** What the recorder develops each frame with: the viewfinder's own values, read when the frame is drawn. */
    interface Develop { float[] levels(); int[] cfa(); float[] gain(); float[] ccm(); float[] window(); float[] mono(); }   // mono: {weights r, g, b, on}   // window: {centre x, centre y in sensor pixels, zoom}
    interface Done { void finished(RecordingStatusModel report, Uri file); }

    static final class Config {
        String encoder;
        int srcW, srcH, outW, outH, fps, bitrate, orientation;
        int fpsNum, fpsDen;   // Exact rate as a fraction (30000/1001 for 29.97); 0 = use fps / 1
        boolean cbr;
        boolean intra;      // All-intra: every frame is a keyframe
        int bitrateCap;     // The most the encoder reports; used if it refuses the asked bit rate
        boolean eightBit;   // HEVC Main, 8-bit surface (the phone has no Main10 encoder)
        Develop develop;
    }

    private static final int MAX_QUEUED = 5;   // RAW frames waiting for the GPU; more than this are dropped and counted. Deep enough for the burst that follows the encoder start-up

    private final Context context;
    private final Config cfg;
    private final HandlerThread glThread = new HandlerThread("rec-gl", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
    private Handler gl;
    private Thread drain;
    private MediaCodec codec;
    private Surface input;
    private MediaMuxer muxer;
    private ParcelFileDescriptor pfd;
    private Uri uri;
    private String fileName = "";
    private final EglOutputManager egl = new EglOutputManager();
    private final RawGpuProcessor gpu = new RawGpuProcessor();

    private volatile boolean running;       // Accepting frames
    private volatile boolean aborted;
    private volatile String failure;        // First thing that went wrong, or null
    private volatile boolean muxStarted;
    private int track = -1;
    private long firstTs = -1, lastTs;
    private final AtomicInteger queued = new AtomicInteger();

    // What happened to the frames
    final AtomicLong rawReceived = new AtomicLong();     // Frames the camera delivered to the recorder
    final AtomicLong queueDrops = new AtomicLong();      // Delivered but dropped: the GPU was still busy
    final AtomicLong gpuDone = new AtomicLong();         // Developed and handed to the encoder
    final AtomicLong encoderSamples = new AtomicLong();  // Samples the encoder produced and the muxer wrote
    final AtomicLong slowFrames = new AtomicLong();      // Frames whose GPU work took longer than one frame interval
    final AtomicLong waitedOnEncoder = new AtomicLong(); // Frames that had to wait for the encoder to accept them
    final AtomicLong cameraGaps = new AtomicLong();      // Frames the camera never delivered (gaps in its timestamps)
    private volatile long lastPtsUs, firstPtsUs = -1;
    private long prevTs;

    // ---- Frame timing (GL thread only): output time comes from a frame counter on an exact grid, never from the camera's jittery timestamps ----
    private long anchorTs = -1, lastSlot = -1, procPrevTs;
    private long skippedSlots;                           // Grid slots left empty because the camera delivered late (dropped frames)
    private long minIntervalNs = Long.MAX_VALUE, maxIntervalNs;
    private double maxAbsDriftNs, lastDriftNs;           // Grid time minus camera time
    private long lastPtsNs;

    // ---- Diagnosis (test build): where does the time go, and what was the GPU thread doing when a frame was dropped ----
    static volatile String viewInfo = "";                 // Set by MainActivity: what the viewfinder is doing while recording
    private static final String[] PHASES = {"idle", "reading settings", "drawing", "handing the frame to the encoder"};
    private volatile long curStartNs;                     // When the GPU thread began the frame it is on (0 = none)
    private volatile int curPhase;                        // 0 idle, 1 settings, 2 drawing, 3 encoder handoff
    private long startNs, prevArrivalNs, maxArrivalGapNs, lateArrivals;       // Camera thread
    private final int[] dropPhase = new int[4];
    private int dropsFirstSecond;
    private final java.util.ArrayList<String> dropLog = new java.util.ArrayList<>();
    private final java.util.ArrayList<String> slowLog = new java.util.ArrayList<>();   // GL thread
    private final long[] bins = new long[6];              // Frame time: <8, <16, <25, <33, <50, 50+ ms
    private long processed, sumPrm, sumDrw, sumSwp, maxPrm, maxDrw, maxSwp;
    private long lastOutNs, maxOutGapNs;                  // Drain thread
    private int thermalStart = -1;
    private volatile double loadEma;
    private long upStart, upNsStart, upT0;               // The viewfinder's counters when recording began
    private volatile long startBlockedMs;                 // How long start() held the caller (the screen) while the encoder came up

    HevcRecorder(Context context, Config cfg) { this.context = context.getApplicationContext(); this.cfg = cfg; }

    /** Blocks briefly while the encoder, 10-bit surface and shader come up. Returns null when recording, otherwise why not. */
    String start() {
        final long tStart = System.nanoTime();
        glThread.start();
        gl = new Handler(glThread.getLooper());
        final String[] result = {null};
        final CountDownLatch ready = new CountDownLatch(1);
        gl.post(() -> {
            try { result[0] = init(); }
            catch (Throwable t) { result[0] = "Recorder setup failed: " + t; }
            ready.countDown();
        });
        try { if (!ready.await(6, TimeUnit.SECONDS)) result[0] = "The recorder did not start in time"; }
        catch (InterruptedException e) { result[0] = "Interrupted"; }
        if (result[0] != null) {
            teardown();
            if (uri != null) { try { context.getContentResolver().delete(uri, null, null); } catch (Throwable ignored) { } }   // No empty file left behind
            glThread.quitSafely();
            return result[0];
        }
        running = true;
        startBlockedMs = (System.nanoTime() - tStart) / 1_000_000L;
        upStart = RawGl.UPLOADS.get(); upNsStart = RawGl.UPLOAD_NS.get(); upT0 = System.nanoTime();
        thermalStart = thermal();
        return null;
    }

    private int thermal() {
        try { if (android.os.Build.VERSION.SDK_INT >= 29) return ((android.os.PowerManager) context.getSystemService(Context.POWER_SERVICE)).getCurrentThermalStatus(); }
        catch (Throwable ignored) { }
        return -1;
    }

    private static String thermalName(int s) {
        switch (s) { case 0: return "none"; case 1: return "light"; case 2: return "moderate"; case 3: return "severe"; case 4: return "critical"; case 5: return "emergency"; case 6: return "shutdown"; default: return "unknown"; }
    }

    private String init() throws Exception {
        // Asked bit rate and all-intra first; if the encoder refuses, its own maximum, then ordinary (long GOP) coding
        int capped = cfg.bitrateCap > 0 ? Math.min(cfg.bitrate, cfg.bitrateCap) : cfg.bitrate;
        int[][] tries = {{cfg.bitrate, cfg.intra ? 1 : 0}, {capped, cfg.intra ? 1 : 0}, {capped, 0}};
        Exception last = null;
        codec = null;
        for (int[] t : tries) {
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, cfg.outW, cfg.outH);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            f.setInteger(MediaFormat.KEY_PROFILE, cfg.eightBit ? MediaCodecInfo.CodecProfileLevel.HEVCProfileMain : MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10);
            f.setInteger(MediaFormat.KEY_BIT_RATE, t[0]);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, cfg.fps);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, t[1] == 1 ? 0 : 1);   // 0 = every frame is a sync frame
            if (cfg.cbr) f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
            f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
            try {
                codec = MediaCodec.createByCodecName(cfg.encoder);
                codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                cfg.bitrate = t[0];
                cfg.intra = t[1] == 1;
                last = null;
                break;
            } catch (Exception e) {
                last = e;
                if (codec != null) { try { codec.release(); } catch (Exception ignored) { } codec = null; }
            }
        }
        if (codec == null) throw last != null ? last : new IllegalStateException("The encoder could not be configured");
        input = codec.createInputSurface();
        String err = egl.open(input, cfg.eightBit ? 8 : 10);
        if (err != null) return err;
        if (!egl.makeCurrent()) return "The " + (cfg.eightBit ? 8 : 10) + "-bit surface could not be made current";
        err = gpu.init();
        if (err != null) return err;
        gpu.warm(cfg.srcW, cfg.srcH, cfg.outW, cfg.outH);
        codec.start();

        fileName = "RAW_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
        ContentValues v = new ContentValues();
        v.put(MediaStore.Video.Media.DISPLAY_NAME, fileName);
        v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        v.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/RawCam");
        v.put(MediaStore.Video.Media.IS_PENDING, 1);
        uri = context.getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
        if (uri == null) return "The video file could not be created in Movies/RawCam";
        pfd = context.getContentResolver().openFileDescriptor(uri, "rw");
        if (pfd == null) return "The video file could not be opened for writing";
        muxer = new MediaMuxer(pfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        muxer.setOrientationHint(cfg.orientation);

        drain = new Thread(this::drainLoop, "rec-drain");
        drain.start();
        return null;
    }

    String fileName() { return fileName; }
    /** Frames waiting for, or on, the GPU thread. */
    int backlog() { return queued.get(); }
    /** Recent average time the GPU thread spends on a frame, in ms. */
    double loadMs() { return loadEma; }
    boolean failed() { return failure != null; }

    /** From the camera thread. The recorder owns the image from here and closes it. */
    void submit(RawFrame img) {
        rawReceived.incrementAndGet();
        long nowNs = System.nanoTime();
        if (startNs == 0) startNs = nowNs;
        long ts = img.getTimestamp();
        long interval = 1_000_000_000L / cfg.fps;
        if (prevArrivalNs != 0) {   // How regularly the camera's callbacks reach the recorder
            long gap = nowNs - prevArrivalNs;
            if (gap > maxArrivalGapNs) maxArrivalGapNs = gap;
            if (gap > interval * 3 / 2) lateArrivals++;
        }
        prevArrivalNs = nowNs;
        if (prevTs != 0 && ts - prevTs > interval * 3 / 2) cameraGaps.addAndGet(Math.max(0, Math.round((double) (ts - prevTs) / interval) - 1));
        prevTs = ts;
        if (!running) { img.close(); return; }
        // An atomic gate on the frames in flight: the slot is taken in one step, so the queue can never overfill
        int n;
        do {
            n = queued.get();
            if (n >= MAX_QUEUED) { img.close(); queueDrops.incrementAndGet(); logDrop(nowNs); return; }
        } while (!queued.compareAndSet(n, n + 1));
        gl.post(() -> process(img));
    }

    private void logDrop(long nowNs) {
        long began = curStartNs;
        int ph = curPhase;
        long stuckMs = began == 0 ? 0 : (nowNs - began) / 1_000_000L;
        synchronized (dropLog) {
            dropPhase[ph]++;
            if (nowNs - startNs < 1_000_000_000L) dropsFirstSecond++;
            if (dropLog.size() < 12)
                dropLog.add(String.format(Locale.US, "t=%.2fs: GPU thread was %s (%d ms into this frame)", (nowNs - startNs) / 1e9, PHASES[ph], stuckMs));
        }
    }

    private void measured(long t0, long prmNs, long drwNs, long swpNs) {
        long total = prmNs + drwNs + swpNs;
        double ms = total / 1e6;
        processed++;
        loadEma = processed == 1 ? ms : loadEma * 0.9 + ms * 0.1;
        sumPrm += prmNs; sumDrw += drwNs; sumSwp += swpNs;
        if (prmNs > maxPrm) maxPrm = prmNs;
        if (drwNs > maxDrw) maxDrw = drwNs;
        if (swpNs > maxSwp) maxSwp = swpNs;
        bins[ms < 8 ? 0 : ms < 16 ? 1 : ms < 25 ? 2 : ms < 33 ? 3 : ms < 50 ? 4 : 5]++;
        if (total > 1_000_000_000L / cfg.fps && slowLog.size() < 12)
            slowLog.add(String.format(Locale.US, "t=%.2fs frame %d: %.0f ms (settings %.0f, draw %.0f, encoder %.0f)",
                    (t0 - startNs) / 1e9, processed, ms, prmNs / 1e6, drwNs / 1e6, swpNs / 1e6));
    }

    private int rateNum() { return cfg.fpsNum > 0 ? cfg.fpsNum : cfg.fps; }
    private int rateDen() { return cfg.fpsNum > 0 && cfg.fpsDen > 0 ? cfg.fpsDen : 1; }

    /**
     * The presentation time, in microseconds, of the frame the camera stamped ts. Frames go on a grid: pts = round(n * 1e6 / fps), worked out from n each time.
     * Normally n is the next slot, whatever the camera jitter. A frame more than 1.5 frame durations after the previous slot means the camera dropped frames:
     * the empty slots are skipped, and the frame takes the slot nearest its real time. GL thread only.
     */
    private long gridPtsUs(long ts) {
        final long num = rateNum(), den = rateDen();
        long n;
        if (anchorTs < 0) { anchorTs = ts; n = 0; }
        else {
            double s = (ts - anchorTs) * (double) num / (1e9 * den);   // Camera time in frame slots
            if (s - lastSlot > 1.5) { n = Math.round(s); skippedSlots += n - lastSlot - 1; }
            else n = lastSlot + 1;
            long iv = ts - procPrevTs;
            if (iv < minIntervalNs) minIntervalNs = iv;
            if (iv > maxIntervalNs) maxIntervalNs = iv;
        }
        procPrevTs = ts;
        lastSlot = n;
        long ptsUs = (n * 1_000_000L * den * 2 + num) / (2 * num);   // round(n * 1e6 * den / num) in whole numbers
        lastPtsNs = ptsUs * 1000L;
        lastDriftNs = lastPtsNs - (ts - anchorTs);
        if (Math.abs(lastDriftNs) > maxAbsDriftNs) maxAbsDriftNs = Math.abs(lastDriftNs);
        return ptsUs;
    }

    private void process(RawFrame img) {
        long t0 = System.nanoTime();
        try {
            if (failure != null || aborted) return;
            long ts = img.getTimestamp();
            if (firstTs < 0) firstTs = ts;
            lastTs = ts;
            // The source window: the output's shape, divided by the zoom. The zoom never goes past what the sensor has (one sensor pixel per output pixel).
            float[] win = cfg.develop.window();   // {centre x, centre y, zoom, crop window width, height}: the crop ratio and crop zoom
            double bw = Math.min(win[3], win[4] * cfg.outW / cfg.outH), bh = bw * cfg.outH / cfg.outW;   // The crop window in the shape of the picture being recorded
            double z = Math.max(1.0, Math.min(win[2], Math.min(bw / cfg.outW, bh / cfg.outH)));
            double ww = bw / z, wh = bh / z;
            float offX = (float) Math.max(0, Math.min(win[0] - ww / 2, cfg.srcW - ww)), offY = (float) Math.max(0, Math.min(win[1] - wh / 2, cfg.srcH - wh));
            float scale = (float) (ww / cfg.outW);
            curStartNs = t0; curPhase = 1;
            float[] lv = cfg.develop.levels(); int[] cf = cfg.develop.cfa(); float[] gn = cfg.develop.gain(); float[] cc = cfg.develop.ccm();
            gpu.mono = cfg.develop.mono();
            long tB = System.nanoTime();
            curPhase = 2;
            gpu.draw(img, lv, cf, gn, cc, offX, offY, scale, cfg.outW, cfg.outH);
            long ptsNs = gridPtsUs(ts) * 1000L;   // n-th frame on the exact 1/fps grid: no camera jitter, no accumulated rounding
            egl.presentationTime(ptsNs);
            long t1 = System.nanoTime();
            curPhase = 3;
            boolean swapped = egl.swap();
            measured(t0, tB - t0, t1 - tB, System.nanoTime() - t1);
            if (!swapped) { failure = "The " + (cfg.eightBit ? 8 : 10) + "-bit surface refused a frame (EGL error 0x" + Integer.toHexString(android.opengl.EGL14.eglGetError()) + ")"; return; }
            gpuDone.incrementAndGet();
            long interval = 1_000_000_000L / cfg.fps;
            if (System.nanoTime() - t1 > interval / 2) waitedOnEncoder.incrementAndGet();
            if (System.nanoTime() - t0 > interval) slowFrames.incrementAndGet();
        } catch (Throwable t) {
            if (running) failure = "GPU processing failed: " + t;
            else queueDrops.incrementAndGet();   // The camera closed under the last queued frame: it is counted, not hidden
        } finally {
            curStartNs = 0; curPhase = 0;
            img.close();
            queued.decrementAndGet();
        }
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            while (true) {
                int i = codec.dequeueOutputBuffer(info, 10_000);
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat out = codec.getOutputFormat();
                    out.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
                    out.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
                    out.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
                    track = muxer.addTrack(out);
                    muxer.start();
                    muxStarted = true;
                } else if (i >= 0) {
                    ByteBuffer b = codec.getOutputBuffer(i);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                    if (info.size > 0 && muxStarted && b != null) {
                        b.position(info.offset);
                        b.limit(info.offset + info.size);
                        muxer.writeSampleData(track, b, info);
                        encoderSamples.incrementAndGet();
                        long nowOut = System.nanoTime();
                        if (lastOutNs != 0 && nowOut - lastOutNs > maxOutGapNs) maxOutGapNs = nowOut - lastOutNs;
                        lastOutNs = nowOut;
                        if (firstPtsUs < 0) firstPtsUs = info.presentationTimeUs;
                        lastPtsUs = info.presentationTimeUs;
                    }
                    codec.releaseOutputBuffer(i, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                } else if (i == MediaCodec.INFO_TRY_AGAIN_LATER && aborted) break;
            }
        } catch (Throwable t) {
            if (failure == null) failure = "Encoder output failed: " + t;
        }
    }

    /** Ends the recording: frames already queued are finished first, then the file is closed, checked and reported. */
    void stop(Done done) {
        running = false;
        gl.post(() -> {
            RecordingStatusModel report = new RecordingStatusModel();
            try { codec.signalEndOfInputStream(); } catch (Throwable t) { if (failure == null) failure = "Could not end the stream: " + t; aborted = true; }
            try { if (drain != null) drain.join(8000); } catch (InterruptedException ignored) { }
            if (drain != null && drain.isAlive()) { aborted = true; if (failure == null) failure = "The encoder did not finish in time"; }
            boolean closed = teardown();
            if (uri != null) {
                try {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.Video.Media.IS_PENDING, 0);
                    context.getContentResolver().update(uri, v, null, null);
                } catch (Throwable ignored) { }
            }
            describe(report, closed);
            if (uri != null && closed) Mp4Validator.validate(context, uri, report, cfg.outW, cfg.outH, cfg.fps, cfg.eightBit);
            done.finished(report, uri);
            glThread.quitSafely();
        });
    }

    private void describe(RecordingStatusModel r, boolean closed) {
        r.section("RECORDING " + fileName);
        r.info("Saved in Movies/RawCam");
        r.info(cfg.encoder + ", " + cfg.outW + "x" + cfg.outH + (cfg.outW != cfg.srcW || cfg.outH != cfg.srcH ? " (centred crop of " + cfg.srcW + "x" + cfg.srcH + ")" : " (full RAW frame)")
                + ", " + cfg.fps + " fps, " + cfg.bitrate / 1_000_000 + " Mbps " + (cfg.cbr ? "CBR" : "default mode") + (cfg.intra ? ", all-intra" : ", long GOP"));
        if (failure != null) r.add(RecordingStatusModel.Level.FAIL, failure);
        r.add(closed ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.FAIL, closed ? "File finalised" : "File could not be finalised cleanly");
        r.section("FRAMES");
        r.info("Delivered by the camera: " + rawReceived.get());
        r.info("Developed on the GPU and sent to the encoder: " + gpuDone.get());
        r.info("Encoded and written: " + encoderSamples.get());
        long lost = queueDrops.get(), gaps = cameraGaps.get();
        r.add(lost == 0 ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.FAIL, "Dropped because the GPU was busy: " + lost);
        r.add(gaps == 0 ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.FAIL, "Never delivered by the camera (timestamp gaps): " + gaps);
        r.add(slowFrames.get() == 0 ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.INFO, "Frames where GPU work took longer than one frame: " + slowFrames.get());
        r.info("Frames that waited for the encoder: " + waitedOnEncoder.get());
        if (encoderSamples.get() > 1 && lastPtsUs > firstPtsUs) {
            double secs = (lastPtsUs - firstPtsUs) / 1e6;
            r.info(String.format(Locale.US, "Length %.2f s, measured %.2f fps (asked for %d)", secs, (encoderSamples.get() - 1) / secs, cfg.fps));
        }
        if (lastSlot > 0 && lastTs > firstTs) {
            double span = (lastTs - firstTs) / 1e9;
            double rate = (double) rateNum() / rateDen();
            r.info(String.format(Locale.US, "TIMING: camera frames min %.2f, max %.2f, mean %.2f fps (asked %.3f)",
                    1e9 / Math.max(1, maxIntervalNs), 1e9 / Math.max(1, minIntervalNs), (processed - 1) / span, rate));
            r.info(String.format(Locale.US, "TIMING: video timeline is exact: %d slots, %.3f fps, drift from the camera clock: end %.1f ms, worst %.1f ms",
                    lastSlot + 1, lastSlot / (lastPtsNs / 1e9), lastDriftNs / 1e6, maxAbsDriftNs / 1e6));
            r.add(skippedSlots == 0 ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.INFO, "TIMING: slots skipped (camera frames missing): " + skippedSlots);
        }
        long expected = rawReceived.get() + gaps;
        if (encoderSamples.get() != gpuDone.get())
            r.add(RecordingStatusModel.Level.FAIL, "Sent " + gpuDone.get() + " frames to the encoder but " + encoderSamples.get() + " were written");
        else if (expected > 0 && encoderSamples.get() == expected)
            r.add(RecordingStatusModel.Level.PASS, "Every frame the camera made was written");
        diagnosis(r);
    }

    /** Test build: the numbers that say what to fix. */
    private void diagnosis(RecordingStatusModel r) {
        r.section("DIAGNOSIS (test build)");
        long ups = RawGl.UPLOADS.get() - upStart, upNs = RawGl.UPLOAD_NS.get() - upNsStart;
        double upSecs = Math.max(0.001, (System.nanoTime() - upT0) / 1e9);
        r.info(String.format(Locale.US, "Viewfinder while recording: %d frames, %.1f per second, %.1f ms upload each", ups, ups / upSecs, ups == 0 ? 0 : upNs / 1e6 / ups));
        r.info("Encoder start-up took " + startBlockedMs + " ms (in the background); queue holds " + MAX_QUEUED + " frames; GPU priority " + egl.priority());
        r.info("Viewfinder while recording: " + (viewInfo.isEmpty() ? "unknown" : viewInfo));
        r.info("Phone heat (Android thermal state): start " + thermalName(thermalStart) + ", end " + thermalName(thermal()));
        long n = Math.max(1, processed);
        r.info(String.format(Locale.US, "Per frame, average / worst ms: settings %.1f / %.0f, draw %.1f / %.0f, encoder handoff %.1f / %.0f",
                sumPrm / 1e6 / n, maxPrm / 1e6, sumDrw / 1e6 / n, maxDrw / 1e6, sumSwp / 1e6 / n, maxSwp / 1e6));
        r.info(String.format(Locale.US, "Whole frame ms: <8: %d, <16: %d, <25: %d, <33: %d, <50: %d, 50+: %d", bins[0], bins[1], bins[2], bins[3], bins[4], bins[5]));
        r.info(String.format(Locale.US, "Camera callbacks: longest gap %.0f ms, late %d (frame = %.0f ms)", maxArrivalGapNs / 1e6, lateArrivals, 1000.0 / cfg.fps));
        r.info(String.format(Locale.US, "Encoder: longest gap between written frames %.0f ms", maxOutGapNs / 1e6));
        synchronized (dropLog) {
            r.info("Drops in the first second: " + dropsFirstSecond);
            r.info("Drops while the GPU thread was: drawing " + dropPhase[2] + ", handing to the encoder " + dropPhase[3] + ", reading settings " + dropPhase[1] + ", idle " + dropPhase[0]);
            for (String s : dropLog) r.info("DROP " + s);
        }
        for (String s : slowLog) r.info("SLOW " + s);
    }

    /** Releases everything the recording opened. Returns true when the muxer closed cleanly. */
    private boolean teardown() {
        boolean clean = true;
        try { gpu.release(); } catch (Throwable ignored) { }
        try { egl.release(); } catch (Throwable ignored) { }
        try { if (codec != null) { codec.stop(); } } catch (Throwable ignored) { }
        try { if (codec != null) { codec.release(); codec = null; } } catch (Throwable ignored) { }
        try { if (input != null) { input.release(); input = null; } } catch (Throwable ignored) { }
        try { if (muxer != null) { if (muxStarted) muxer.stop(); muxer.release(); muxer = null; } else clean = muxer == null; }
        catch (Throwable t) { clean = false; if (failure == null) failure = "The MP4 could not be closed: " + t; }
        try { if (pfd != null) { pfd.close(); pfd = null; } } catch (Throwable ignored) { }
        return clean && muxStarted;
    }
}
