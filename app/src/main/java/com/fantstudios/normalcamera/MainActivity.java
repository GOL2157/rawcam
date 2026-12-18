package com.fantstudios.normalcamera;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.*;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.*;
import android.hardware.camera2.params.BlackLevelPattern;
import android.hardware.camera2.params.ColorSpaceTransform;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.RggbChannelVector;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.util.Range;
import android.util.Size;
import android.view.*;
import android.widget.*;

import java.io.OutputStream;
import java.util.*;

/** RAW-only manual camera: every still is saved as a DNG, never JPEG. */
public class MainActivity extends Activity implements SensorEventListener, CameraUi.Host {
    private static final java.util.concurrent.ExecutorService CONVERTER = java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final java.util.concurrent.atomic.AtomicLong HELD = new java.util.concurrent.atomic.AtomicLong();   // Bytes of DNG in the memory buffer

    private final Handler main = new Handler(Looper.getMainLooper());
    private Handler io;
    private HandlerThread ioThread;

    private CameraManager manager;
    private final List<Lens> lenses = new ArrayList<>();      // Usable ones
    private List<Lens> allLenses = new ArrayList<>();
    private int cameraIndex = 0, generation = 0;
    private CameraCharacteristics chars;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private CaptureRequest.Builder preview;
    private ImageReader reader;
    private Surface previewSurface;
    private Size rawSize, previewSize;

    private Image pendingImage;
    private CaptureResult pendingResult;
    private boolean busy, updateQueued, rulersReady, aeBusy;
    private volatile boolean torch;   // Read on the capture thread as well
    private int countdown, evOffset;
    private ShutterSound shutterSound;   // Mechanical shutter
    private float meanLuma = .46f;
    private boolean locTag, externalFailed;
    private volatile boolean stillWaiting;   // Also read by the frame thread
    private Handler frameHandler;            // Camera frames are delivered here, not on the screen's thread
    private volatile boolean externalTorch;   // Read on the capture thread as well
    private HandlerThread shotThread;          // Capture callbacks arrive here, so a busy screen never delays the flash timing
    private Handler shot;
    private final java.util.Set<String> litIds = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private String torchId;   // The camera id through which this phone lets us drive the LED while the camera is open
    private volatile long stillTs = -1;                 // Sensor timestamp of the photo being taken; -2 = accept the next frame as the photo
    private final Runnable stillWatch = () -> { if (stillWaiting) stillTs = -2; };
    private HandlerThread strobeThread;
    private Handler strobe;
    private final CameraManager.TorchCallback torchCallback = new CameraManager.TorchCallback() {
        @Override public void onTorchModeChanged(String id, boolean enabled) { if (enabled) litIds.add(id); else litIds.remove(id); }
        @Override public void onTorchModeUnavailable(String id) { litIds.remove(id); }
    };
    private RawGl gl;
    private volatile boolean rawAdded, glShown;   // Also read by the frame thread
    private boolean glFailed;
    private float aZoom = 1f, aZx = .5f, aZy = .5f;   // The zoom the Android picture is showing
    private long lastShare;   // When a recording frame was last shared with the GPU viewfinder
    private long rawSince, glHold;
    private boolean glGot;
    private android.hardware.camera2.params.MeteringRectangle afRegion;
    private final ArrayDeque<Integer> bracket = new ArrayDeque<>();
    private long shotStart;
    private ColorSpaceTransform lastCcm;   // The camera's colour matrix; manual RGB reuses it, so it is saved with the settings
    private int ccmWait;

    private FrameLayout root, stage, finder;
    private TextureView texture;
    private CameraUi ui;
    private SensorManager sensors;
    private Bitmap analysis;

    // ---------- lifecycle ----------

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        manager = (CameraManager) getSystemService(CAMERA_SERVICE);
        sensors = (SensorManager) getSystemService(SENSOR_SERVICE);
        findLenses();
        buildUi();
        android.content.SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        showSaving();
        ui.cmp = prefs.getInt("cmp", 1);
        ui.level = prefs.getBoolean("level", true);
        ui.vf = prefs.getInt("vf", 1) == 0 ? 0 : 1;   // The eye starts as it was left (yellow or rainbow); white (viewfinder off) never persists
        ui.vfLast = ui.vf;
        ui.peak = prefs.getBoolean("peak", true);
        ui.zebra = prefs.getBoolean("zebra", true);
        ui.snd = prefs.getBoolean("snd", true);
        ui.hap = prefs.getBoolean("hap", true);
        ui.png = prefs.getBoolean("png", true);
        ui.dng = prefs.getBoolean("dng", false);
        ui.afc = prefs.getBoolean("afc", false);
        ui.timer = prefs.getInt("timer", 0);
        ui.cropPreset = Math.max(0, Math.min(CameraUi.CROPN.length - 1, prefs.getInt("crop2", 0)));   // The custom ratio is not kept: it starts blank
        ui.cropW = 0;
        ui.cropH = 0;
        ui.cropZoom.pos = Math.max(0, Math.min(100, prefs.getInt("cropZ", 0)));
        ui.mtM = prefs.getInt("meter", 0);
        ui.speed.pos = Ruler.Speed.tickForMs(20);   // 20 ms
        ui.power.pos = 0;
        String saved = prefs.getString("state", null);
        if (saved != null) { ui.restoreState(saved); rulersReady = true; }
        locTag = ui.quick[1];                  // Location tagging stays as the button shows it
        cameraIndex = Math.max(0, Math.min(Math.max(0, lenses.size() - 1), prefs.getInt("lens", 0)));
        brightness(-1);
        ui.rot = prefs.getInt("rot", 2);
        shutterSound = new ShutterSound(this);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
    }

    /** Full-screen immersive mode: the insets controller on Android 11+, the old flags on Android 10. */
    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(android.view.WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    /** The display this activity is on. */
    @SuppressWarnings("deprecation")
    private android.view.Display screen() {
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.Display d = getDisplay();
            if (d != null) return d;
        }
        return getWindowManager().getDefaultDisplay();
    }

    @Override protected void onResume() {
        super.onResume();
        hideSystemBars();
        ioThread = new HandlerThread("dng");
        ioThread.start();
        io = new Handler(ioThread.getLooper());
        strobeThread = new HandlerThread("strobe", android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        strobeThread.start();
        strobe = new Handler(strobeThread.getLooper());
        shotThread = new HandlerThread("shot", android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        shotThread.start();
        shot = new Handler(shotThread.getLooper());
        manager.registerTorchCallback(torchCallback, main);
        Sensor s = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (s != null) sensors.registerListener(this, s, SensorManager.SENSOR_DELAY_UI);
        gl.onResume();
        glGot = false; glShown = false;        // The GPU view is shown again as soon as frames arrive
        gl.setVisibility(View.GONE);
        glFailed = false;
        camRetry = 0;
        rawSince = SystemClock.uptimeMillis();
        if (texture.isAvailable()) openCamera();
        main.post(ticker);
        if (gallery != null) gallery.refresh();   // Photos may have changed while the app was away
    }

    /** Keeps every setting, so the app comes back exactly as you left it. */
    private void saveAll() {
        if (lastCcm != null) getPreferences(MODE_PRIVATE).edit().putString("ccm" + cameraIndex, ccmText()).apply();
        getPreferences(MODE_PRIVATE).edit()
                .putString("state", ui.saveState())
                .putInt("lens", cameraIndex)
                .putInt("cmp", ui.cmp).putInt("meter", ui.mtM).putInt("timer", ui.timer)
                .apply();
    }

    @Override protected void onStop() {
        saveAll();
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (shutterSound != null) { shutterSound.release(); shutterSound = null; }
        super.onDestroy();
    }

    @Override protected void onPause() {
        main.removeCallbacks(wake);
        oneShot = waking = false;
        main.removeCallbacks(restart);   // Leaving the app cancels a waiting restart
        main.removeCallbacks(ticker);
        sensors.unregisterListener(this);
        ioThread.quitSafely();
        try { ioThread.join(); } catch (InterruptedException ignored) { }
        saveAll();
        manager.unregisterTorchCallback(torchCallback);
        externalTorchOff();
        closeCamera();
        gl.onPause();
        strobeThread.quitSafely();
        shotThread.quitSafely();
        super.onPause();
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        if (code == Gallery.READ_REQUEST) { if (gallery != null) gallery.refresh(); return; }
        if (r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) {
            if (texture.isAvailable()) openCamera();
        } else note("Camera permission is required");
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.getRepeatCount() == 0) shutter();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ---------- UI host ----------

    // Every change is written to storage shortly after, so it survives the app being killed or the phone restarting.
    private final Runnable saver = this::saveAll;

    /** MANUAL and FAST fire the camera's own pulse; CONT keeps the light on instead. */
    private boolean pulseMode() { int t = ui.power.tick(); return t >= 1 && t <= 2 && hasFlash(); }

    private int lastPower, lastSh = -1, lastSp = -1;

    /** MANUAL: shutter dial and flash speed dial are one value. FAST: fixed flash, speed dial locked. */
    private void flashModes() {
        int pw = ui.power.tick();
        ui.speed.enabled = pw == 1;
        if (pw == 1) {
            int sh = ui.shutter.tick(), sp = ui.speed.tick();
            if (lastPower != 1) { ui.speed.pos = Math.max(0, Math.min(Ruler.Speed.MAXT, Ruler.Speed.tickForMs(Ruler.Shutter.seconds(sh) * 1000))); ui.auto[1] = false; }
            else if (sp != lastSp) { ui.auto[1] = false; ui.shutter.nearest(Ruler.Speed.seconds(sp)); }
            else if (sh != lastSh) { ui.speed.pos = Math.max(0, Math.min(Ruler.Speed.MAXT, Ruler.Speed.tickForMs(Ruler.Shutter.seconds(sh) * 1000))); }
            lastSh = ui.shutter.tick(); lastSp = ui.speed.tick();
        }
        lastPower = pw;
    }

    @Override public void changed() {
        flashModes();
        main.removeCallbacks(saver);
        main.postDelayed(saver, 800);
        ui.invalidate();
        if (gl != null && glShown) { gl.setAssist(ui.assistMode()); gl.setZoom(ui.zoom, ui.zx, ui.zy); applyCrop(); }
        if (texture != null && (ui.zoom != aZoom || ui.zx != aZx || ui.zy != aZy)) { aZoom = ui.zoom; aZx = ui.zx; aZy = ui.zy; transform(); }   // The Android picture zooms with the same pinch
        if (gl != null && texture != null) syncGl();   // Yellow: switch between the Android and the RAW picture at once, not at the next tick
        if (updateQueued) return;
        updateQueued = true;
        main.postDelayed(() -> { updateQueued = false; updatePreview(); }, 33);
    }

    /** Pinch zoom and pan: nothing the camera does depends on them (the zoom is applied to the picture, and to the recorded window), so no new capture request is sent.
     *  A new repeating request while recording can make the camera skip frames, which is what panning used to cause. */
    @Override public void viewChanged() {
        ui.invalidate();
        if (gl != null && glShown) gl.setZoom(ui.zoom, ui.zx, ui.zy);
        if (texture != null && (ui.zoom != aZoom || ui.zx != aZx || ui.zy != aZy)) { aZoom = ui.zoom; aZx = ui.zx; aZy = ui.zy; transform(); }   // The Android picture zooms with the same pinch
        main.removeCallbacks(saver);
        main.postDelayed(saver, 800);
    }

    @Override public void shutter() {
        if (videoMode) { recordToggle(); return; }   // The volume keys are the record button in video mode
        takePhoto();
    }

    // ---------- video mode (Stage 2: switching and settings only; recording comes in Stage 3) ----------

    private boolean videoMode;
    private int capIndex = -1;                 // Lens the cached check belongs to
    private boolean capRunning;
    private RecordingStatusModel cap;          // The latest RAW video check for that lens

    @Override public void videoMode(boolean on) { videoMode = on; main.post(this::videoZoomLimit); }

    // ---------- recording ----------

    private volatile HevcRecorder rec;
    private boolean recording, recStarting;   // recStarting: the encoder is coming up in the background
    private long recStart;
    private int recFps;   // Frame rate the camera is asked for while recording; 0 = not recording

    @Override public boolean recording() { return recording; }

    @Override public void recordToggle() {
        if (!recording) { startRecording(); return; }
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Stop recording?")
                .setMessage("The video is saved and then checked. Recording carries on until you stop.")
                .setPositiveButton("Stop", (d, w) -> finishRecording(true))
                .setNegativeButton("Keep recording", null)
                .setOnDismissListener(d -> hideSystemBars())
                .show();
    }

    private void startRecording() {
        final RecordingStatusModel m = cap;
        if (m == null || !m.rawRecordingAvailable || m.encoderName == null || m.fpsChoices.isEmpty()) { ui.say(ui.videoWhy.isEmpty() ? "RAW VIDEO NOT AVAILABLE" : ui.videoWhy.toUpperCase(java.util.Locale.US)); return; }
        if (!ui.viewfinder() || session == null || reader == null || rawSize == null || !rawAdded) { ui.say("TURN THE EYE ON TO START"); return; }
        if (recStarting) return;
        if (busy || stillWaiting || saving > 0) { ui.say("WAIT FOR THE PHOTO TO SAVE"); return; }
        if (rawSize.getWidth() != m.rawW || rawSize.getHeight() != m.rawH) { capIndex = -1; ui.say("CHECKING THIS RAW SIZE, TRY AGAIN"); return; }
        if (!videoKey().equals(m.cropKey)) { capIndex = -1; checkVideoIfNeeded(); ui.say("CHECKING THIS CROP, TRY AGAIN"); return; }
        if (ccmArray() == null) { ui.say("WAITING FOR COLOUR DATA"); return; }
        final android.content.SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        int top = m.fpsChoices.get(m.fpsChoices.size() - 1);
        int fps = prefs.getInt("vfps", top);
        if (!m.fpsChoices.contains(fps)) fps = top;
        HevcRecorder.Config c = new HevcRecorder.Config();
        c.encoder = m.encoderName;
        c.srcW = rawSize.getWidth();
        c.srcH = rawSize.getHeight();
        c.outW = m.outW;
        c.outH = m.outH;
        c.fps = fps;
        c.bitrate = Math.max(m.bitrateMin, Math.min(600_000_000, prefs.getInt("vbps", 600_000_000)));   // Up to 600 Mbit/s; the encoder's own maximum is used if it refuses
        c.bitrateCap = m.bitrateMax;
        c.intra = prefs.getBoolean("vintra", true);
        c.eightBit = m.eightBit;
        c.cbr = m.cbrSupported && prefs.getBoolean("vcbr", false);
        c.orientation = recordingOrientation();
        c.develop = new HevcRecorder.Develop() {
            @Override public float[] levels() { return gl.devLevels(); }
            @Override public int[] cfa() { return gl.devCfa(); }
            @Override public float[] gain() { float[] g = ui.mono ? ui.autoGains : ui.gains; return new float[]{g[0], g[1], g[2]}; }   // MONO: the sliders are channel weights, not white balance
            @Override public float[] mono() { if (!ui.mono) return new float[]{0, 0, 0, 0}; float[] w = monoWeights(); return new float[]{w[0], w[1], w[2], 1f}; }
            @Override public float[] window() { float[] p = gl.sensorPoint(ui.zx, ui.zy); double[] b = videoWin(c.srcW, c.srcH); return new float[]{p[0] * c.srcW, p[1] * c.srcH, ui.zoom, (float) b[0], (float) b[1]}; }
            @Override public float[] ccm() { float[] k = ccmArray(); return k != null ? k : new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1}; }
        };
        final HevcRecorder r = new HevcRecorder(this, c);
        final int chosenFps = fps;
        recStarting = true;
        ui.say("STARTING...");
        // The encoder comes up on its own thread: the screen and the camera's frame delivery are not held meanwhile
        new Thread(() -> {
            final String err = r.start();
            main.post(() -> {
                recStarting = false;
                if (err != null) {
                    RecordingStatusModel f = new RecordingStatusModel();
                    f.add(RecordingStatusModel.Level.FAIL, "Recording could not start: " + err);
                    showModel("Recording", f.renderLines(), f.plainLines());
                    return;
                }
                if (session == null || reader == null || isFinishing()) {   // The camera went away while the encoder started
                    r.stop((report, uri) -> { });
                    return;
                }
                recFps = chosenFps;
                recStart = SystemClock.uptimeMillis();
                recording = true;
                ui.rec = true;
                ui.recSecs = 0;
                rec = r;
                updatePreview();   // Ask the camera for the chosen frame rate
                ui.say("RECORDING");
            });
        }, "rec-start").start();
    }

    /** Ends the recording (also when the camera closes or the app leaves): the file is closed, checked, and the result is shown. */
    private void finishRecording(boolean refresh) {
        if (!recording) return;
        final HevcRecorder r = rec;
        recording = false;
        rec = null;
        recFps = 0;
        ui.rec = false;
        ui.say("SAVING VIDEO...");
        if (refresh) updatePreview();
        if (r == null) return;
        r.stop((report, uri) -> main.post(() -> {
            try {
                java.io.File dir = new java.io.File(getExternalFilesDir(null), "reports");
                dir.mkdirs();
                java.io.File f = new java.io.File(dir, (r.fileName().isEmpty() ? "recording" : r.fileName().replace(".mp4", "")) + ".txt");
                java.io.FileOutputStream o = new java.io.FileOutputStream(f);
                o.write(report.plainLines().getBytes("UTF-8"));
                o.close();
                report.info("Report saved: " + f.getAbsolutePath());
            } catch (Exception e) { report.info("The report could not be saved: " + e.getMessage()); }
            ui.say("VIDEO SAVED");
            showModel("Recording result", report.renderLines(), report.plainLines());
        }));
    }

    private int recordingOrientation() {
        int held = ui.rot == 2 ? devDeg : ui.rot == 1 ? 270 : 0;
        int display = (360 - held) % 360;
        int sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        boolean front = chars.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT;
        return (front ? sensor + display : sensor - display + 360) % 360;
    }

    /** A scrolling, copyable text window. */
    private void showModel(String title, CharSequence text, final String plain) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextColor(0xFFC9CED6);
        tv.setPadding(40, 24, 40, 8);
        tv.setTextIsSelectable(true);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(title)
                .setView(sv)
                .setPositiveButton("Close", null)
                .setNeutralButton("Copy", (d, w) -> ((android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                        .setPrimaryClip(android.content.ClipData.newPlainText(title, plain)))
                .setOnDismissListener(d -> hideSystemBars())
                .show();
    }

    /** The RAW / encoder check at the chosen video size (4K 3840x2160 or 1080p 1920x1080; 4K falls back to 1080p when the sensor or the encoder cannot do it). */
    private RecordingStatusModel videoCheck(Lens lens, Size rs, Size ps, boolean running) {
        String want = getPreferences(MODE_PRIVATE).getString("vres", "4k");
        for (int attempt = 0; ; attempt++) {
            RecordingStatusModel m = new RecordingStatusModel();
            try {
                RawCapabilityChecker.check(m, lens, rs, ps, running);
                int[] ra = videoRatio();
                int[] w0 = CropMath.window(m.rawW, m.rawH, ra[0], ra[1], 0);   // The crop window at zoom 1 (null = the whole frame)
                double w0w = w0 == null ? m.rawW : w0[2], w0h = w0 == null ? m.rawH : w0[3];
                int[] big = CropMath.outSize(ra[0], ra[1], 2160);
                boolean k4 = want.equals("4k") && attempt == 0 && w0w >= big[0] && w0h >= big[1];   // 4K only where the sensor has the pixels for this ratio
                int[] os = CropMath.outSize(ra[0], ra[1], k4 ? 2160 : 1080);
                m.wantW = os[0];
                m.wantH = os[1];
                EncoderCapabilityChecker.check(m);
            } catch (Throwable t) {
                m.add(RecordingStatusModel.Level.FAIL, "The check stopped: " + t);
            }
            m.finish();
            if (m.encoderName != null || attempt > 0 || m.wantH != 2160) { m.cropKey = videoKey(); return m; }
        }
    }

    /** The ratio video uses: the crop ratio, and the sensor frame's own shape when the crop is off. */
    private int[] videoRatio() {
        int p = ui.cropPreset;
        if (p >= 1 && p < CameraUi.CROPR.length) return CameraUi.CROPR[p];
        if (p == CameraUi.CROPR.length && ui.cropW > 0 && ui.cropH > 0) return new int[]{ui.cropW, ui.cropH};
        if (ui.srcW > 0 && ui.srcH > 0) return new int[]{ui.srcW, ui.srcH};   // OFF is the sensor's own shape (the 4:3 chip is OFF on a 4:3 sensor)
        return new int[]{4, 3};
    }

    private String videoKey() { int[] r = videoRatio(); return r[0] + ":" + r[1] + ":" + getPreferences(MODE_PRIVATE).getString("vres", "4k"); }

    /** The crop window (ratio and crop zoom) in sensor pixels: {width, height}. */
    private double[] videoWin(int sw, int sh) {
        int[] r = videoRatio();
        int[] w = CropMath.window(sw, sh, r[0], r[1], ui.cropZoom.tick());
        return w == null ? new double[]{sw, sh} : new double[]{w[2], w[3]};
    }

    /** Video mode: a ratio needs at most the pixels the sensor has at the chosen video height (4K, or 1080p). */
    @Override public boolean cropAllowed(int rw, int rh) {
        if (!ui.videoMode || ui.srcW <= 0 || ui.srcH <= 0 || rw <= 0 || rh <= 0) return true;
        boolean k4 = getPreferences(MODE_PRIVATE).getString("vres", "4k").equals("4k") && ui.srcW >= 3840 && ui.srcH >= 2160;
        int[] os = CropMath.outSize(rw, rh, k4 ? 2160 : 1080);
        int[] w0 = CropMath.window(ui.srcW, ui.srcH, rw, rh, 0);
        double ww = w0 == null ? ui.srcW : w0[2], wh = w0 == null ? ui.srcH : w0[3];
        return ww >= os[0] && wh >= os[1];
    }

    /** Video mode: crop zoom and pinch zoom together never go past what the sensor has (one sensor pixel per output pixel); the viewfinder shows the recorded window. */
    private void videoZoomLimit() {
        if (!ui.videoMode) { ui.videoZoomMax = 8f; ui.cropZoom.max = 100; applyCrop(); return; }   // Photo mode: the dial's full 1.00x to 2.00x
        int[] rr = videoRatio();
        if (ui.cropPreset != 0 && !cropAllowed(rr[0], rr[1])) {   // A ratio picked earlier that this video size cannot do: back to the sensor's own shape
            ui.cropPreset = 0; ui.cropW = 0; ui.cropH = 0;
            ui.say("CROP SET TO OFF: THE SENSOR HAS TOO FEW PIXELS FOR THAT RATIO AT THIS VIDEO SIZE");
        }
        final RecordingStatusModel m = cap;
        if (m == null || m.rawW <= 0 || ui.srcW <= 0) { ui.videoZoomMax = 2f; ui.cropZoom.max = 100; applyCrop(); return; }
        int[] r = videoRatio();
        int outH = m.outH > 0 ? m.outH : (getPreferences(MODE_PRIVATE).getString("vres", "4k").equals("4k") ? 2160 : 1080);
        int[] os = CropMath.outSize(r[0], r[1], outH);
        int[] w0 = CropMath.window(ui.srcW, ui.srcH, r[0], r[1], 0);
        double w0w = w0 == null ? ui.srcW : w0[2], w0h = w0 == null ? ui.srcH : w0[3];
        double zmax = Math.max(1.0, Math.min(w0w / os[0], w0h / os[1]));
        double lim = Math.min(zmax, 2.0);   // What the sensor has, and never more than 2x in video
        int maxPos = (int) Math.floor((lim - 1.0) * 100 + 1e-6);
        ui.cropZoom.max = maxPos;   // The zoom dial itself ends here
        if (ui.cropZoom.pos > maxPos) ui.cropZoom.pos = maxPos;
        double cz = 1.0 + ui.cropZoom.tick() / 100.0;
        ui.videoZoomMax = (float) Math.max(1.0, lim / cz);   // Pinch zoom on top of the dial stays inside the same limit
        if (ui.zoom > ui.videoZoomMax) {
            ui.zoom = ui.videoZoomMax;
            ui.zx = Math.max(.5f / ui.zoom, Math.min(1 - .5f / ui.zoom, ui.zx));
            ui.zy = Math.max(.5f / ui.zoom, Math.min(1 - .5f / ui.zoom, ui.zy));
            if (gl != null) gl.setZoom(ui.zoom, ui.zx, ui.zy);
        }
        applyCrop();
    }

    /** The crop ratio or the video size changed: the encoder is asked again for the new size. */
    private void videoCropChanged() {
        videoZoomLimit();
        if (ui.videoMode && cap != null && !videoKey().equals(cap.cropKey) && !recording) { capIndex = -1; checkVideoIfNeeded(); }
    }

    /** Runs the RAW video check once per lens, in the background, so holding the shutter can decide at once. */
    private void checkVideoIfNeeded() {
        if (capRunning || lenses.isEmpty() || capIndex == cameraIndex) return;
        capRunning = true;
        capIndex = cameraIndex;
        ui.videoOk = false;
        final int idx = cameraIndex;
        final Lens lens = lenses.get(cameraIndex);
        final Size knownRaw = rawSize;   // The size the camera really uses, once it has been open; otherwise the largest
        new Thread(() -> {
            final RecordingStatusModel m = videoCheck(lens, knownRaw, null, false);
            main.post(() -> {
                capRunning = false;
                if (idx != cameraIndex) { capIndex = -1; return; }   // The lens changed meanwhile: check again for the new one
                cap = m;
                videoZoomLimit();
                if (ui.videoMode && m.outH == 1080 && getPreferences(MODE_PRIVATE).getString("vres", "4k").equals("4k")) ui.say("4K NEEDS MORE SENSOR PIXELS THAN THIS CROP HAS: 1080p");
                ui.videoOk = m.rawRecordingAvailable;
                ui.videoWhy = m.reason == null ? "" : m.reason;
                ui.invalidate();
            });
        }, "rawcap-bg").start();
    }

    /** Video mode: the settings button. Values are stored now and used by the recorder in Stage 3; they apply to the next recording. */
    @Override public void videoSettings() {
        final RecordingStatusModel m = cap;
        final android.content.SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(40, 24, 40, 8);
        // The settings always open. What this phone cannot do is marked, and the values are stored for when it can.
        final boolean ok = m != null && m.rawRecordingAvailable && m.encoderName != null;
        if (!ok) {
            addLine(box, "RAW recording is not available" + (m == null || m.reason == null ? "." : ": " + m.reason), 0xFFFF5252, false);
            addLine(box, "You can still set these. Items marked unsupported may not apply on this phone.", 0xFF8A8F99, false);
        }
        addLine(box, "\nResolution", 0xFFFFFFFF, true);
        final String wantRes = prefs.getString("vres", "4k");
        final boolean have4k = ok && m.rawW >= 3840 && m.rawH >= 2160;
        RadioGroup resGroup = new RadioGroup(this);
        RadioButton r4 = new RadioButton(this), r1 = new RadioButton(this);
        r4.setText("4K (3840x2160)" + (have4k ? "" : "  (not available on this phone)"));
        r1.setText("1080p (1920x1080)");
        r4.setTextColor(0xFFC9CED6); r1.setTextColor(0xFFC9CED6);
        resGroup.addView(r4); resGroup.addView(r1);
        (wantRes.equals("4k") ? r4 : r1).setChecked(true);
        r4.setOnClickListener(v -> { prefs.edit().putString("vres", "4k").apply(); capIndex = -1; videoZoomLimit(); checkVideoIfNeeded(); });
        r1.setOnClickListener(v -> { prefs.edit().putString("vres", "1080").apply(); capIndex = -1; videoZoomLimit(); checkVideoIfNeeded(); });
        box.addView(resGroup);
        if (ok) {
            addLine(box, String.format(java.util.Locale.US, "Recording %dx%d now. The height stays 1080 or 2160 in every crop ratio, the width follows the ratio. Zoom stops where the sensor has no more pixels.", m.outW, m.outH), 0xFF8A8F99, false);
        }
        addLine(box, "\nBit depth", 0xFFFFFFFF, true);
        if (ok && m.eightBit) {
            addLine(box, "8-bit (HEVC Main): selected", 0xFF3DFF6E, false);
            addLine(box, "10-bit (HEVC Main10): unsupported on this phone, so 8-bit is used.", 0xFF8A8F99, false);
        } else if (ok) {
            addLine(box, "10-bit (HEVC Main10): selected", 0xFF3DFF6E, false);
            addLine(box, "8-bit (HEVC Main): used automatically only when this phone has no Main10 encoder.", 0xFF8A8F99, false);
        } else {
            addLine(box, "10-bit (HEVC Main10): unsupported on this phone", 0xFFFF5252, false);
            addLine(box, "8-bit (HEVC Main): not available either.", 0xFFFF5252, false);
        }

        final int minM = ok ? (int) Math.ceil(m.bitrateMin / 1e6) : 5, maxM = 600;
        final String limit = ok ? " (this encoder reports up to " + (int) (m.bitrateMax / 1e6) + "; more is tried, and its own maximum is used if it refuses)" : " (not verified on this phone)";
        int cur = prefs.getInt("vbps", 600_000_000) / 1_000_000;
        cur = Math.max(minM, Math.min(maxM, cur));
        addLine(box, "\nBit rate", 0xFFFFFFFF, true);
        final TextView rate = addLine(box, cur + " Mbps" + limit, 0xFFC9CED6, false);
        SeekBar bar = new SeekBar(this);
        bar.setMax(maxM - minM);
        bar.setProgress(cur - minM);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar b, int p, boolean user) {
                rate.setText((minM + p) + " Mbps" + limit);
                if (user) prefs.edit().putInt("vbps", (minM + p) * 1_000_000).apply();   // Stored in bits per second
            }
            @Override public void onStartTrackingTouch(SeekBar b) { }
            @Override public void onStopTrackingTouch(SeekBar b) { }
        });
        box.addView(bar);

        addLine(box, "\nFrame coding", 0xFFFFFFFF, true);
        CheckBox intra = new CheckBox(this);
        intra.setText("All-intra (every frame is a keyframe)");
        intra.setTextColor(0xFFC9CED6);
        intra.setChecked(prefs.getBoolean("vintra", true));
        intra.setOnCheckedChangeListener((b, on) -> prefs.edit().putBoolean("vintra", on).apply());
        box.addView(intra);

        addLine(box, "\nBit rate mode", 0xFFFFFFFF, true);
        if (ok && m.cbrSupported) {
            CheckBox cbr = new CheckBox(this);
            cbr.setText("CBR (constant bit rate)");
            cbr.setTextColor(0xFFC9CED6);
            cbr.setChecked(prefs.getBoolean("vcbr", false));
            cbr.setOnCheckedChangeListener((b, on) -> prefs.edit().putBoolean("vcbr", on).apply());
            box.addView(cbr);
        } else addLine(box, ok ? "CBR is unavailable on this encoder. Its default mode is used." : "CBR: unsupported or not verified on this phone.", 0xFF8A8F99, false);

        java.util.List<Integer> choices = ok && !m.fpsChoices.isEmpty() ? m.fpsChoices : java.util.Arrays.asList(24, 25, 30, 48, 50, 60, 120);
        addLine(box, ok ? "\nFrame rate (RAW and encoder both support it at " + m.outW + "x" + m.outH + ")" : "\nFrame rate (not verified on this phone)", 0xFFFFFFFF, true);
        int top = choices.get(choices.size() - 1);
        int fps = prefs.getInt("vfps", top);
        if (!choices.contains(fps)) fps = top;
        RadioGroup rg = new RadioGroup(this);
        for (final int f : choices) {
            RadioButton rb = new RadioButton(this);
            rb.setText(f + " fps");
            rb.setTextColor(0xFFC9CED6);
            rb.setId(1000 + f);
            rg.addView(rb);
            if (f == fps) rb.setChecked(true);
            rb.setOnClickListener(v -> prefs.edit().putInt("vfps", f).apply());
        }
        box.addView(rg);

        addLine(box, "\nAudio gain", 0xFFFFFFFF, true);
        addLine(box, "Unavailable until audio recording is added (Stage 4).", 0xFF8A8F99, false);
        addLine(box, "\nChanges apply to the next recording.", 0xFF8A8F99, false);
        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Video settings")
                .setView(sv)
                .setPositiveButton("Close", null)
                .setOnDismissListener(d -> hideSystemBars())
                .show();
    }

    private TextView addLine(LinearLayout box, String text, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(color);
        t.setTextSize(bold ? 14 : 13);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(t);
        return t;
    }
    @Override public void lensPick(int index) { if (recording) { ui.say("STOP RECORDING FIRST"); return; } if (index < allLenses.size() && allLenses.get(index).usable) switchLens(lenses.indexOf(allLenses.get(index))); else note(allLenses.get(index).problem); }

    private Gallery gallery;

    /** Swipe right: every photo in DCIM/RawCam, newest first, turned to match how the phone is held. */
    @Override public void swipeRight() {
        if (gallery == null) {
            gallery = new Gallery(this);
            root.addView(gallery, new FrameLayout.LayoutParams(-1, -1));
        }
        turnGallery();
        gallery.open();
    }

    private void turnGallery() {
        if (gallery != null) gallery.turn(ui.rot == 2 ? devDeg : ui.rot == 1 ? 270 : 0, root.getWidth(), root.getHeight());
    }

    @Override public void onBackPressed() {
        if (gallery != null && gallery.isOpen()) gallery.back(); else super.onBackPressed();
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == Gallery.WRITE_REQUEST && gallery != null) gallery.writeAnswered(result == RESULT_OK);
        if (code == FOLDER_REQUEST && result == RESULT_OK && data != null && data.getData() != null) folderPicked(data.getData());
    }

    // The system slider is a gamma curve over linear brightness; use the same curve so our slider lines up with it.
    private static float linearToSlider(float v) {
        final float R = .5f, A = .17883277f, B = .28466892f, C = .55991073f;
        v = Math.max(0f, Math.min(1f, v));
        return v <= 1f / 12 ? R * (float) Math.sqrt(12 * v) : A * (float) Math.log(12 * v - B) + C;
    }

    private static float sliderToLinear(float s) {
        final float R = .5f, A = .17883277f, B = .28466892f, C = .55991073f;
        s = Math.max(0f, Math.min(1f, s));
        return s <= R ? (s / R) * (s / R) / 12f : ((float) Math.exp((s - C) / A) + B) / 12f;
    }

    private float systemSlider() {
        try {
            if (Build.VERSION.SDK_INT >= 34) {   // What the screen is really doing right now, auto-brightness included
                try {   // BrightnessInfo is not in the SDK we compile against, so it is read by name
                    Object bi = screen().getClass().getMethod("getBrightnessInfo").invoke(screen());
                    if (bi != null) return Math.max(.01f, linearToSlider(bi.getClass().getField("brightness").getFloat(bi)));
                } catch (Throwable ignored) { }
            }
            float lin = android.provider.Settings.System.getFloat(getContentResolver(), "screen_brightness_float", -1f);
            if (lin >= 0) return Math.max(.01f, linearToSlider(lin));
            int v = android.provider.Settings.System.getInt(getContentResolver(), android.provider.Settings.System.SCREEN_BRIGHTNESS, 128);
            int max = v > 2047 ? 4095 : v > 255 ? 2047 : 255;      // Some phones use a bigger scale than 0..255
            return Math.max(.01f, linearToSlider(Math.min(1f, v / (float) max)));
        } catch (Throwable t) { return .5f; }
    }

    /** level 0..1 = our slider (same scale as the system one); negative = back to the system brightness. */
    @Override public void brightness(float level) {
        if (level < 0) { ui.brightOverride = false; ui.bright = systemSlider(); }
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        // Never above 1: the curve gives 1.0000001 at the top, which Android rejects and falls back to the dimmer system setting
        lp.screenBrightness = level < 0 ? WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE : Math.min(1f, sliderToLinear(level));
        getWindow().setAttributes(lp);
    }

    private void applyCrop() {
        if (gl == null || ui.srcW <= 0 || ui.srcH <= 0) return;
        final RecordingStatusModel vm = cap;
        if (ui.videoMode && vm != null && vm.outW > 0) {   // The viewfinder shows the window that is recorded
            double[] b = videoWin(ui.srcW, ui.srcH);
            gl.setCrop((float) Math.min(1.0, b[0] / ui.srcW), (float) Math.min(1.0, b[1] / ui.srcH));
            return;
        }
        int[] w = ui.cropWindow(ui.srcW, ui.srcH);
        gl.setCrop(w == null ? 1f : w[2] / (float) ui.srcW, w == null ? 1f : w[3] / (float) ui.srcH);
    }

    private static final int FOLDER_REQUEST = 7;
    private android.widget.EditText prefixInput;   // Never seen: it only feeds the keyboard into the Settings page

    /** Settings > Save in: the Files app's folder picker, starting at the current folder. */
    private void pickFolder() {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        pick.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, android.provider.DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", "primary:" + Saving.folder(this)));
        try { startActivityForResult(pick, FOLDER_REQUEST); }
        catch (android.content.ActivityNotFoundException e) { tell("No Files app found"); }
    }

    private void folderPicked(Uri tree) {
        String folder = Saving.fromTree(android.provider.DocumentsContract.getTreeDocumentId(tree));
        if (folder == null) { tell("Choose a folder inside DCIM or Pictures on internal storage"); return; }
        Saving.storeFolder(this, folder);
        showSaving();
        if (gallery != null) gallery.refresh();
    }

    private void tell(String s) { android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_LONG).show(); }

    /** Puts the saved choices on the Settings page. */
    private void showSaving() {
        ui.saveDir = Saving.folder(this);
        ui.namePrefix = Saving.prefix(this);
        ui.nameFormat = Saving.format(this);
        ui.invalidate();
    }

    private void editPrefix() {
        if (prefixInput == null) {
            prefixInput = new android.widget.EditText(this);
            prefixInput.setAlpha(0f);
            prefixInput.setSingleLine(true);
            prefixInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
            prefixInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            prefixInput.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(40)});
            prefixInput.setOnEditorActionListener((v, action, event) -> { endPrefix(); return true; });
            prefixInput.addTextChangedListener(new android.text.TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
                @Override public void afterTextChanged(android.text.Editable s) {
                    Saving.storePrefix(MainActivity.this, s.toString());
                    showSaving();
                }
            });
            root.addView(prefixInput, new FrameLayout.LayoutParams(1, 1));
        }
        prefixInput.setText(Saving.prefix(this));
        prefixInput.setSelection(prefixInput.length());
        prefixInput.setVisibility(View.VISIBLE);
        prefixInput.requestFocus();
        ui.prefixEditing = true;
        ui.invalidate();
        prefixInput.post(() -> ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                .showSoftInput(prefixInput, 0));
    }

    private void endPrefix() {
        if (prefixInput != null) {
            ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                    .hideSoftInputFromWindow(prefixInput.getWindowToken(), 0);
            prefixInput.clearFocus();
            prefixInput.setVisibility(View.GONE);
        }
        ui.prefixEditing = false;
        ui.invalidate();
        hideSystemBars();
    }

    @Override public void setting(String key) {
        switch (key) {
            case "savein": endPrefix(); pickFolder(); return;
            case "prefix": editPrefix(); return;
            case "prefixDone": endPrefix(); return;
            case "format": Saving.storeFormat(this, ui.nameFormat); return;
            case "rawcap": showRawReport(); return;
            default: break;
        }
        android.content.SharedPreferences.Editor e = getPreferences(MODE_PRIVATE).edit();
        switch (key) {
            case "cmp": e.putInt("cmp", ui.cmp); break;
            case "crop": videoCropChanged(); e.putInt("crop2", ui.cropPreset < CameraUi.CROPR.length ? ui.cropPreset : 0).putInt("cropZ", ui.cropZoom.tick()); break;
            case "meter": e.putInt("meter", ui.mtM); break;
            case "vf": e.putInt("vf", ui.vfLast); break;
            case "level": e.putBoolean("level", ui.level); break;
            case "peak": e.putBoolean("peak", ui.peak); break;
            case "zebra": e.putBoolean("zebra", ui.zebra); break;
            case "snd": e.putBoolean("snd", ui.snd); if (ui.snd && shutterSound != null) shutterSound.shoot(0); break;   // Plays once so you can hear it
            case "hap": e.putBoolean("hap", ui.hap); break;
            case "png": e.putBoolean("png", ui.png); e.putBoolean("dng", ui.dng); break;
            case "dng": e.putBoolean("dng", ui.dng); e.putBoolean("png", ui.png); break;
            case "rot": e.putInt("rot", ui.rot); break;
            case "afc":
                e.putBoolean("afc", ui.afc);
                if (ui.afc) {   // Continuous focus: forget any earlier one-shot result so nothing stays pinned or shown as locked
                    afRegion = null; ui.afTouch = false;
                    afFrozen = -1f; afSearching = false; main.removeCallbacks(afTimeout);
                }
                changed();
                break;
            case "timer": e.putInt("timer", ui.timer); break;
            default: break;
        }
        e.apply();
    }

    /** Settings > RAW video capability: reads the camera, encoder and EGL limits off the main thread and shows them. Records nothing. */
    private void showRawReport() {
        if (lenses.isEmpty()) { note("No RAW lens to check"); return; }
        final Lens lens = lenses.get(cameraIndex);
        final Size rs = rawSize, ps = previewSize;
        final boolean running = camera != null && session != null && reader != null;
        note("Checking RAW video support...");
        new Thread(() -> {
            final RecordingStatusModel m = videoCheck(lens, rs, ps, running);
            main.post(() -> {
                TextView tv = new TextView(this);
                tv.setText(m.render());
                tv.setTextSize(12);
                tv.setTypeface(Typeface.MONOSPACE);
                tv.setTextColor(0xFFC9CED6);
                tv.setPadding(40, 24, 40, 8);
                tv.setTextIsSelectable(true);
                ScrollView sv = new ScrollView(this);
                sv.addView(tv);
                new android.app.AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                        .setTitle("RAW video capability")
                        .setView(sv)
                        .setPositiveButton("Close", null)
                        .setNeutralButton("Copy", (d, w) -> ((android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                                .setPrimaryClip(android.content.ClipData.newPlainText("RAW video capability", m.plain())))
                        .setOnDismissListener(d -> hideSystemBars())
                        .show();
            });
        }, "rawcap").start();
    }

    @Override public void quick(int index, boolean on) {
        if (index == 0 && ui.oisOk) {   // Image stabilisation: the app restarts every time it is tapped (many phones only take an OIS change from a fresh start)
            main.removeCallbacks(restart);
            main.post(restart);
        }
        if (index == 3) {   // Viewfinder: off closes the camera, on opens it again
            if (on) {
                camRetry = 0;
                if (recording) updatePreview();   // The camera stayed open for the recording
                else if (!oneShot && texture.isAvailable()) openCamera();
            } else if (recording) {
                updatePreview();                  // White while recording: the camera keeps recording, only the picture goes
            } else if (!busy && !stillWaiting && saving == 0) {
                closeCamera();
            } else oneShot = true;   // A photo is under way: close as soon as it is out of the camera
        }
        if (index == 1) {
            locTag = on;
            if (on && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, 2);
        }
    }

    /**
     * Closes and reopens the whole app with the saved settings. A shot in progress finishes first. While PNGs are still
     * waiting in the memory buffer only the screen is rebuilt, because ending the process would lose them.
     */
    private final Runnable restart = new Runnable() {
        @Override public void run() {
            if (busy || saving > 0) { main.postDelayed(this, 300); return; }
            saveAll();
            getPreferences(MODE_PRIVATE).edit().commit();   // On disk before the process ends
            ioThread.quitSafely();                          // Lets a DNG that is still being written finish
            try { ioThread.join(); } catch (InterruptedException ignored) { }
            if (HELD.get() > 0) { recreate(); return; }
            externalTorchOff();
            closeCamera();
            startActivity(Intent.makeRestartActivityTask(getComponentName()));
            Runtime.getRuntime().exit(0);
        }
    };

    @Override public void previewRect(int left, int top, int width, int height) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) stage.getLayoutParams();
        lp.leftMargin = left;
        lp.topMargin = top;
        lp.width = width;
        lp.height = height;
        stage.setLayoutParams(lp);
        stage.post(this::fitPreview);
    }

    /** Per-channel weights of the gray picture; the sliders act like a color filter. */
    /** White / black level for the PNG as LibRaw numbers {black, saturation}; {-1, -1} when both are blank (Auto). */
    private int[] userLevels() {
        if (ui.wLv < 0 && ui.bLv < 0) return new int[]{-1, -1};
        BlackLevelPattern bp = chars == null ? null : chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
        Integer wl = chars == null ? null : chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
        if (bp == null || wl == null) return new int[]{-1, -1};
        float sum = 0;
        for (int i = 0; i < 4; i++) sum += bp.getOffsetForIndex(i % 2, i / 2);
        int black = ui.bLv >= 0 ? ui.bLv : Math.round(sum / 4);
        int white = ui.wLv > 0 ? ui.wLv : wl;
        return new int[]{black, Math.max(white, black + 1)};
    }

    private float[] monoWeights() {
        float[] w = ui.mono ? ui.monoGains() : CameraUi.DEFAULT;
        float n = .3f * CameraUi.DEFAULT[0] + .59f * CameraUi.DEFAULT[1] + .11f * CameraUi.DEFAULT[2];
        return new float[]{.3f * w[0] / n, .59f * w[1] / n, .11f * w[2] / n};
    }

    // ---------- camera ----------

    private void findLenses() {
        lenses.clear();
        allLenses = Lens.find(manager);
        for (Lens l : allLenses) if (l.usable) lenses.add(l);
    }

    // Viewfinder off: the camera stays closed. A press of the shutter opens it for one photo and closes it again.
    private boolean oneShot;       // The camera is open (or opening) only for a photo
    private boolean waking;        // ... and that photo has not been started yet
    private long wakeSince, readySince;
    private int frames;            // Frames completed since the camera was opened

    private boolean cameraWanted() { return ui.viewfinder() || oneShot; }

    private final Runnable wake = new Runnable() {
        @Override public void run() {
            long now = SystemClock.uptimeMillis();
            if (session == null) {
                if (now - wakeSince > 8000) { note("The camera did not open"); dropOneShot(); }
                else main.postDelayed(this, 100);
                return;
            }
            if (readySince == 0) { readySince = now; aeMoving = false; meanLuma = -1; setBusy(true); }
            long open = now - readySince;
            // A moment for exposure, white balance and focus to settle, but never a long wait
            boolean ae = (ui.auto[1] || ui.auto[2]) && !ui.aeLock && !ui.fullManual();
            boolean af = ui.auto[0] && ui.focus.enabled && !ui.afc;
            boolean settled = open >= 900 && (!ae || !aeMoving && aeWait == 0 && frames > 8) && (!af || !afSearching && afFrozen >= 0);
            if (!settled && open < 3000) { main.postDelayed(this, 100); return; }
            waking = false;
            if ((ui.png || !ui.dng) && !roomInBuffer()) { dropOneShot(); return; }
            bandWarning();
            bracket.clear();
            bracket.add(0);
            countdown = ui.timer;
            tick.run();
        }
    };

    private void startOneShot() {
        if (saving >= 2) { note("Still saving the last photos"); return; }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        oneShot = waking = true;
        camRetry = 0;
        wakeSince = SystemClock.uptimeMillis();
        readySince = 0;
        setBusy(true);
        if (texture.isAvailable()) openCamera();   // Otherwise it opens as soon as the preview surface exists
        main.removeCallbacks(ticker);
        main.post(ticker);             // Exposure is measured again at once, not at the idle pace
        main.postDelayed(wake, 100);
    }

    /** Gives up on (or finishes) the one-photo opening and closes the camera if the viewfinder is off. */
    private void dropOneShot() {
        main.removeCallbacks(wake);
        oneShot = waking = false;
        if (!ui.viewfinder()) closeCamera();
        setBusy(false);
    }

    /** Closes the camera once the photo is out of it (the image must be in RAM before the reader goes). */
    private void endOneShot() {
        if (oneShot && !waking && !busy && saving == 0 && !stillWaiting && bracket.isEmpty()) dropOneShot();
    }

    private void imageReleased() {
        saving--;
        endOneShot();
    }

    private int camRetry;   // Attempts since the last picture arrived
    private final Runnable reopen = this::openCamera;

    /** The camera did not come back (often because the phone had not released it yet): try again, a little later each time. */
    private void retryCamera(String why) {
        note(why);
        closeCamera();
        if (camRetry < 5) main.postDelayed(reopen, 400L * ++camRetry);
        else if (oneShot) dropOneShot();
    }

    private void openCamera() {
        main.removeCallbacks(reopen);
        if (camera != null || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        if (lenses.isEmpty()) {   // On the first start the list was made before the camera permission existed: look again now
            findLenses();
            cameraIndex = Math.max(0, Math.min(lenses.size() - 1, getPreferences(MODE_PRIVATE).getInt("lens", 0)));
        }
        if (lenses.isEmpty()) {
            note("No RAW lens available");
            return;
        }
        if (lastCcm == null) lastCcm = savedCcm();   // So manual RGB looks the same as before the app was closed
        final int gen = ++generation;
        try {
            Lens lens = lenses.get(cameraIndex);
            String id = lens.openId;
            chars = lens.chars;
            android.hardware.camera2.params.StreamConfigurationMap map =
                    chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            rawSize = largest(map.getOutputSizes(ImageFormat.RAW_SENSOR));
            ui.srcW = rawSize.getWidth();
            ui.srcH = rawSize.getHeight();
            double ratio = (double) rawSize.getWidth() / rawSize.getHeight();
            previewSize = null;
            for (Size s : map.getOutputSizes(SurfaceTexture.class)) {
                if (s.getWidth() > 1920 || Math.abs((double) s.getWidth() / s.getHeight() - ratio) > 0.03) continue;
                if (previewSize == null || s.getWidth() > previewSize.getWidth()) previewSize = s;
            }
            if (previewSize == null) previewSize = new Size(640, 480);
            buildRulers();
            fitPreview();
            configureGl();
            afRegion = null;
            if (!cameraWanted()) { ui.invalidate(); return; }   // Viewfinder off: ready, but the camera stays closed
            reader = ImageReader.newInstance(rawSize.getWidth(), rawSize.getHeight(), ImageFormat.RAW_SENSOR, 12);
            if (frameHandler == null) {
                HandlerThread ft = new HandlerThread("raw-frames", android.os.Process.THREAD_PRIORITY_DISPLAY);
                ft.start();
                frameHandler = new Handler(ft.getLooper());
            }
            reader.setOnImageAvailableListener(r -> {
                Image img;
                try { img = r.acquireNextImage(); } catch (IllegalStateException e) { return; }
                if (img == null) return;
                // Preview and recording frames never wait for the screen: they are handled right here, on the frame thread.
                // A photo being taken goes the old way, on the main thread.
                if (!stillWaiting) {
                    if (rawAdded) deliverFrame(img); else img.close();
                    return;
                }
                main.post(() -> onRawImage(img));
            }, frameHandler);
            manager.openCamera(id, new CameraDevice.StateCallback() {
                public void onOpened(CameraDevice d) {
                    if (gen != generation) { d.close(); return; }
                    camera = d;
                    startPreview(gen);
                }
                public void onDisconnected(CameraDevice d) { d.close(); if (gen == generation) retryCamera("Camera disconnected"); }
                public void onError(CameraDevice d, int e) {
                    d.close();
                    if (gen == generation) retryCamera("Camera error " + e);
                }
            }, main);
        } catch (CameraAccessException | IllegalArgumentException | IllegalStateException | SecurityException e) {
            retryCamera("Lens failed: " + e.getMessage());
        }
    }

    /** Main thread, a photo is being taken: the photo is the frame whose timestamp matches the exposure that was started for it. */
    private void onRawImage(Image img) {
        boolean photo = stillWaiting && (!rawAdded || stillTs == -2 || img.getTimestamp() == stillTs);
        if (photo) {
            if (pendingImage != null) pendingImage.close();
            pendingImage = img;
            saveIfReady();
        } else if (rawAdded) deliverFrame(img);
        else img.close();
    }

    /** A preview or recording frame: to the GPU viewfinder, and while recording to the recorder too (shared, no copy). */
    private void deliverFrame(Image img) {
        HevcRecorder recorder = rec;
        if (recorder == null) { gl.submit(RawFrame.of(img)); return; }
        long t = SystemClock.uptimeMillis();
        // The viewfinder gets every frame the recorder can spare, a slower one when the GPU is busy, a trickle when it is hidden
        long gap = !glShown ? 250 : recorder.backlog() > 1 ? 1000 : recorder.loadMs() < 22 ? 20 : 60;
        if (t - lastShare >= gap) {
            lastShare = t;
            RawFrame[] two = RawFrame.share(img, 2);
            recorder.submit(two[0]);
            gl.submit(two[1]);
        } else recorder.submit(RawFrame.of(img));
    }

    private void startPreview(final int gen) {
        try {
            SurfaceTexture st = texture.getSurfaceTexture();
            st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            previewSurface = new Surface(st);
            preview = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            preview.addTarget(previewSurface);
            CameraCaptureSession.StateCallback callback = new CameraCaptureSession.StateCallback() {
                public void onConfigured(CameraCaptureSession s) {
                    if (gen != generation) return;
                    session = s;
                    updatePreview();
                    main.postDelayed(() -> searchAf(), 400);
                }
                public void onConfigureFailed(CameraCaptureSession s) {
                    if (gen == generation) retryCamera("This lens could not start");
                }
            };
            String physical = lenses.get(cameraIndex).physicalId;
            List<OutputConfiguration> outputs = new ArrayList<>();
            for (Surface surface : new Surface[]{previewSurface, reader.getSurface()}) {
                OutputConfiguration output = new OutputConfiguration(surface);
                if (physical != null) output.setPhysicalCameraId(physical);
                outputs.add(output);
            }
            SessionConfiguration config = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, getMainExecutor(), callback);
            try {   // Many phones read OIS only when the session is created, so it goes in as a session parameter
                CaptureRequest.Builder sessionParams = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                applyOis(sessionParams);
                config.setSessionParameters(sessionParams.build());
            } catch (CameraAccessException | RuntimeException ignored) { }
            camera.createCaptureSession(config);
        } catch (CameraAccessException | IllegalArgumentException | IllegalStateException e) { retryCamera("Lens failed: " + e.getMessage()); }
    }

    /** OIS follows the quick toggle, in every request. Only modes the lens lists are set. */
    private void applyOis(CaptureRequest.Builder b) {
        boolean canOn = false, canOff = false;
        int[] ois = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        if (ois != null) for (int m : ois) {
            if (m == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) canOn = true;
            if (m == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF) canOff = true;
        }
        if (ui.quick[0] && canOn) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON);
        else if (!ui.quick[0] && canOff) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF);
    }

    /** True when the active lens lists optical stabilisation as available (ON). */
    private boolean hasOisOn() {
        int[] ois = chars == null ? null : chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        if (ois == null) return false;
        for (int m : ois) if (m == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) return true;
        return false;
    }

    /** True when this lens can really switch OIS on and off. */
    private boolean hasOisChoice() {
        int[] ois = chars == null ? null : chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        if (ois == null) return false;
        boolean on = false, off = false;
        for (int m : ois) {
            if (m == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) on = true;
            if (m == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF) off = true;
        }
        return on && off;
    }

    private void closeCamera() {
        if (recording) finishRecording(false);   // Never lose a recording: it is closed, saved and checked first
        main.removeCallbacks(reopen);
        frames = 0;
        afFrozen = lastFd = -1f;   // Focus found on this lens means nothing to the next one
        afSearching = false;
        main.removeCallbacks(afTimeout);
        cancelTimer();
        main.removeCallbacks(shoot);
        main.removeCallbacks(lightOff);
        torch = false;
        generation++;
        if (session != null) session.close();
        if (camera != null) camera.close();
        if (pendingImage != null) pendingImage.close();
        if (reader != null) reader.close();
        if (previewSurface != null) previewSurface.release();
        rawAdded = false;
        if (gl != null) gl.clear();
        session = null; camera = null; reader = null; previewSurface = null;
        pendingImage = null; pendingResult = null;
        setBusy(false);
    }

    private int flashMax() {
        if (Build.VERSION.SDK_INT >= 35 && chars != null) {
            Integer m = chars.get(new CameraCharacteristics.Key<>("android.flash.info.strengthMaximumLevel", Integer.class));
            return m == null ? 1 : m;
        }
        return 1;
    }

    /** Writes the current dial settings into a request. Preview exposure is capped so long shutters stay usable. */
    private void apply(CaptureRequest.Builder b, boolean still) {
        long exposure = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE).clamp(ui.shutter.ns(ui.shutter.tick()));
        int iso = ui.iso.value(ui.iso.tick());
        Range<Integer> isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        iso = Math.max(isoRange.getLower(), Math.min(isoRange.getUpper(), iso));
        if (still && evOffset != 0) {
            Range<Long> limits = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            exposure = limits.clamp((long) (exposure * Math.pow(2, evOffset)));
        }
        // MANUAL flash with the shutter on Auto: the exposure follows the flash speed dial, as before. With a manual shutter the shutter dial rules.
        if (still && ui.power.tick() == 1 && hasFlash()) {
            Range<Long> lim = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            exposure = lim.clamp((long) (Ruler.Speed.seconds(ui.speed.tick()) * 1e9));
            if (ui.auto[2]) iso = isoRange.getLower();
        }
        final long minFrame = recFps > 0 ? 1_000_000_000L / recFps : 33_333_333L;
        exposure = Math.min(exposure, longestExposure());   // Whatever set it (dial, EV, flash speed): never outlast the longest frame
        if (!still && exposure > 500_000_000L) {
            iso = (int) Math.min(isoRange.getUpper(), iso * (exposure / 500_000_000.0));
            exposure = 500_000_000L;
        }
        if (!still && recFps > 0 && exposure > minFrame) {   // Recording: a frame never lasts longer than the chosen rate; ISO makes up the light
            iso = (int) Math.min(isoRange.getUpper(), iso * (exposure / (double) minFrame));
            exposure = minFrame;
        }
        if (!still) { askedExposure = exposure; askedIso = iso; }
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure);
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(exposure, minFrame));
        if (!still && recFps > 0) {   // Recording: a fixed frame-rate range (min == max), where the camera offers one
            Range<Integer>[] ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (ranges != null) for (Range<Integer> fr : ranges) if (fr.getLower() == recFps && fr.getUpper() == recFps) { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fr); break; }
        }
        // Torch rather than a single pulse: many phones will not fire a pulse with auto exposure off.
        // Hardware pulse: the camera's own flash driver fires one short pulse inside this exposure, timed by the sensor.
        boolean pulse = still && pulseMode();
        // CONT: the camera itself keeps the light on in the viewfinder and in every photo.
        boolean cont = ui.power.tick() == 4 && hasFlash();
        // HYBRID: full-power light that starts with the shutter, covers the whole exposure and stays on only long enough to finish the sensor readout.
        boolean hss = false;   // HYBRID drives the LED directly (one second on, then off), not through the camera request
        b.set(CaptureRequest.FLASH_MODE, pulse ? CameraMetadata.FLASH_MODE_SINGLE
                : (torch || cont || hss) ? CameraMetadata.FLASH_MODE_TORCH : CameraMetadata.FLASH_MODE_OFF);
        if ((torch || pulse || cont || hss) && Build.VERSION.SDK_INT >= 35 && flashMax() > 1)
            b.set(new CaptureRequest.Key<>("android.flash.strengthLevel", Integer.class), flashMax());
        if (ui.auto[0] && ui.focus.enabled && !ui.afc && afFrozen >= 0 && !afSearching) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, ui.focus.clampDiopters(afFrozen));
        } else if (ui.auto[0] && ui.focus.enabled) {
            b.set(CaptureRequest.CONTROL_AF_MODE, !ui.afc ? CameraMetadata.CONTROL_AF_MODE_AUTO : CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            if (afRegion != null) b.set(CaptureRequest.CONTROL_AF_REGIONS, new MeteringRectangle[]{afRegion});
        } else {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
            // Only a lens that can focus manually gets a distance (0 = infinity .. closest focus, in diopters)
            if (ui.focus.enabled) b.set(CaptureRequest.LENS_FOCUS_DISTANCE, ui.focus.clampDiopters((float) ui.focus.diopters(ui.focus.tick())));
        }
        b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
        b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO);
        // Stabilization: optical (OIS) follows the quick toggle; electronic (EIS / preview stabilization) is always off.
        applyOis(b);
        int[] eis = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
        if (eis != null) {
            for (int m : eis) {
                if (m == CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF) {
                    b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
                    break;
                }
            }
        }
        if (ui.gainsManual() && !ui.mono && lastCcm != null) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF);
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX);
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, lastCcm);
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, new RggbChannelVector(ui.gains[0], ui.gains[1], ui.gains[1], ui.gains[2]));
        } else {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO);
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_FAST);
        }
    }

    private final CameraCaptureSession.CaptureCallback meter = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest q, TotalCaptureResult r) {
            frames++;
            Long sk = r.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);   // Time the sensor takes to start the last row after the first
            if (sk != null && sk > 0) skewNs = sk;
            Integer gotIso = r.get(CaptureResult.SENSOR_SENSITIVITY);
            Long gotExposure = r.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            aeApplied = gotIso != null && gotExposure != null && Math.abs(gotIso - askedIso) <= askedIso * .1
                    && Math.abs(gotExposure - askedExposure) <= askedExposure * .1;
            if (ui.gainsManual() && !ui.mono && lastCcm == null) {
                // Manual RGB with no matrix saved yet: take the camera's once its white balance has settled
                ColorSpaceTransform c = r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
                Integer awb = r.get(CaptureResult.CONTROL_AWB_STATE);
                boolean settled = awb != null && (awb == CaptureResult.CONTROL_AWB_STATE_CONVERGED || awb == CaptureResult.CONTROL_AWB_STATE_LOCKED);
                if (c != null && (settled || ++ccmWait > 30)) { lastCcm = c; changed(); }
            } else if (!(ui.gainsManual() && !ui.mono)) {
                ColorSpaceTransform c = r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
                if (c != null) lastCcm = c;
                RggbChannelVector g = r.get(CaptureResult.COLOR_CORRECTION_GAINS);
                if (g != null) {
                    float green = (g.getGreenEven() + g.getGreenOdd()) / 2f;
                    float[] v = {g.getRed() / green, 1f, g.getBlue() / green};
                    for (int i = 0; i < 3; i++) {
                        ui.autoGains[i] = Math.max(CameraUi.LO, Math.min(CameraUi.HI, v[i]));
                        if (ui.rgbAuto) ui.gains[i] = ui.autoGains[i];
                    }
                }
            }
            if (ui.auto[0] && ui.focus.enabled) {
                Float d = r.get(CaptureResult.LENS_FOCUS_DISTANCE);
                if (d != null) { lastFd = d; ui.focus.nearest(d); }
                Integer st = r.get(CaptureResult.CONTROL_AF_STATE);
                boolean done = st != null && (st == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                        || st == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED);
                boolean current = Integer.valueOf(afRun).equals(q.getTag());
                if (current && st != null && st == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN) afSawScan = true;
                // Freeze only after the new search has really run: an old "locked" state must not pin the lens at its previous distance
                long since = SystemClock.uptimeMillis() - afSearchStart;
                if (afSearching && current && done && since > 150 && (afSawScan || since > 900)) freezeAf();
                if (afFrozen >= 0) ui.afLocked = true;
                else {
                    ui.afLocked = st != null && (st == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                            || st == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED);
                }
            }
        }
    };

    // After a focus search the lens is pinned at the distance it found (AF off), so nothing can make it hunt again.
    private float lastFd = -1f, afFrozen = -1f;
    private boolean afSearching, afSawScan;
    private int afRun;   // Counts focus searches; each request carries the number of the latest one
    private long afSearchStart;
    private final Runnable afTimeout = () -> { if (afSearching) freezeAf(); };

    private void freezeAf() {
        afSearching = false;
        main.removeCallbacks(afTimeout);
        if (lastFd >= 0) { afFrozen = lastFd; changed(); }
    }

    private void updatePreview() {
        ui.invalidate();
        if (session == null) return;
        try {
            if (!ui.viewfinder() && !busy && !recording) {      // Viewfinder off: stop streaming to save power (never while recording)
                if (rawAdded) { preview.removeTarget(reader.getSurface()); rawAdded = false; gl.clear(); }
                session.stopRepeating();
                return;
            }
            boolean want = (ui.viewfinder() && !glFailed || recording) && reader != null && gl != null;
            if (want && !rawAdded) { preview.addTarget(reader.getSurface()); rawAdded = true; rawSince = SystemClock.uptimeMillis(); glGot = false; }
            else if (!want && rawAdded) { preview.removeTarget(reader.getSurface()); rawAdded = false; gl.clear(); }
            apply(preview, false);
            session.setRepeatingRequest(preview.build(), meter, main);
        } catch (CameraAccessException | IllegalStateException e) { note(e.getMessage()); }
    }

    // ---------- capture ----------

    private final Runnable tick = new Runnable() {
        public void run() {
            if (countdown <= 0) {
                ui.countdown = "";
                capture();
                return;
            }
            ui.countdown = String.valueOf(countdown--);
            ui.invalidate();
            main.postDelayed(this, 1000);
        }
    };

    private int saving;   // Photos not yet copied from the camera into RAM; up to two may queue behind a new shot

    private long skewNs;   // 0 = this phone does not report it

    /** A flash photo whose exposure is shorter than the rolling-shutter skew can never be lit across the whole frame. */
    private void bandWarning() {
        int t = ui.power.tick();
        if (t < 1 || t > 2 || !hasFlash()) return;   // HSS lights every row, so it needs no warning
        long exp = t == 1 ? (long) (Ruler.Speed.seconds(ui.speed.tick()) * 1e9) : ui.auto[1] ? 0 : ui.shutter.ns(ui.shutter.tick());
        if (skewNs > 0 && exp > 0 && exp < skewNs)
            note("Flash may light only a band: exposure " + Math.round(exp / 1e6) + " ms is shorter than this sensor's readout (" + Math.round(skewNs / 1e6) + " ms)");
    }

    private void takePhoto() {
        if (busy || waking) return;
        if (!ui.viewfinder() && camera == null) { if (!oneShot) startOneShot(); return; }
        if (session == null) return;
        bandWarning();
        if (saving >= 2) { note("Still saving the last photos"); return; }
        if ((ui.png || !ui.dng) && !roomInBuffer()) return;
        setBusy(true);
        bracket.clear();
        bracket.add(0);
        countdown = ui.timer;
        if (ui.viewfinder()) tick.run();               // No handler hop: start straight away
        else main.postDelayed(tick, 300);              // A stopped viewfinder gets a moment to wake
    }

    private void cancelTimer() {
        bracket.clear();
        main.removeCallbacks(tick);
        countdown = 0;
        if (ui != null) { ui.countdown = ""; ui.invalidate(); }
    }

    private final java.util.HashMap<String, Boolean> flashCache = new java.util.HashMap<>();
    private java.util.ArrayList<String> flashIdCache;

    private boolean hasFlash() {
        // Ask the camera that is opened: a lens inside it may not report the LED itself.
        // Cached: each lookup is a call into the camera service and was repeated on every shot.
        String open = lenses.get(cameraIndex).openId;
        Boolean known = flashCache.get(open);
        if (known != null) return known;
        try {
            boolean has = Boolean.TRUE.equals(manager.getCameraCharacteristics(open).get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
            flashCache.put(open, has);
            return has;
        } catch (CameraAccessException | IllegalArgumentException e) { return false; }
    }

    private final Runnable shoot = this::shootNow;

    private void capture() {
        if (session == null || bracket.isEmpty()) { setBusy(false); return; }
        evOffset = bracket.poll();
        boolean wantFlash = pulseMode();
        if (ui.power.tick() == 3 && hasFlash()) flashShot();   // HYBRID: LED on with the shutter, off after one second
        else if (wantFlash) {
            // Hardware pulse: one clean pulse, fired by the camera inside the photo; its length and timing are fixed by the phone.
            torch = false;
            shootNow();
        }
        else if (wantFlash && hasFlash()) flashShot();
        else {
            if (wantFlash) note("This lens has no flash");
            shootNow();
        }
    }

    /** Flash ON, then the capture starts, then Flash OFF after 1 / frequency seconds. The LED is driven on its own, like a strobe app. */
    private void flashShot() {
        externalTorch = false;
        if (externalFailed) { flashPath("Flash: only through the camera"); cameraFlash(); return; }
        // The LED is one part shared by the back cameras. Some phones refuse it through the camera that is open but
        // Allow it through another back camera id, so every candidate is tried and the one that works is remembered.
        if (flashIdCache == null) {   // The LED-capable ids never change: look them up once, not on every shot
            java.util.ArrayList<String> found = new java.util.ArrayList<>();
            try {
                for (String id : manager.getCameraIdList()) {
                    CameraCharacteristics cc = manager.getCameraCharacteristics(id);
                    if (Boolean.TRUE.equals(cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) found.add(id);
                }
                flashIdCache = found;
            } catch (CameraAccessException ignored) { }
            if (flashIdCache == null) flashIdCache = found;
        }
        java.util.ArrayList<String> ids = new java.util.ArrayList<>();
        if (torchId != null) ids.add(torchId);
        String open = lenses.get(cameraIndex).openId;
        if (!ids.contains(open)) ids.add(open);
        for (String id : flashIdCache) if (!ids.contains(id)) ids.add(id);
        tryTorch(ids, 0);
    }

    private String lastFlashPath = "";

    /** Tells which way the LED is being driven, once per change, so it is clear what the phone allowed. */
    private void flashPath(String s) {
        if (!s.equals(lastFlashPath)) { lastFlashPath = s; note(s); }
    }

    private int torchLevels(String id) {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                Integer m = manager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL);
                return m == null ? 1 : m;
            }
        } catch (CameraAccessException | IllegalArgumentException ignored) { }
        return 1;
    }

    /** LED on at the flash power from the dial, or full power on phones with a single level. */
    private boolean torchOn(String id) {
        try {
            int max = torchLevels(id);
            if (Build.VERSION.SDK_INT >= 33 && max > 1)
                manager.turnOnTorchWithStrengthLevel(id, max);
            else manager.setTorchMode(id, true);
            return true;
        } catch (CameraAccessException | IllegalArgumentException e) { return false; }
    }

    private volatile long onCallNs = 2_000_000L;

    private void tryTorch(final java.util.List<String> ids, final int i) {
        if (i >= ids.size()) { externalFailed = true; torchId = null; flashPath("Flash: only through the camera (tried " + ids.size() + " LED ids)"); cameraFlash(); return; }
        final String id = ids.get(i);
        if (!torchOn(id)) { tryTorch(ids, i + 1); return; }
        main.postDelayed(() -> {
            if (litIds.contains(id)) {
                torchId = id; externalTorch = true;
                int lv = torchLevels(id);
                flashPath("Flash: direct LED control via camera " + id + (lv > 1 ? ", " + lv + " power levels" : ", ONE power level (intensity can't change)"));
                shootNow();
                return;
            }
            try { manager.setTorchMode(id, false); } catch (CameraAccessException | IllegalArgumentException ignored) { }
            tryTorch(ids, i + 1);
        }, 80);
    }

    /** This phone will not let the LED be driven while the camera is open, so the camera lights it: on just before the exposure, off as soon as it ends. */
    private void cameraFlash() {
        externalTorch = false;
        torch = true;
        updatePreview();
        main.postDelayed(shoot, 60);
    }

    private boolean latencyShown;

    private void reportLatency() {
        if (latencyShown) return;
        latencyShown = true;
        final long ms10 = Math.round((onCallNs + offCallNs) / 100_000.0);
        main.post(() -> note("LED switch time on this phone: about " + (ms10 / 10.0) + " ms, so flashes shorter than that are not possible"));
    }

    private volatile long offCallNs = 2_000_000L;   // How long a "LED off" call takes to reach the LED, measured from the previous ones

    /** Turns the LED off at an exact moment (System.nanoTime), starting the call early by the measured call time. Runs on its own thread. */
    private void stopFlashAt(final long targetNano) {
        final String id = torchId != null ? torchId : lenses.get(cameraIndex).openId;
        strobe.post(() -> {
            long start = targetNano - offCallNs, left;
            while ((left = start - System.nanoTime()) > 0) {
                if (left > 4_000_000L) SystemClock.sleep(1);
            }
            long t0 = System.nanoTime();
            try { manager.setTorchMode(id, false); } catch (CameraAccessException | IllegalArgumentException ignored) { }
            long took = Math.max(200_000L, Math.min(40_000_000L, System.nanoTime() - t0));
            offCallNs = (offCallNs * 3 + took) / 4;
            externalTorch = false;
            reportLatency();
        });
    }

    private void externalTorchOff() {
        if (!externalTorch || strobe == null) return;
        final String id = torchId != null ? torchId : lenses.get(cameraIndex).openId;
        strobe.post(() -> {
            try { manager.setTorchMode(id, false); } catch (CameraAccessException | IllegalArgumentException ignored) { }
            externalTorch = false;
        });
    }

    private void torchOff() {
        if (!torch) return;
        torch = false;
        updatePreview();
    }

    /** The LED stays lit for at least the flash speed, counted from the start of the exposure. */
    private final Runnable lightOff = this::torchOff;

    private void shootNow() {
        if (session == null) { setBusy(false); return; }
        shotStart = SystemClock.uptimeMillis();
        stillWaiting = true;
        stillTs = -1;
        if (ui.snd && shutterSound != null) {
            // A long manual exposure opens the shutter now and closes it when the exposure ends
            long ns = ui.auto[1] ? 0 : ui.shutter.ns(ui.shutter.tick());
            shutterSound.shoot(ns / 1_000_000L);
        }
        try {
            CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(reader.getSurface());
            apply(b, true);
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON);
            // Hardware pulse: clear the preview frames still queued in the camera, so the photo (and its flash) starts at once
            // instead of waiting behind them. The preview is restarted right after the photo is queued.
            final boolean pulseShot = pulseMode();
            if (pulseShot) { try { session.abortCaptures(); } catch (CameraAccessException | IllegalStateException ignored) { } }
            b.setTag("photo");
            Long expo = b.get(CaptureRequest.SENSOR_EXPOSURE_TIME);
            ui.longShot = expo != null && expo >= 500_000_000L;
            ui.invalidate();
            glHold = SystemClock.uptimeMillis() + 3000 + (long) (Ruler.Speed.seconds(ui.speed.tick()) * 1000);
            List<CaptureRequest> burst = new ArrayList<>();
            if (pulseShot) {
                // The phone fires the hardware pulse early in its own request, ahead of that request's exposure. So the photo
                // is taken WITHOUT flash, and a small flash-only frame follows it: its pulse lands inside the photo's exposure.
                // The speed dial is the delay: a longer gap of filler between them moves the pulse later.
                b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF);
                burst.add(b.build());
                Range<Long> lim = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
                Range<Integer> ir = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
                Long maxFd = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION);
                long minFd = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputMinFrameDuration(SurfaceTexture.class, previewSize);
                long delay = ui.power.tick() == 1 ? (long) (Ruler.Speed.seconds(ui.speed.tick()) * 1e9) : 0;   // Only MANUAL uses the dial as delay
                if (delay >= minFd) {
                    CaptureRequest.Builder f = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                    f.addTarget(previewSurface);
                    f.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
                    f.set(CaptureRequest.SENSOR_EXPOSURE_TIME, lim.getLower());
                    f.set(CaptureRequest.SENSOR_SENSITIVITY, ir.getLower());
                    f.set(CaptureRequest.SENSOR_FRAME_DURATION, maxFd == null ? delay : Math.min(maxFd, delay));
                    f.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF);
                    f.setTag("filler");
                    burst.add(f.build());
                }
                CaptureRequest.Builder p = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                p.addTarget(previewSurface);
                p.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
                p.set(CaptureRequest.SENSOR_EXPOSURE_TIME, Math.max(lim.getLower(), 1_000_000L));
                p.set(CaptureRequest.SENSOR_SENSITIVITY, ir.getLower());
                p.set(CaptureRequest.SENSOR_FRAME_DURATION, minFd);
                p.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_SINGLE);
                p.setTag("pulse");
                burst.add(p.build());
                flashPath("Hardware flash: the speed dial is the delay (longer = flash later in the exposure)");
            } else burst.add(b.build());
            session.captureBurst(burst, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest q, long timestamp, long frame) {
                    if (!"photo".equals(q.getTag())) return;
                    stillTs = timestamp;
                    double flashLen = ui.power.tick() == 3 ? 1.0 : Ruler.Speed.seconds(ui.speed.tick());
                    if (externalTorch) {
                        // The flash is timed from the moment the shutter really opened (the sensor timestamp), not from when this callback ran.
                        long late = 0;
                        Integer src = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
                        if (src != null && src == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME)
                            late = Math.max(0L, Math.min(200_000_000L, SystemClock.elapsedRealtimeNanos() - timestamp));
                        else {   // Unknown source: most phones still use the monotonic clock, so use it when the result is believable
                            long m = System.nanoTime() - timestamp;
                            if (m >= 0 && m <= 200_000_000L) late = m;
                        }
                        long base = System.nanoTime() - late;
                        stopFlashAt(base + (long) (flashLen * 1e9));
                    }
                    else if (torch && ui.power.tick() == 3) { main.removeCallbacks(lightOff); main.postDelayed(lightOff, Math.round(flashLen * 1000)); }   // Cut the LED while the exposure is still running
                }
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest q, TotalCaptureResult r) {
                    if ("pulse".equals(q.getTag())) {
                        Integer fs = r.get(CaptureResult.FLASH_STATE);
                        if (fs == null || fs != CaptureResult.FLASH_STATE_FIRED) main.post(() -> note("Phone did not fire the hardware pulse"));
                        return;
                    }
                    if ("filler".equals(q.getTag()) || "warm".equals(q.getTag())) return;
                    main.post(() -> finishShot(r));
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest q, CaptureFailure f) {
                    if ("photo".equals(q.getTag())) main.post(() -> failShot());
                }
            }, shot);
            // The preview was aborted before this burst (pulse and hybrid): restart it, which also turns the light off after the last tail frame.
            if (pulseShot) updatePreview();
        } catch (CameraAccessException | RuntimeException e) { torchOff(); setBusy(false); note(String.valueOf(e.getMessage())); updatePreview(); }
    }

    /** Main thread: the photo's exposure is done. */
    private void finishShot(TotalCaptureResult r) {
        main.postDelayed(stillWatch, 2000);
        if (externalTorch) { if (ui.power.tick() == 3) main.postDelayed(this::externalTorchOff, 1200); else externalTorchOff(); }   // Failsafe if the start callback never came
        boolean hy = ui.power.tick() == 3;
        long keep = (hy ? 1000 : (long) (Ruler.Speed.seconds(ui.speed.tick()) * 1000)) - (SystemClock.uptimeMillis() - shotStart);
        if (torch) main.postDelayed(lightOff, hy ? Math.max(0, keep) : 0);
        String physical = lenses.get(cameraIndex).physicalId;
        pendingResult = physical == null ? r : r.getPhysicalCameraResults().get(physical);
        if (pendingResult == null) { setBusy(false); note("This lens returned no RAW data"); return; }
        saveIfReady();
    }

    /** Main thread: the camera could not take the photo. */
    private void failShot() {
        stillWaiting = false;
        externalTorchOff();
        torchOff();
        bracket.clear();
        setBusy(false);
        note("Capture failed");
    }

    /** The memory buffer is half of the system RAM (8192 MB of system memory: 4096 MB buffer). */
    private long bufferBytes() {
        android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
        ((android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE)).getMemoryInfo(mi);
        return mi.totalMem / 2;
    }

    /** Is there room for one more DNG to wait in RAM for its PNG? */
    private boolean roomInBuffer() {
        long one = rawSize.getWidth() * (long) rawSize.getHeight() * 2 + (1 << 20);
        long waiting = HELD.get() + saving * one;
        if (waiting == 0) return true;   // One photo is always allowed
        if (waiting + one > bufferBytes()) { note("Memory buffer full: wait for the PNGs to finish"); return false; }
        android.app.ActivityManager.MemoryInfo m = new android.app.ActivityManager.MemoryInfo();
        ((android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE)).getMemoryInfo(m);
        if (m.lowMemory || m.availMem < m.threshold + (400L << 20)) { note("Phone is low on RAM: wait for the PNGs to finish"); return false; }
        return true;
    }

    private void saveIfReady() {
        if (pendingImage == null || pendingResult == null) return;
        final Image image = pendingImage;
        final CaptureResult result = pendingResult;
        final Long shotExposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        final Integer shotIso = result.get(CaptureResult.SENSOR_SENSITIVITY);
        final long exposureNs = shotExposure == null ? 0 : shotExposure;
        final int isoUsed = shotIso == null ? 0 : shotIso;
        final CameraCharacteristics c = chars;
        final int orientation = exifOrientation();
        final boolean wantPng = ui.png || !ui.dng;
        final boolean keepDng = ui.dng;
        final float[] monoW = ui.mono ? monoWeights() : null;
        final int[] lv = userLevels();
        final int userBlack = ui.bLv >= 0 ? ui.bLv : -1;                       // Only what was typed goes into the DNG tags
        final int userWhite = ui.wLv > 0 ? Math.max(ui.wLv, Math.max(userBlack, 0) + 1) : -1;
        final int fullW = image.getWidth(), fullH = image.getHeight();
        final boolean cropOn = ui.cropWindow(fullW, fullH) != null;
        final int cropPreset = ui.cropPreset, cropW = ui.cropW, cropH = ui.cropH, cropZoom = ui.cropZoom.tick();
        final android.location.Location where = locTag ? lastLocation() : null;
        final android.content.Context app = getApplicationContext();
        final String folder = Saving.folder(app);   // Read once, so a DNG and its PNG always land together
        pendingImage = null;
        pendingResult = null;
        stillWaiting = false;
        stillTs = -1;
        main.removeCallbacks(stillWatch);
        saving++;
        setBusy(false);                          // The next photo can be taken while this one is still being copied
        io.post(() -> {
            ContentValues v = new ContentValues();
            final String base = Saving.nextName(app);
            long held = 0;                // The DNG in the memory buffer, waiting for its PNG
            int heldLength = 0;
            boolean freed = false;        // The camera's image has been given back
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, base + ".dng");
            v.put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
            Uri uri = null;
            String error = null;
            try (DngCreator dng = new DngCreator(c, result)) {
                dng.setOrientation(orientation);
                if (where != null) dng.setLocation(where);
                java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                dng.writeImage(bytes, image);
                image.close();            // The photo is in RAM: the camera gets its buffer back before anything is written
                freed = true;
                main.post(this::imageReleased);
                byte[] file = bytes.toByteArray();
                String note = DngPatch.apply(file, userBlack, userWhite);
                int width = fullW, height = fullH;   // Size of the image in the DNG
                if (cropOn) {
                    DngCrop.Result r = DngCrop.apply(file, (w, h) -> CameraUi.cropWindow(w, h, cropPreset, cropW, cropH, cropZoom));
                    if (r.problem == null) { file = r.file; width = r.width; height = r.height; }
                    else { final String why = r.problem; main.post(() -> note("Not cropped: " + why)); }
                }
                if (note != null) main.post(() -> note("DNG tags: " + note));
                if (wantPng) {            // Into the memory buffer first, then the storage writes
                    held = Raw.hold(file);
                    if (held != 0) { heldLength = file.length; HELD.addAndGet(heldLength); }
                    else main.post(() -> note("No RAM left: no PNG for this photo"));
                }
                if (keepDng) {
                    byte[] saving = file;
                    if (monoW != null) {   // MONO: only the one-channel DNG is saved. The PNG still develops from the color bytes
                        String why;
                        try {
                            byte[] gray = wantPng ? file.clone() : file;
                            why = MonoDng.apply(gray, monoW, 0, 0, width, height);
                            if (why == null) saving = gray;
                        } catch (OutOfMemoryError e) { why = "out of memory"; }
                        if (why != null) { final String problem = why; main.post(() -> note("Mono failed, saved the color DNG: " + problem)); }
                    }
                    uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                    try (OutputStream out = getContentResolver().openOutputStream(uri)) { out.write(saving); }
                }
            } catch (Exception | OutOfMemoryError e) {
                error = e.getMessage();
                if (uri != null) getContentResolver().delete(uri, null, null);
                if (held != 0) { Raw.release(held); HELD.addAndGet(-heldLength); held = 0; }
            } finally {
                if (!freed) { image.close(); main.post(this::imageReleased); }
            }
            final Uri saved = uri;
            final String failure = error;
            final boolean developing = held != 0;
            if (developing) {
                final long input = held;
                final int length = heldLength;
                CONVERTER.execute(() -> convertToPng(app, input, length, folder, base, 1.0, monoW, lv, exposureNs, isoUsed));
            }
            main.post(() -> {
                if (failure != null) { note("Save failed: " + failure); return; }
                if (gallery != null) gallery.refresh();
                if (keepDng) note("DNG saved to " + folder); else if (developing) note("Developing PNG…");
            });
        });
    }

    /** Runs on its own thread: LibRaw develop, then publish the PNG next to the DNG. */
    private void convertToPng(android.content.Context app, long held, int length, String folder, String base, double zoom, float[] monoW, int[] lv,
                              long exposureNs, int iso) {
        java.io.File png = new java.io.File(app.getCacheDir(), base + ".png");
        String message;
        try {
            String error = Raw.convertHeld(held, length, png.getPath(), zoom, monoW, lv[0], lv[1]);
            if (error != null) {
                message = "PNG failed: " + error;
            } else {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, base + ".png");
                v.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
                Uri uri = app.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                try (OutputStream out = app.getContentResolver().openOutputStream(uri);
                     java.io.FileInputStream in = new java.io.FileInputStream(png)) {
                    PngExif.copy(in, out, exposureNs, iso);
                } catch (Exception e) {
                    app.getContentResolver().delete(uri, null, null);
                    throw e;
                }
                main.post(() -> { if (gallery != null) gallery.refresh(); });
                message = "PNG saved";
            }
        } catch (Throwable t) {
            message = "PNG failed: " + t.getMessage();
        } finally {
            png.delete();
            Raw.release(held);
            HELD.addAndGet(-length);
        }
        final String shown = message;
        android.util.Log.i("RawCam", shown);
    }

    private int exifOrientation() {
        // AUTO: use how the phone is actually held (the screen itself is locked to portrait); otherwise always portrait.
        int held = ui.rot == 2 ? devDeg : ui.rot == 1 ? 270 : 0;   // Landscape: phone turned with its top to the left
        int display = (360 - held) % 360;
        int sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        boolean front = chars.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT;
        int degrees = (front ? sensor + display : sensor - display + 360) % 360;
        if (degrees == 90) return android.media.ExifInterface.ORIENTATION_ROTATE_90;
        if (degrees == 180) return android.media.ExifInterface.ORIENTATION_ROTATE_180;
        if (degrees == 270) return android.media.ExifInterface.ORIENTATION_ROTATE_270;
        return android.media.ExifInterface.ORIENTATION_NORMAL;
    }

    // ---------- dials ----------

    /** Longest exposure the active camera can use: its exposure range, tightened by its longest frame duration. */
    private long longestExposure() {
        long hi = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE).getUpper();
        Long maxFrame = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION);
        return maxFrame != null && maxFrame > 0 ? Math.min(hi, maxFrame) : hi;
    }

    /** Whether the active camera accepts a manual focus distance: AF can be switched off and manual sensor/lens control exists. */
    private boolean manualFocusSupported() {
        int[] modes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (modes != null) {
            boolean off = false;
            for (int m : modes) off |= m == CameraMetadata.CONTROL_AF_MODE_OFF;
            if (!off) return false;
        }
        int[] caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps == null) return false;
        for (int c : caps) if (c == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) return true;
        return false;
    }

    /** Sets each ruler's limits from this lens, keeping the values you had when you switch lens. */
    private void buildRulers() {
        ui.oisOk = hasOisOn();
        double seconds = rulersReady ? Ruler.Shutter.seconds(ui.shutter.tick()) : 1.0 / 60;
        double isoNow = rulersReady ? ui.iso.value(ui.iso.tick()) : 400;
        // Read the distance off the dial itself: diopters() is capped by the lens, which is not known yet at startup
        int focusTick = ui.focus.tick();
        double diopters = rulersReady && focusTick != Ruler.Focus.INF ? 1.0 / Ruler.Focus.meters(focusTick) : 0;
        Range<Long> exposure = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Range<Integer> isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        Float closest = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        // Exposure range, tightened by the longest frame the sensor can run (a frame must hold the whole exposure)
        ui.shutter.limit(exposure.getLower(), longestExposure());
        ui.shutter.nearest(seconds);
        ui.iso.limit(isoRange.getLower(), isoRange.getUpper());
        ui.iso.nearest(isoNow);
        ui.focus.limit(closest == null ? 0 : closest, manualFocusSupported());
        ui.focus.nearest(diopters);
        ui.power.enabled = Boolean.TRUE.equals(chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
        if (!ui.power.enabled) ui.power.pos = 0;
        ui.lens = lenses.get(cameraIndex).name.replaceAll(" \\(.*", "");
        if (!ui.focus.enabled) ui.auto[0] = false;
        ui.lensNames = new String[allLenses.size()];
        ui.lensKinds = new String[allLenses.size()];
        for (int i = 0; i < allLenses.size(); i++) {
            Lens l = allLenses.get(i);
            ui.lensNames[i] = l.name.replaceAll(" \\(.*", "");
            ui.lensKinds[i] = l.usable ? "RAW" : "NO RAW";
            if (l == lenses.get(cameraIndex)) ui.lensSel = i;
        }
        rulersReady = true;
        ui.invalidate();
    }

    // ---------- dialogs ----------

    private void switchLens(int index) {
        if (busy || lenses.isEmpty()) return;
        closeCamera();
        cameraIndex = index % lenses.size();
        lastCcm = null;
        ccmWait = 0;
        skewNs = 0;
        externalFailed = false;
        torchId = null;
        openCamera();
        note(lenses.get(cameraIndex).name);
    }

    // ---------- UI ----------

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        stage = new FrameLayout(this);
        finder = new FrameLayout(this);
        texture = new TextureView(this);
        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) { openCamera(); }
            public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) { transform(); }
            public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { return true; }
            public void onSurfaceTextureUpdated(SurfaceTexture s) { }
        });
        finder.addView(texture, new FrameLayout.LayoutParams(-1, -1));
        gl = new RawGl(this);
        gl.setZOrderMediaOverlay(true);
        gl.setVisibility(View.GONE);
        finder.addView(gl, new FrameLayout.LayoutParams(-1, -1));
        stage.addView(finder, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        root.addView(stage, new FrameLayout.LayoutParams(1, 1));
        ui = new CameraUi(this, this);
        root.addView(ui, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        stage.addOnLayoutChangeListener((v, a, b, c, d, e, f, g, h) -> v.post(this::fitPreview));
    }

    /** Sizes the viewfinder to the sensor's aspect ratio so nothing is cropped or stretched. */
    private void fitPreview() {
        if (previewSize == null) return;
        double ratio = (double) previewSize.getHeight() / previewSize.getWidth(); // Portrait
        int w = stage.getWidth(), h = stage.getHeight();
        if (w == 0 || h == 0) return;
        if (w > h * ratio) w = (int) (h * ratio); else h = (int) (w / ratio);
        ViewGroup.LayoutParams lp = finder.getLayoutParams();
        if (lp.width != w || lp.height != h) {
            lp.width = w;
            lp.height = h;
            finder.setLayoutParams(lp);
        }
        finder.post(this::transform);
    }

    private void transform() {
        if (previewSize == null) return;
        int rotation = screen().getRotation();
        float w = texture.getWidth(), h = texture.getHeight();
        Matrix m = new Matrix();
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            RectF view = new RectF(0, 0, w, h);
            RectF buffer = new RectF(0, 0, previewSize.getHeight(), previewSize.getWidth());
            buffer.offset(view.centerX() - buffer.centerX(), view.centerY() - buffer.centerY());
            m.setRectToRect(view, buffer, Matrix.ScaleToFit.FILL);
            float scale = Math.max(h / previewSize.getHeight(), w / previewSize.getWidth());
            m.postScale(scale, scale, view.centerX(), view.centerY());
            m.postRotate(90 * (rotation - 2), view.centerX(), view.centerY());
        }
        if (ui != null && ui.zoom > 1f) {   // Viewfinder-only digital zoom on the Android picture: the view shows the area around (zx, zy)
            float z = ui.zoom;
            m.postScale(z, z, w / 2f, h / 2f);
            m.postTranslate(-(ui.zx - .5f) * w * z, -(ui.zy - .5f) * h * z);
        }
        texture.setTransform(m);
    }

    private long wbUntil;          // Touch white balance reads the RAW picture: keep it up until then, even in yellow
    private boolean wbRetried;

    /**
     * Viewfinder. Rainbow: the GPU view of the RAW frames, always. Yellow: the standard Android preview, replaced by the
     * RAW view while a tool, a dial, zoom or a crop needs it. White: viewfinder off (the camera is closed).
     * The RAW frames keep streaming in yellow, so the switch to rainbow is immediate.
     */
    private void syncGl() {
        boolean fresh = gl.recent();
        if (fresh) { glGot = true; camRetry = 0; }
        // While a shot is in flight the sensor does not stream to the GPU view: keep showing the last frame instead of dropping out.
        boolean streaming = ui.viewfinder() && rawAdded && (fresh || (glShown && SystemClock.uptimeMillis() < glHold));
        final boolean rec = recording;   // While recording the RAW frames are shared: the recorder and the GPU viewfinder both get them
        boolean on = streaming && (ui.showRaw() || SystemClock.uptimeMillis() < wbUntil);
        // The Android picture is blocked: it never shows, only the RAW (GPU) picture does
        if (texture.getAlpha() != 0f) texture.setAlpha(0f);
        if (on != glShown) {
            glShown = on;
            gl.setVisibility(on ? View.VISIBLE : View.GONE);
        }
        HevcRecorder.viewInfo = on ? (ui.vf == 0 ? "yellow (mono GPU)" : "rainbow (colour GPU)") : "GPU picture not drawn";
        gl.setAssist(on ? ui.assistMode() : 0);
        gl.setLevels(ui.wLv, ui.bLv);   // The recorder reads these too
        gl.setRec709(ui.videoMode);     // Video mode: the viewfinder uses the recorder's Rec.709 curve
        if (on) {
            float[] g = ui.mono ? ui.autoGains : ui.gains;     // MONO: the sliders are channel weights, not white balance
            gl.setColor(new float[]{g[0], g[1], g[2]}, ccmArray());
            gl.setMono(ui.grayPreview(), monoWeights());
            gl.setLevels(ui.wLv, ui.bLv);
            applyCrop();
        } else if (!rec && !streaming && ui.viewfinder() && rawAdded && !glFailed && !busy && saving == 0
                && SystemClock.uptimeMillis() - rawSince > 4000 && gl.quietFor() > 4000) {
            // No picture for a while: restart the camera, and only give up on this lens after several restarts
            if (camRetry < 3) {
                camRetry++;
                note("No picture, restarting the camera");
                closeCamera();
                openCamera();
            } else if (!glGot) {
                glFailed = true;
                note("This lens cannot stream RAW for the GPU viewfinder, so there is no live picture");
                updatePreview();
            }
        }
    }

    private String ccmText() {
        int[] q = new int[18];
        lastCcm.copyElements(q, 0);
        StringBuilder t = new StringBuilder();
        for (int v : q) t.append(v).append(',');
        return t.toString();
    }

    /** The matrix this lens was last using, or null. */
    private ColorSpaceTransform savedCcm() {
        String t = getPreferences(MODE_PRIVATE).getString("ccm" + cameraIndex, null);
        if (t == null) return null;
        try {
            String[] parts = t.split(",");
            int[] q = new int[18];
            for (int i = 0; i < 18; i++) q[i] = Integer.parseInt(parts[i]);
            return new ColorSpaceTransform(q);
        } catch (RuntimeException e) { return null; }
    }

    private float[] ccmArray() {
        if (lastCcm == null) return null;
        android.util.Rational[] q = new android.util.Rational[9];
        lastCcm.copyElements(q, 0);
        float[] m = new float[9];
        for (int i = 0; i < 9; i++) m[i] = q[i].floatValue();
        return m;
    }

    private void configureGl() {
        glFailed = false;
        BlackLevelPattern bp = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
        Integer wl = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
        Integer cf = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
        Integer so = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        Integer face = chars.get(CameraCharacteristics.LENS_FACING);
        if (bp == null || wl == null || cf == null || cf > 3) { glFailed = true; return; }
        int[][] map = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};
        float[] blk = {bp.getOffsetForIndex(0, 0), bp.getOffsetForIndex(1, 0), bp.getOffsetForIndex(0, 1), bp.getOffsetForIndex(1, 1)};
        gl.configure(blk, wl, map[cf], so == null ? 90 : so,
                face != null && face == CameraCharacteristics.LENS_FACING_FRONT);
    }

    /** A point of the live view (u,v = 0..1) as a point of the sensor's frame (0..1), undoing zoom, crop, mirroring and rotation. */
    private float[] sensorPoint(float u, float v) {
        Integer so = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        Integer face = chars.get(CameraCharacteristics.LENS_FACING);
        u = ui.zx + (u - .5f) / ui.zoom; v = ui.zy + (v - .5f) / ui.zoom;   // Zoomed view -> unzoomed view
        android.graphics.RectF shown = ui.frameRect();   // The part of the live area that holds the picture
        u = Math.max(0, Math.min(1, (u * 360 - shown.left) / shown.width()));
        v = Math.max(0, Math.min(1, (145 + v * 480 - shown.top) / shown.height()));
        int[] cw = ui.cropWindow(ui.srcW, ui.srcH);
        if (cw != null) {   // Inside the crop -> full frame (the upright view's width is the sensor's height)
            u = .5f + (u - .5f) * cw[3] / ui.srcH;
            v = .5f + (v - .5f) * cw[2] / ui.srcW;
        }
        if (face != null && face == CameraCharacteristics.LENS_FACING_FRONT) u = 1 - u;
        float x, y;
        switch (so == null ? 90 : so) {
            case 90: x = v; y = 1 - u; break;
            case 270: x = 1 - v; y = u; break;
            case 180: x = 1 - u; y = 1 - v; break;
            default: x = u; y = v;
        }
        return new float[]{x, y};
    }

    /** Touch white balance: reads the raw pixels under the finger and makes them neutral. */
    @Override public void whiteBalanceAt(float u, float v) {
        if (chars == null || gl == null) return;
        if (!glShown) {   // Yellow: the pixels are read from the RAW picture. Bring it up, then try once more.
            if (ui.vf == 0 && ui.viewfinder() && !wbRetried) {
                wbRetried = true;
                wbUntil = SystemClock.uptimeMillis() + 2000;
                syncGl();
                main.postDelayed(() -> whiteBalanceAt(u, v), 300);
            } else wbRetried = false;
            return;
        }
        wbRetried = false;
        float[] p = sensorPoint(u, v);
        gl.pickWhite(p[0], p[1], (gains, problem) -> main.post(() -> ui.whiteBalanceDone(gains, problem)));
    }

    /** Touch focus: a tap focuses there. */
    @Override public void focusAt(float u, float v) {
        if (chars == null || session == null || preview == null) return;
        android.graphics.Rect a = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Integer maxAf = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        float[] p = sensorPoint(u, v);
        float x = p[0], y = p[1];
        if (a != null && maxAf != null && maxAf > 0) {
            int half = Math.round(Math.min(a.width(), a.height()) * 0.05f);   // Small region: the point that was tapped, not its surroundings
            int cx = a.left + Math.round(x * a.width()), cy = a.top + Math.round(y * a.height());
            int l = Math.max(a.left, cx - half), t = Math.max(a.top, cy - half);
            afRegion = new MeteringRectangle(l, t, Math.max(1, Math.min(2 * half, a.right - l)),
                    Math.max(1, Math.min(2 * half, a.bottom - t)), MeteringRectangle.METERING_WEIGHT_MAX - 1);
        }
        if (ui.auto[0] && ui.focus.enabled && !ui.afc) searchAf();   // Sends the new region itself
        else updatePreview();
    }

    /** One focus search, then the lens stays where it landed (no constant hunting). */
    private void searchAf() {
        if (session == null || preview == null || !ui.auto[0] || !ui.focus.enabled || ui.afc) return;
        try {
            // afSearching first: from here on every request leaves the lens to autofocus instead of the old pinned distance
            afSearching = true; afSawScan = false; afFrozen = -1f; afSearchStart = SystemClock.uptimeMillis();
            preview.setTag(++afRun);   // Frames still in flight from an earlier search must not end this one
            main.removeCallbacks(afTimeout); main.postDelayed(afTimeout, 3000);
            apply(preview, false);
            preview.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);   // Drop the old lock
            session.capture(preview.build(), meter, main);
            updatePreview();           // The live view itself now runs autofocus on the new spot
            preview.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
            session.capture(preview.build(), meter, main);
            preview.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
        } catch (CameraAccessException | IllegalStateException e) { /* camera closing */ }
    }

    private android.location.Location lastLocation() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null;
        try {
            android.location.LocationManager lm = (android.location.LocationManager) getSystemService(LOCATION_SERVICE);
            android.location.Location best = null;
            for (String prov : lm.getProviders(true)) {
                android.location.Location l = lm.getLastKnownLocation(prov);
                if (l != null && (best == null || l.getAccuracy() < best.getAccuracy())) best = l;
            }
            return best;
        } catch (SecurityException e) { return null; }
    }

    /** Status row, plus live analysis of the preview: automatic exposure, exposure meter, peaking, zebra, false color. */
    private final Runnable ticker = new Runnable() {
        private int count = 0;
        public void run() {
            int mode = glShown || !ui.viewfinder() ? 0 : ui.assistMode();   // With the GPU view the assists are drawn by the GPU itself
            boolean ae = ui.auto[1] || ui.auto[2];
            boolean looking = ui.viewfinder() || oneShot && frames > 4;   // A new camera has to deliver frames before they are measured
            boolean need = session != null && texture.isAvailable() && looking && (mode != 0 || ae || ui.fullManual());
            if (need) analyse(mode, ae);
            else if (ui.assist != null) { ui.assist = null; ui.invalidate(); }   // Not analysing (viewfinder off, camera closed, GPU view): no old picture may stay on screen
            syncGl();
            checkVideoIfNeeded();
            if (recording) {
                HevcRecorder live = rec;
                if (live != null && live.failed()) finishRecording(true);   // Something broke: close what was recorded and say what happened
                else {
                    int sec = (int) ((SystemClock.uptimeMillis() - recStart) / 1000);
                    if (sec != ui.recSecs) { ui.recSecs = sec; ui.invalidate(); }
                }
            }
            endOneShot();   // Covers a failed or cancelled photo
            if (count++ % 8 == 0) status();
            main.postDelayed(this, aeMoving && need ? 60 : need || ui.viewfinder() ? 120 : 400);   // Quicker while adjusting
        }
    };

    private void status() {
        if (!ui.brightOverride) { float sb = systemSlider(); if (Math.abs(sb - ui.bright) > .005f) { ui.bright = sb; ui.invalidate(); } }
        android.content.Intent b = registerReceiver(null, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b != null) {
            int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, 100), scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            ui.batt = scale > 0 ? level / (float) scale : 1f;
            int st = b.getIntExtra(BatteryManager.EXTRA_STATUS, 0);
            ui.charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL;
            ui.temp = Math.round(b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f) + "\u00b0C";
        }
        android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
        ((android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE)).getMemoryInfo(mi);
        ui.ram = Math.round(100f * (mi.totalMem - mi.availMem) / mi.totalMem) + "%";
        long gb10 = new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes() / 100_000_000L;
        ui.storage = gb10 >= 1000 ? (gb10 / 10) + " GB" : (gb10 / 10) + "." + (gb10 % 10) + " GB";
        ui.invalidate();
    }

    private final int[] pixels = new int[180 * 240];
    private final float[] luma = new float[180 * 240];
    private final int[] shades = new int[180 * 240];
    private Bitmap overlayBitmap;

    private float weight(int x, int y, int w, int h) {
        float dx = (x + .5f) / w - .5f, dy = (y + .5f) / h - .5f, r2 = dx * dx + dy * dy;
        switch (ui.mtM) {
            case 1: return (float) Math.exp(-r2 / (2 * .25 * .25));
            case 2: return r2 < .01f ? 1f : 0f;
            default: return 1f;
        }
    }

    private int aeWait;
    private boolean aeMoving;
    private long aeSince, askedExposure;       // When exposure last changed; what the viewfinder last asked the camera for
    private int askedIso;
    private boolean aeApplied;                 // The newest frame was taken with what was asked for

    private void analyse(int mode, boolean ae) {
        final int w = 180, h = 240;
        if (analysis == null) analysis = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        try { texture.getBitmap(analysis); } catch (Throwable t) { return; }
        analysis.getPixels(pixels, 0, w, 0, 0, w, h);
        double sum = 0, wsum = 0;
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int i = y * w + x, p = pixels[i];
                float l = (0.2126f * ((p >> 16) & 255) + 0.7152f * ((p >> 8) & 255) + 0.0722f * (p & 255)) / 255f;
                luma[i] = l;
                float wt = weight(x, y, w, h);
                sum += l * wt;
                wsum += wt;
            }
        float now = (float) (wsum > 0 ? sum / wsum : .46);
        meanLuma = meanLuma <= 0 ? now : meanLuma * .5f + now * .5f;   // Smooth out sensor noise
        double err = 2.2 * Math.log(.46 / Math.max(.01, meanLuma)) / Math.log(2);   // Stops to add
        if (ui.fullManual()) {
            ui.meterEv = ui.meterEv * .6f + (float) Math.max(-5, Math.min(5, -err)) * .4f;
        } else if (ae && !ui.aeLock) {
            err += ui.exposureStops() / 10.0;
            if (aeWait > 0) {   // Measuring before the camera has applied a change causes overshoot
                if (aeApplied || SystemClock.uptimeMillis() - aeSince > 800) aeWait--;
                meanLuma = -1;  // The next measurement starts fresh, without frames from before the change
            } else {
                double a = Math.abs(err);
                if (aeMoving ? a > .15 : a > .30) { aeMoving = true; aeApplied = false; aeSince = SystemClock.uptimeMillis(); autoExposure(err); aeWait = 1; }
                else aeMoving = false;                   // Close enough: hold still until the scene really changes
            }
        }
        if (mode == 0) { if (ui.assist != null) ui.assist = null; ui.invalidate(); return; }
        int[] out = shades;
        java.util.Arrays.fill(out, 0);
        if (mode == 1) {                         // Focus peaking: strong edges in green
            for (int y = 1; y < h - 1; y++)
                for (int x = 1; x < w - 1; x++) {
                    int i = y * w + x;
                    float e = 8 * luma[i] - luma[i - 1] - luma[i + 1] - luma[i - w] - luma[i + w]
                            - luma[i - w - 1] - luma[i - w + 1] - luma[i + w - 1] - luma[i + w + 1];
                    if (Math.abs(e) > 0.25f) out[i] = 0xFF00FF00;
                }
        } else if (mode == 2) {                  // Zebra: red = clipped highlights, blue = crushed shadows
            for (int y = 0; y < h; y++)
                for (int x = 0; x < w; x++) {
                    int i = y * w + x;
                    if (((x + y) / 3) % 2 != 0) continue;
                    if (luma[i] >= 0.94f) out[i] = 0xCCFF3B30;
                    else if (luma[i] <= 0.04f) out[i] = 0xCC2D7DFF;
                }
        } else {                                 // False color: exposure map over a gray picture
            for (int i = 0; i < w * h; i++) {
                float l = luma[i];
                int g = Math.round(l * 255);
                int c = 0xFF000000 | (g << 16) | (g << 8) | g;
                if (l < .03f) c = 0xFF7A2FD0;
                else if (l < .12f) c = 0xFF2D7DFF;
                else if (l >= .40f && l < .48f) c = 0xFF2FD05A;
                else if (l >= .52f && l < .60f) c = 0xFFF5A3C0;
                else if (l >= .88f && l < .96f) c = 0xFFFFD60A;
                else if (l >= .96f) c = 0xFFFF3B30;
                out[i] = c;
            }
        }
        if (overlayBitmap == null) overlayBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        overlayBitmap.setPixels(out, 0, w, 0, 0, w, h);
        ui.assist = overlayBitmap;
        ui.assistAt = SystemClock.uptimeMillis();
        ui.invalidate();
    }

    /** Moves shutter and/or ISO so the picture gets `err` stops brighter (negative = darker). */
    private void autoExposure(double err) {
        double t = Ruler.Shutter.seconds(ui.shutter.tick()), isoV = ui.iso.value(ui.iso.tick());
        double p = t * isoV * Math.pow(2, Math.max(-3, Math.min(3, err * .75)));   // Most of the way at once, 3 stops at most
        double tMax = Ruler.Shutter.seconds(ui.shutter.min), tMin = Ruler.Shutter.seconds(ui.shutter.max);
        double isoMin = ui.iso.value(ui.iso.min), isoMax = ui.iso.value(ui.iso.max);
        if (ui.auto[1] && ui.auto[2]) {
            t = Math.max(tMin, Math.min(tMax, 1.0 / 125));
            isoV = p / t;
            if (isoV > isoMax) { isoV = isoMax; t = Math.max(tMin, Math.min(Math.min(tMax, 1.0), p / isoV)); }
            else if (isoV < isoMin) { isoV = isoMin; t = Math.max(tMin, Math.min(tMax, p / isoV)); }
        } else if (ui.auto[1]) {
            t = Math.max(tMin, Math.min(tMax, p / isoV));
        } else {
            isoV = Math.max(isoMin, Math.min(isoMax, p / t));
        }
        if (ui.auto[1]) ui.shutter.nearest(t);
        if (ui.auto[2]) ui.iso.nearest(isoV);
        changed();
    }

    private int devDeg;   // Phone turned clockwise from upright portrait, snapped to 0 / 90 / 180 / 270

    @Override public void onSensorChanged(SensorEvent e) {
        float ax = e.values[0], ay = e.values[1], az = e.values[2];
        ui.tilt = (float) Math.toDegrees(Math.atan2(-ax, ay));
        ui.pitch = (float) Math.toDegrees(Math.atan2(az, Math.sqrt(ax * ax + ay * ay)));   // + = camera looking up
        if (Math.abs(az) < 7.5f) {                                                          // Not lying flat
            int snapped = ((int) Math.round(Math.toDegrees(Math.atan2(-ax, ay)) / 90.0) * 90 + 360) % 360;
            devDeg = snapped;
            ui.devDeg = snapped;
            if (gallery != null && gallery.isOpen()) turnGallery();
        }
        ui.invalidate();
    }

    @Override public void onAccuracyChanged(Sensor s, int a) { }

    // ---------- helpers ----------

    private static Size largest(Size[] sizes) {
        Size best = sizes[0];
        for (Size s : sizes)
            if ((long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight()) best = s;
        return best;
    }

    private void setBusy(boolean value) {
        busy = value;
        if (!value && ui != null) ui.longShot = false;
        if (ui != null) { ui.busy = value; ui.invalidate(); }
        if (ui != null && session != null && !ui.viewfinder()) updatePreview();
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private void note(String s) { android.util.Log.i("RawCam", String.valueOf(s)); }   // Nothing pops up over the camera
}
