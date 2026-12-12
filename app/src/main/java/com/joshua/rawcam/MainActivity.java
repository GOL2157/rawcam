package com.joshua.rawcam;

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
import java.text.SimpleDateFormat;
import java.util.*;

/** RAW-only manual camera: every still is saved as a DNG, never JPEG. */
public class MainActivity extends Activity implements SensorEventListener, CameraUi.Host {
    private static final java.util.concurrent.ExecutorService CONVERTER = java.util.concurrent.Executors.newSingleThreadExecutor();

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
    private int hwFmt;            // RAW10 / RAW12 when video uses the camera hardware's packed stream, else 0
    private boolean hwBroken;     // The phone refused the hardware stream once: stay on RAW16
    private Surface previewSurface;
    private Size rawSize, previewSize;

    private Image pendingImage;
    private CaptureResult pendingResult;
    private boolean busy, night, updateQueued, rulersReady, aeBusy;
    private volatile boolean torch;   // Read on the capture thread as well
    private int countdown, evOffset;
    private android.media.MediaActionSound shutterSound;
    private float meanLuma = .46f;
    private boolean locTag, externalFailed, stillWaiting;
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
    private boolean rawAdded, glFailed, glShown;
    private long rawSince, glHold;
    private boolean glGot;
    private android.hardware.camera2.params.MeteringRectangle afRegion;
    private final ArrayDeque<Integer> bracket = new ArrayDeque<>();
    private long shotStart;
    private ColorSpaceTransform lastCcm;
    private Uri lastPhoto;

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
        ui.cmp = prefs.getInt("cmp", 1);
        ui.level = prefs.getBoolean("level", true);
        ui.peak = prefs.getBoolean("peak", true);
        ui.zebra = prefs.getBoolean("zebra", true);
        ui.snd = prefs.getBoolean("snd", true);
        ui.png = prefs.getBoolean("png", true);
        ui.dng = prefs.getBoolean("dng", false);
        ui.afc = prefs.getBoolean("afc", false);
        ui.ab = prefs.getInt("ab", 3);
        ui.ramBuf = prefs.getInt("ramBuf", 1);
        ui.timer = prefs.getInt("timer", 0);
        ui.mtM = prefs.getInt("meter", 0);
        ui.speed.pos = Ruler.Speed.tickForMs(20);   // 20 ms
        ui.fps.pos = prefs.getInt("fps", 11);
        ui.power.pos = 0;
        String saved = prefs.getString("state", null);
        if (saved != null) { ui.restoreState(saved); rulersReady = true; }
        cameraIndex = Math.max(0, Math.min(Math.max(0, lenses.size() - 1), prefs.getInt("lens", 0)));
        brightness(-1);
        ui.rot = prefs.getInt("rot", 2);
        if (prefs.getBoolean("nightOn", false)) { ui.night = true; toggleNight(); }
        shutterSound = new android.media.MediaActionSound();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
        loadLastThumbnail();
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
        rawSince = SystemClock.uptimeMillis();
        if (texture.isAvailable()) openCamera();
        main.post(ticker);
    }

    /** Keeps every setting, so the app comes back exactly as you left it. */
    private void saveAll() {
        getPreferences(MODE_PRIVATE).edit()
                .putString("state", ui.saveState())
                .putInt("lens", cameraIndex)
                .putInt("fps", ui.fps.tick())
                .putBoolean("nightOn", night)
                .putInt("cmp", ui.cmp).putInt("meter", ui.mtM).putInt("timer", ui.timer)
                .apply();
    }

    @Override protected void onStop() {
        saveAll();
        super.onStop();
    }

    @Override protected void onPause() {
        if (rec != null) stopRecording();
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
        if (code == 2) return;   // Microphone: asked when video mode opens; recording is silent without it
        if (r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) {
            if (texture.isAvailable()) openCamera();
        } else toast("Camera permission is required");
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
    /** Flash row as a photo-mode tick (0 OFF .. 4 CONT). In video mode the row is OFF | CONT only. */
    private int pw() { return ui.video ? (ui.vpower.tick() == 1 ? 4 : 0) : ui.power.tick(); }

    private boolean pulseMode() { int t = pw(); return t >= 1 && t <= 2 && hasFlash(); }

    private int lastPower, lastSh = -1, lastSp = -1;

    /** MANUAL: shutter dial and flash speed dial are one value. FAST: fixed flash, speed dial locked. */
    private void flashModes() {
        int pw = pw();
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

    private int lastFps = -1;

    @Override public void changed() {
        flashModes();
        if (ui.video && ui.fps.tick() != lastFps) { lastFps = ui.fps.tick(); videoLimits(); }
        main.removeCallbacks(saver);
        main.postDelayed(saver, 800);
        ui.invalidate();
        if (gl != null && glShown) { gl.setAssist(ui.assistMode()); gl.setZoom(ui.zoom, ui.zx, ui.zy); }
        if (updateQueued) return;
        updateQueued = true;
        main.postDelayed(() -> { updateQueued = false; updatePreview(); }, 33);
    }

    @Override public void shutter() { if (ui.video) toggleRecord(); else takePhoto(); }

    @Override public void videoMode(boolean on) {
        if (on && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2);
        if (chars != null && (hwFmt != 0 || (on && hwFormatFor() != 0))) {   // The RAW stream changes between RAW16 and the hardware-packed one
            closeCamera();
            openCamera();
            toast(on ? "VIDEO: hardware " + (hwFormatFor() == ImageFormat.RAW10 ? "RAW10" : "RAW12") + " + WAV (standard preview)" : "PHOTO");
            return;
        }
        videoLimits();
        updatePreview();
        toast(on ? "VIDEO: RAW frames (DNG) + WAV" + hardwarePacked() : "PHOTO");
    }
    @Override public void lensPick(int index) { if (index < allLenses.size() && allLenses.get(index).usable) switchLens(lenses.indexOf(allLenses.get(index))); else toast(allLenses.get(index).problem); }

    private ImageView viewer;

    /** Swipe right: the last photo fills the screen, turned to match how the phone is held. Tap or swipe left to close. */
    @Override public void swipeRight() {
        if (rec != null) return;
        if (lastPhoto == null) { toast("No photo yet"); return; }
        if (viewer == null) {
            viewer = new ImageView(this);
            viewer.setBackgroundColor(Color.BLACK);
            viewer.setScaleType(ImageView.ScaleType.FIT_CENTER);
            final float[] down = new float[2];
            viewer.setOnTouchListener((v, e) -> {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) { down[0] = e.getX(); down[1] = e.getY(); }
                else if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                    float dx = e.getX() - down[0], dy = e.getY() - down[1];
                    if ((Math.abs(dx) < 20 && Math.abs(dy) < 20) || Math.abs(dx) > 80) closeViewer();
                }
                return true;
            });
            viewer.setVisibility(View.GONE);
            root.addView(viewer, new FrameLayout.LayoutParams(-1, -1));
        }
        int held = ui.rot == 2 ? devDeg : ui.rot == 1 ? 270 : 0;
        boolean side = held == 90 || held == 270;
        int w = root.getWidth(), h = root.getHeight();
        FrameLayout.LayoutParams lp = side ? new FrameLayout.LayoutParams(h, w, Gravity.CENTER) : new FrameLayout.LayoutParams(-1, -1);
        viewer.setLayoutParams(lp);
        viewer.setRotation(-held);
        viewer.setImageBitmap(null);
        viewer.setVisibility(View.VISIBLE);
        final Uri uri = lastPhoto;
        new Thread(() -> {   // Not the converter thread: a PNG still being developed must not hold the viewer back
            try {
                Bitmap b = getContentResolver().loadThumbnail(uri, new Size(2400, 2400), null);
                main.post(() -> { if (viewer.getVisibility() == View.VISIBLE) viewer.setImageBitmap(b); });
            } catch (Throwable t) { main.post(() -> { closeViewer(); toast("Cannot show this photo"); }); }
        }).start();
    }

    private void closeViewer() {
        if (viewer != null) { viewer.setVisibility(View.GONE); viewer.setImageBitmap(null); }
    }

    @Override public void onBackPressed() {
        if (viewer != null && viewer.getVisibility() == View.VISIBLE) closeViewer(); else super.onBackPressed();
    }
    @Override public void terminal() { new Terminal(this).show(); }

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
        if (night) return;
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = level < 0 ? WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE : sliderToLinear(level);
        getWindow().setAttributes(lp);
    }

    @Override public void setting(String key) {
        android.content.SharedPreferences.Editor e = getPreferences(MODE_PRIVATE).edit();
        switch (key) {
            case "cmp": e.putInt("cmp", ui.cmp); break;
            case "meter": e.putInt("meter", ui.mtM); break;
            case "level": e.putBoolean("level", ui.level); break;
            case "peak": e.putBoolean("peak", ui.peak); break;
            case "zebra": e.putBoolean("zebra", ui.zebra); break;
            case "snd": e.putBoolean("snd", ui.snd); break;
            case "png": e.putBoolean("png", ui.png); e.putBoolean("dng", ui.dng); break;
            case "dng": e.putBoolean("dng", ui.dng); e.putBoolean("png", ui.png); break;
            case "rot": e.putInt("rot", ui.rot); break;
            case "afc": e.putBoolean("afc", ui.afc); if (ui.afc) { afRegion = null; ui.afTouch = false; ui.afHold = false; } changed(); break;
            case "ab": e.putInt("ab", ui.ab); changed(); break;
            case "ram": e.putInt("ramBuf", ui.ramBuf); break;
            case "timer": e.putInt("timer", ui.timer); break;
            case "night": if (ui.night != night) toggleNight(); break;
            default: break;
        }
        e.apply();
    }

    @Override public void quick(int index, boolean on) {
        if (index == 0 && camera != null && !busy && hasOisChoice()) {   // A running session ignores an OIS change on many phones: start a new one
            closeCamera();
            openCamera();
        }
        if (index == 1) {
            locTag = on;
            if (on && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, 2);
        }
    }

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

    private void openCamera() {
        if (camera != null || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        if (lenses.isEmpty()) {   // On the first start the list was made before the camera permission existed: look again now
            findLenses();
            cameraIndex = Math.max(0, Math.min(lenses.size() - 1, getPreferences(MODE_PRIVATE).getInt("lens", 0)));
        }
        if (lenses.isEmpty()) {
            toast("No RAW lens available");
            return;
        }
        final int gen = ++generation;
        try {
            Lens lens = lenses.get(cameraIndex);
            String id = lens.openId;
            chars = lens.chars;
            android.hardware.camera2.params.StreamConfigurationMap map =
                    chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            rawSize = largest(map.getOutputSizes(ImageFormat.RAW_SENSOR));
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
            hwFmt = ui.video ? hwFormatFor() : 0;
            reader = ImageReader.newInstance(rawSize.getWidth(), rawSize.getHeight(), hwFmt != 0 ? hwFmt : ImageFormat.RAW_SENSOR, 12);
            reader.setOnImageAvailableListener(r -> {
                Image img;
                try { img = r.acquireNextImage(); } catch (IllegalStateException e) { return; }
                if (img == null) return;
                if (rec != null && rec.accepting()) { rec.onImage(img); return; }   // Video: every frame goes to the recorder
                if (hwFmt != 0) { img.close(); return; }                            // Packed hardware frames are only for recording
                // The photo and the direct-preview frames share one RAW stream: the photo is the frame whose timestamp
                // Matches the exposure that was started for it.
                boolean photo = stillWaiting && (!rawAdded || stillTs == -2 || img.getTimestamp() == stillTs);
                if (photo) {
                    if (pendingImage != null) pendingImage.close();
                    pendingImage = img;
                    saveIfReady();
                } else if (rawAdded) gl.submit(img);
                else img.close();
            }, main);
            manager.openCamera(id, new CameraDevice.StateCallback() {
                public void onOpened(CameraDevice d) {
                    if (gen != generation) { d.close(); return; }
                    camera = d;
                    startPreview(gen);
                }
                public void onDisconnected(CameraDevice d) { d.close(); if (gen == generation) closeCamera(); }
                public void onError(CameraDevice d, int e) {
                    d.close();
                    if (gen == generation) { closeCamera(); toast("Camera error " + e); }
                }
            }, main);
        } catch (CameraAccessException | IllegalArgumentException | SecurityException e) {
            toast("Lens failed: " + e.getMessage());
        }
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
                    if (hwFmt != 0) {   // The phone cannot run this stream together with the preview: back to RAW16
                        hwBroken = true;
                        toast("Hardware RAW10/12 is not supported here, using RAW16");
                        closeCamera();
                        openCamera();
                        return;
                    }
                    toast("This lens could not start. Tap switch for the next one.");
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
        } catch (CameraAccessException | IllegalArgumentException e) { toast("Lens failed: " + e.getMessage()); }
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
        Range<Long> expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        long exposure = expRange.clamp(ui.shutter.ns(ui.shutter.tick()));
        int iso = ui.iso.value(ui.iso.tick());
        Range<Integer> isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        iso = Math.max(isoRange.getLower(), Math.min(isoRange.getUpper(), iso));
        if (still && evOffset != 0) {
            Range<Long> limits = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            exposure = limits.clamp((long) (exposure * Math.pow(2, evOffset)));
        }
        // MANUAL flash with the shutter on Auto: the exposure follows the flash speed dial, as before. With a manual shutter the shutter dial rules.
        if (still && pw() == 1 && hasFlash()) {
            Range<Long> lim = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            exposure = lim.clamp((long) (Ruler.Speed.seconds(ui.speed.tick()) * 1e9));
            if (ui.auto[2]) iso = isoRange.getLower();
        }
        if (!still && exposure > 500_000_000L) {
            iso = (int) Math.min(isoRange.getUpper(), iso * (exposure / 500_000_000.0));
            exposure = 500_000_000L;
        }
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
        long frameNs = Math.max(exposure, 33_333_333L);
        if (ui.video && !still) { frameNs = Math.round(1e9 / ui.fps.value(ui.fps.tick())); exposure = Math.min(exposure, frameNs); }   // Video: the frame rate sets the frame time, the shutter cannot be longer
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure);
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameNs);
        // Torch rather than a single pulse: many phones will not fire a pulse with auto exposure off.
        // Hardware pulse: the camera's own flash driver fires one short pulse inside this exposure, timed by the sensor.
        boolean pulse = still && pulseMode();
        // CONT: the camera itself keeps the light on in the viewfinder and in every photo.
        boolean cont = pw() == 4 && hasFlash();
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
            b.set(CaptureRequest.CONTROL_AF_MODE, (ui.afHold || !ui.afc) ? CameraMetadata.CONTROL_AF_MODE_AUTO : CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            if (afRegion != null) b.set(CaptureRequest.CONTROL_AF_REGIONS, new MeteringRectangle[]{afRegion});
        } else {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
            // Only a lens that can focus manually gets a distance (0 = infinity .. closest focus, in diopters)
            if (ui.focus.enabled) b.set(CaptureRequest.LENS_FOCUS_DISTANCE, ui.focus.clampDiopters((float) ui.focus.diopters(ui.focus.tick())));
        }
        b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
        int[] abModes = {CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ,
                CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO};
        b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, abModes[Math.max(0, Math.min(3, ui.ab))]);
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
            if (rec != null) rec.onResult(r);
            Long sk = r.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);   // Time the sensor takes to start the last row after the first
            if (sk != null && sk > 0) skewNs = sk;
            if (!(ui.gainsManual() && !ui.mono)) {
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
                if (st != null && st == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN) afSawScan = true;
                // Freeze only after the new search has really run: an old "locked" state must not pin the lens at its previous distance
                long since = SystemClock.uptimeMillis() - afSearchStart;
                if (afSearching && done && since > 150 && (afSawScan || since > 900)) freezeAf();
                if (afFrozen >= 0) { ui.afFail = false; ui.afLocked = true; }
                else {
                    ui.afFail = st != null && st == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED;
                    ui.afLocked = st != null && (st == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                            || st == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED);
                }
            }
        }
    };

    // After a focus search the lens is pinned at the distance it found (AF off), so nothing can make it hunt again.
    private float lastFd = -1f, afFrozen = -1f;
    private boolean afSearching, afSawScan;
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
            if (!ui.viewfinder() && !busy && rec == null) {      // Viewfinder off: stop streaming to save power
                if (rawAdded) { preview.removeTarget(reader.getSurface()); rawAdded = false; gl.clear(); }
                session.stopRepeating();
                return;
            }
            boolean want = ((ui.viewfinder() && !glFailed && hwFmt == 0) || rec != null) && reader != null && gl != null;
            if (want && !rawAdded) { preview.addTarget(reader.getSurface()); rawAdded = true; rawSince = SystemClock.uptimeMillis(); glGot = false; }
            else if (!want && rawAdded) { preview.removeTarget(reader.getSurface()); rawAdded = false; gl.clear(); }
            apply(preview, false);
            session.setRepeatingRequest(preview.build(), meter, main);
        } catch (CameraAccessException | IllegalStateException e) { toast(e.getMessage()); }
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

    private int saving;   // Photos still being written; up to two may queue behind a new shot

    private long skewNs;   // 0 = this phone does not report it

    /** A flash photo whose exposure is shorter than the rolling-shutter skew can never be lit across the whole frame. */
    private void bandWarning() {
        int t = pw();
        if (t < 1 || t > 2 || !hasFlash()) return;   // HSS lights every row, so it needs no warning
        long exp = t == 1 ? (long) (Ruler.Speed.seconds(ui.speed.tick()) * 1e9) : ui.auto[1] ? 0 : ui.shutter.ns(ui.shutter.tick());
        if (skewNs > 0 && exp > 0 && exp < skewNs)
            toast("Flash may light only a band: exposure " + Math.round(exp / 1e6) + " ms is shorter than this sensor's readout (" + Math.round(skewNs / 1e6) + " ms)");
    }

    private void takePhoto() {
        if (session == null || busy) return;
        bandWarning();
        if (saving >= 2) { toast("Still saving the last photos"); return; }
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
        if (pw() == 3 && hasFlash()) flashShot();   // HYBRID: LED on with the shutter, off after one second
        else if (wantFlash) {
            // Hardware pulse: one clean pulse, fired by the camera inside the photo; its length and timing are fixed by the phone.
            torch = false;
            shootNow();
        }
        else if (wantFlash && hasFlash()) flashShot();
        else {
            if (wantFlash) toast("This lens has no flash");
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
        if (!s.equals(lastFlashPath)) { lastFlashPath = s; toast(s); }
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
        main.post(() -> toast("LED switch time on this phone: about " + (ms10 / 10.0) + " ms, so flashes shorter than that are not possible"));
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
        if (ui.snd && shutterSound != null) shutterSound.play(android.media.MediaActionSound.SHUTTER_CLICK);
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
                long delay = pw() == 1 ? (long) (Ruler.Speed.seconds(ui.speed.tick()) * 1e9) : 0;   // Only MANUAL uses the dial as delay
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
                    double flashLen = pw() == 3 ? 1.0 : Ruler.Speed.seconds(ui.speed.tick());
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
                    else if (torch && pw() == 3) { main.removeCallbacks(lightOff); main.postDelayed(lightOff, Math.round(flashLen * 1000)); }   // Cut the LED while the exposure is still running
                }
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest q, TotalCaptureResult r) {
                    if ("pulse".equals(q.getTag())) {
                        Integer fs = r.get(CaptureResult.FLASH_STATE);
                        if (fs == null || fs != CaptureResult.FLASH_STATE_FIRED) main.post(() -> toast("Phone did not fire the hardware pulse"));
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
        } catch (CameraAccessException | RuntimeException e) { torchOff(); setBusy(false); toast(String.valueOf(e.getMessage())); updatePreview(); }
    }

    /** Main thread: the photo's exposure is done. */
    private void finishShot(TotalCaptureResult r) {
        main.postDelayed(stillWatch, 2000);
        if (externalTorch) { if (pw() == 3) main.postDelayed(this::externalTorchOff, 1200); else externalTorchOff(); }   // Failsafe if the start callback never came
        boolean hy = pw() == 3;
        long keep = (hy ? 1000 : (long) (Ruler.Speed.seconds(ui.speed.tick()) * 1000)) - (SystemClock.uptimeMillis() - shotStart);
        if (torch) main.postDelayed(lightOff, hy ? Math.max(0, keep) : 0);
        String physical = lenses.get(cameraIndex).physicalId;
        pendingResult = physical == null ? r : r.getPhysicalCameraResults().get(physical);
        if (pendingResult == null) { setBusy(false); toast("This lens returned no RAW data"); return; }
        saveIfReady();
    }

    /** Main thread: the camera could not take the photo. */
    private void failShot() {
        stillWaiting = false;
        externalTorchOff();
        torchOff();
        bracket.clear();
        setBusy(false);
        toast("Capture failed");
    }

    private void saveIfReady() {
        if (pendingImage == null || pendingResult == null) return;
        final Image image = pendingImage;
        final CaptureResult result = pendingResult;
        final CameraCharacteristics c = chars;
        final int orientation = exifOrientation();
        final boolean wantPng = ui.png || !ui.dng;
        final boolean keepDng = ui.dng;
        final float[] monoW = ui.mono ? monoWeights() : null;
        final int[] lv = userLevels();
        final int dngBlack = ui.bLv, dngWhite = ui.wLv;   // Typed levels go into the DNG's own tags
        final android.location.Location where = locTag ? lastLocation() : null;
        final android.content.Context app = getApplicationContext();
        pendingImage = null;
        pendingResult = null;
        stillWaiting = false;
        stillTs = -1;
        main.removeCallbacks(stillWatch);
        saving++;
        setBusy(false);                          // The next photo can be taken while this one is still being written
        io.post(() -> {
            ContentValues v = new ContentValues();
            final String base = "RAW_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
            byte[] mem = null;
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, base + ".dng");
            v.put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/RawCam/" + dayName());
            Uri uri = null;
            String error = null;
            try (DngCreator dng = new DngCreator(c, result)) {
                dng.setOrientation(orientation);
                if (where != null) dng.setLocation(where);
                java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                dng.writeImage(bytes, image);
                byte[] file = bytes.toByteArray();
                DngPatch.patch(file, file.length, dngBlack, dngWhite);
                if (keepDng) {
                    uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                    try (OutputStream out = getContentResolver().openOutputStream(uri)) { out.write(file); }
                }
                if (wantPng) mem = file;   // The DNG bytes go straight to the converter in memory: no temporary file
            } catch (Exception | OutOfMemoryError e) {
                error = e.getMessage();
                if (uri != null) getContentResolver().delete(uri, null, null);
                mem = null;
            } finally {
                image.close();
            }
            final Uri saved = uri;
            final String failure = error;
            if (failure == null && mem != null) {
                final byte[] input = mem;
                CONVERTER.execute(() -> convertToPng(app, input, base, 1.0, monoW, lv));
            }
            main.post(() -> {
                saving--;
                if (failure != null) { toast("Save failed: " + failure); return; }
                if (saved != null) lastPhoto = saved;
                toast(keepDng ? "DNG saved to DCIM/RawCam/" + dayName() : "Developing PNG…");
            });
        });
    }

    /** Runs on its own thread: LibRaw develop, then publish the PNG next to the DNG. */
    private void convertToPng(android.content.Context app, byte[] dng, String base, double zoom, float[] monoW, int[] lv) {
        java.io.File png = new java.io.File(app.getCacheDir(), base + ".png");
        String message;
        try {
            String error = Raw.convertMem(dng, png.getPath(), zoom, monoW, lv[0], lv[1]);
            if (error != null) {
                message = "PNG failed: " + error;
            } else {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, base + ".png");
                v.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/RawCam/" + dayName());
                Uri uri = app.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                try (OutputStream out = app.getContentResolver().openOutputStream(uri);
                     java.io.FileInputStream in = new java.io.FileInputStream(png)) {
                    byte[] buffer = new byte[1 << 16];
                    for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
                } catch (Exception e) {
                    app.getContentResolver().delete(uri, null, null);
                    throw e;
                }
                final Uri pngUri = uri;
                main.post(() -> lastPhoto = pngUri);
                message = "PNG saved";
            }
        } catch (Throwable t) {
            message = "PNG failed: " + t.getMessage();
        } finally {
            png.delete();
        }
        final String shown = message;
        main.post(() -> Toast.makeText(app, shown, Toast.LENGTH_SHORT).show());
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

    // ---------- video ----------

    private VideoRec rec;
    private long recFlash;

    /** Shutter limits (the camera's exposure range, tightened by the capture mode: frame rate in video) and the fastest frame rate this lens can stream RAW at. */
    private void videoLimits() {
        if (chars == null || ui == null) return;
        Range<Long> e = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        double keep = Ruler.Shutter.seconds(ui.shutter.tick());
        long hi = e.getUpper();
        Long maxFrame = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION);
        if (maxFrame != null && maxFrame > 0) hi = Math.min(hi, maxFrame);   // An exposure cannot outlast the longest frame the sensor can run
        if (ui.video) {
            double top = 120;
            try {
                android.hardware.camera2.params.StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                long min = map.getOutputMinFrameDuration(hwFmt != 0 ? hwFmt : ImageFormat.RAW_SENSOR, rawSize);
                if (min > 0) top = 1e9 / min;
            } catch (RuntimeException ignored) { }
            ui.fps.limit(top);
            hi = Math.min(hi, Math.round(1e9 / ui.fps.value(ui.fps.tick())));
        }
        ui.shutter.limit(e.getLower(), hi);
        ui.shutter.nearest(keep);
        ui.invalidate();
    }

    /** Whether this lens can also stream RAW10 / RAW12 packed by the camera hardware (reported only; the app still records RAW16 and packs it natively). */
    /** RAW10 / RAW12 only when it matches the sensor's own depth (white level 1023 / 4095), so no value is scaled and the DNG tags stay right. */
    private int hwFormatFor() {
        if (hwBroken || chars == null) return 0;
        try {
            Integer wl = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
            int fmt = wl == null ? 0 : wl == 1023 ? ImageFormat.RAW10 : wl == 4095 ? 0x26 : 0;
            if (fmt == 0) return 0;
            android.hardware.camera2.params.StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = map.getOutputSizes(fmt);
            if (sizes == null || sizes.length == 0) return 0;
            Size big = largest(sizes);
            if (big.getWidth() % 4 != 0 || !big.equals(largest(map.getOutputSizes(ImageFormat.RAW_SENSOR)))) return 0;
            return fmt;
        } catch (RuntimeException e) { return 0; }
    }

    private String hardwarePacked() {
        try {
            int[] f = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputFormats();
            boolean r10 = false, r12 = false;
            for (int x : f) { if (x == ImageFormat.RAW10) r10 = true; if (x == 0x26) r12 = true; }
            return r10 || r12 ? " (hardware " + (r10 ? "RAW10 " : "") + (r12 ? "RAW12" : "") + "offered)" : " (no hardware RAW10/12 here)";
        } catch (RuntimeException e) { return ""; }
    }

    private java.io.File videoRoot() {
        java.io.File d = getExternalFilesDir(null);
        return d != null ? d : getFilesDir();
    }

    private void toggleRecord() {
        if (rec != null) stopRecording(); else startRecording();
    }

    private void startRecording() {
        if (session == null || busy) return;
        if (ui.recText.startsWith("Making") || ui.recText.startsWith("Finishing")) { toast("Still saving the last recording"); return; }
        String name = "VID_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        final int fps = ui.fps.value(ui.fps.tick());
        rec = new VideoRec(new java.io.File(videoRoot(), name), fps, chars, exifOrientation(), CameraUi.RAM_MB[Math.max(0, Math.min(3, ui.ramBuf))], hwFmt != 0, hwFmt != 0 ? null : img -> gl.submit(img));
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            boolean un = "true".equals(((android.media.AudioManager) getSystemService(AUDIO_SERVICE)).getProperty(android.media.AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED));
            rec.startAudio(un);
        }
        ui.recording = true;
        ui.recText = "REC 00:00";
        updatePreview();
        ui.invalidate();
    }

    private void recStatus() {
        long s = (SystemClock.elapsedRealtime() - rec.startedAt) / 1000;
        String t = String.format(Locale.US, "REC %02d:%02d  %d frames  %d-bit  buf %s", s / 60, s % 60, rec.written, rec.bits, rec.bufferText());
        if (rec.dropped > 0) t += "  " + rec.dropped + " dropped";
        if (rec.error != null) t = "REC stopped: " + rec.error;
        if (!t.equals(ui.recText)) { ui.recText = t; ui.invalidate(); }
        if (rec.error != null) stopRecording();
    }

    private void stopRecording() {
        final VideoRec r = rec;
        if (r == null) return;
        rec = null;
        ui.recording = false;
        ui.recText = "Finishing frames...";
        r.levelBlack = ui.bLv;
        r.levelWhite = ui.wLv;
        r.stopAccepting();
        updatePreview();
        ui.invalidate();
        final android.content.Context app = getApplicationContext();
        final String folder = "DCIM/RawCam/" + dayName() + "/" + r.dir.getName();
        CONVERTER.execute(() -> {
            String message;
            try {
                final int[] slots = r.finish();
                if (slots.length == 0) { post("No frames were recorded" + (r.error != null ? ": " + r.error : "")); return; }
                // Several frames are built and saved at the same time, one per core
                final int threads = VideoRec.THREADS;
                final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
                final java.util.concurrent.atomic.AtomicInteger done = new java.util.concurrent.atomic.AtomicInteger(), okCount = new java.util.concurrent.atomic.AtomicInteger();
                final java.util.concurrent.atomic.AtomicReference<String> failure = new java.util.concurrent.atomic.AtomicReference<>();
                for (final int slot : slots) {
                    pool.execute(() -> {
                        if (failure.get() != null) return;
                        java.io.File f = r.frame(slot);
                        ContentValues v = new ContentValues();
                        v.put(MediaStore.MediaColumns.DISPLAY_NAME, f.getName().replace(".raw", ".dng"));
                        v.put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng");
                        v.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
                        Uri u = null;
                        try {
                            u = app.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                            try (OutputStream o = new java.io.BufferedOutputStream(app.getContentResolver().openOutputStream(u), 1 << 20)) { r.writeDng(slot, o); }
                            f.delete();
                            okCount.incrementAndGet();
                        } catch (Exception e) {
                            if (u != null) app.getContentResolver().delete(u, null, null);
                            failure.compareAndSet(null, "frame " + slot + ": " + e.getMessage());
                        }
                        final int n = done.incrementAndGet();
                        main.post(() -> { ui.recText = "Making DNG " + n + "/" + slots.length; ui.invalidate(); });
                    });
                }
                pool.shutdown();
                pool.awaitTermination(2, java.util.concurrent.TimeUnit.HOURS);
                final int saved = okCount.get();
                if (failure.get() != null) {
                    post("Saving stopped at " + failure.get() + ". " + (slots.length - saved) + " frames are still in " + r.dir.getPath());
                    return;
                }
                String wavNote = "";
                if (r.wav != null && r.wav.length() > 44) {
                    String where = saveWav(app, r.wav, folder);
                    wavNote = where == null ? ", WAV could not be saved (kept in " + r.wav.getPath() + ")" : ", WAV in " + where;
                    if (where != null) r.wav.delete();
                }
                r.dir.delete();
                message = saved + " frames in " + folder + wavNote + (r.audioSource.isEmpty() ? "" : ", audio: " + r.audioSource) + (r.dropped > 0 ? " (" + r.dropped + " dropped while recording)" : "");
            } catch (Throwable t) {
                message = "Saving failed: " + t.getMessage();
            }
            post(message);
        });
    }

    private void copy(android.content.Context app, java.io.File f, Uri u) throws java.io.IOException {
        try (OutputStream o = app.getContentResolver().openOutputStream(u); java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] buffer = new byte[1 << 18];
            for (int n; (n = in.read(buffer)) > 0; ) o.write(buffer, 0, n);
        }
    }

    /** The WAV goes next to the frames when Android allows it there; otherwise into Music/RawCam. Returns the folder used, or null. */
    private String saveWav(android.content.Context app, java.io.File wav, String folder) {
        String[][] tries = {{"DCIM/RawCam", "files"}, {"Music/RawCam", "audio"}};
        for (String[] t : tries) {
            String path = t[0].startsWith("DCIM") ? folder : t[0] + "/" + wav.getName().replace(".wav", "");
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, wav.getName());
            v.put(MediaStore.MediaColumns.MIME_TYPE, "audio/x-wav");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, path);
            Uri u = null;
            try {
                u = app.getContentResolver().insert(t[1].equals("files") ? MediaStore.Files.getContentUri("external") : MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v);
                if (u == null) continue;
                copy(app, wav, u);
                return path;
            } catch (Exception e) {
                if (u != null) { try { app.getContentResolver().delete(u, null, null); } catch (Exception ignored) { } }
            }
        }
        return null;
    }

    private static String dayName() { return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date()); }

    private void post(String message) {
        main.post(() -> { ui.recText = ""; ui.invalidate(); Toast.makeText(this, message, Toast.LENGTH_LONG).show(); });
    }

    // ---------- dials ----------

    /** Whether the active camera accepts a manual focus distance: it must allow AF off and manual sensor/lens control. */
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
        double seconds = rulersReady ? Ruler.Shutter.seconds(ui.shutter.tick()) : 1.0 / 60;
        double isoNow = rulersReady ? ui.iso.value(ui.iso.tick()) : 400;
        double diopters = rulersReady ? ui.focus.diopters(ui.focus.tick()) : 0;
        Range<Long> exposure = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Range<Integer> isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        Float closest = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        ui.shutter.limit(exposure.getLower(), exposure.getUpper());
        ui.shutter.nearest(seconds);
        ui.iso.limit(isoRange.getLower(), isoRange.getUpper());
        ui.iso.nearest(isoNow);
        ui.focus.limit(closest == null ? 0 : closest, manualFocusSupported());
        ui.focus.nearest(diopters);
        ui.power.enabled = Boolean.TRUE.equals(chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
        if (!ui.power.enabled) ui.power.pos = 0;
        ui.vpower.enabled = ui.power.enabled;
        if (!ui.vpower.enabled) ui.vpower.pos = 0;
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
        videoLimits();
        ui.invalidate();
    }

    // ---------- dialogs ----------

    private void switchLens(int index) {
        if (busy || rec != null || lenses.isEmpty()) return;
        closeCamera();
        cameraIndex = index % lenses.size();
        lastCcm = null;
        skewNs = 0;
        externalFailed = false;
        torchId = null;
        openCamera();
        toast(lenses.get(cameraIndex).name);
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
        texture.setTransform(m);
    }

    private void toggleNight() {
        night = !night;
        Paint paint = new Paint();
        // Keep only brightness, in the red channel, to protect dark adaptation.
        paint.setColorFilter(new ColorMatrixColorFilter(new float[]{
                0.24f, 0.47f, 0.09f, 0, 0,
                0, 0, 0, 0, 0,
                0, 0, 0, 0, 0,
                0, 0, 0, 1, 0}));
        root.setLayerType(night ? View.LAYER_TYPE_HARDWARE : View.LAYER_TYPE_NONE, night ? paint : null);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = night ? 0.1f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
    }

    /** Shows the newest photo from the folder when the app starts. */
    private void loadLastThumbnail() {
        final android.content.Context app = getApplicationContext();
        CONVERTER.execute(() -> {
            try (Cursor c = app.getContentResolver().query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.MediaColumns._ID},
                    MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?", new String[]{"DCIM/RawCam%"},
                    MediaStore.MediaColumns.DATE_ADDED + " DESC")) {
                if (c == null || !c.moveToFirst()) return;
                Uri uri = android.content.ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0));
                main.post(() -> { if (lastPhoto == null) lastPhoto = uri; });
            } catch (Throwable ignored) { }
        });
    }

    /** Viewfinder: the GPU view of the RAW frames. There is no standard-preview fallback; a lens that cannot stream RAW shows no picture. */
    private void syncGl() {
        boolean fresh = gl.recent();
        if (fresh) glGot = true;
        // While a shot is in flight the sensor does not stream to the GPU view: keep showing the last frame instead of dropping out.
        boolean on = ui.viewfinder() && rawAdded && (fresh || (glShown && SystemClock.uptimeMillis() < glHold));
        float alpha = hwFmt != 0 ? 1f : 0f;   // The standard Android preview is shown only in hardware-packed video, where there is no RAW16 frame for the GPU view
        if (texture.getAlpha() != alpha) texture.setAlpha(alpha);
        if (on != glShown) {
            glShown = on;
            gl.setVisibility(on ? View.VISIBLE : View.GONE);
        }
        gl.setAssist(on ? ui.assistMode() : 0);
        if (on) {
            float[] g = ui.mono ? ui.autoGains : ui.gains;     // MONO: the sliders are channel weights, not white balance
            gl.setColor(new float[]{g[0], g[1], g[2]}, ccmArray());
            gl.setMono(ui.grayPreview(), monoWeights());
            gl.setLevels(ui.wLv, ui.bLv);
        } else if (hwFmt == 0 && ui.viewfinder() && rawAdded && !glFailed && !glGot && SystemClock.uptimeMillis() - rawSince > 3000) {
            glFailed = true;
            toast("This lens cannot stream RAW for the GPU viewfinder, so there is no live picture");
            updatePreview();
        }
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

    /** Touch focus: a tap focuses there (continuous); a long press locks it. */
    @Override public void focusAt(float u, float v, boolean lock) {
        if (chars == null || session == null || preview == null) return;
        android.graphics.Rect a = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Integer maxAf = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        Integer so = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        Integer face = chars.get(CameraCharacteristics.LENS_FACING);
        boolean wasLocked = ui.afHold && !lock;
        u = ui.zx + (u - .5f) / ui.zoom; v = ui.zy + (v - .5f) / ui.zoom;   // Zoomed view -> full frame
        if (face != null && face == CameraCharacteristics.LENS_FACING_FRONT) u = 1 - u;
        float x, y;
        switch (so == null ? 90 : so) {
            case 90: x = v; y = 1 - u; break;
            case 270: x = 1 - v; y = u; break;
            case 180: x = 1 - u; y = 1 - v; break;
            default: x = u; y = v;
        }
        if (a != null && maxAf != null && maxAf > 0) {
            int half = Math.round(Math.min(a.width(), a.height()) * 0.05f);   // Small region: the point that was tapped, not its surroundings
            int cx = a.left + Math.round(x * a.width()), cy = a.top + Math.round(y * a.height());
            int l = Math.max(a.left, cx - half), t = Math.max(a.top, cy - half);
            afRegion = new MeteringRectangle(l, t, Math.max(1, Math.min(2 * half, a.right - l)),
                    Math.max(1, Math.min(2 * half, a.bottom - t)), MeteringRectangle.METERING_WEIGHT_MAX - 1);
        }
        ui.afHold = lock;
        try {
            if (wasLocked) {
                apply(preview, false);
                preview.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
                session.capture(preview.build(), meter, main);
            }
            if (lock || ui.auto[0]) { updatePreview(); searchAf(); return; }
        } catch (CameraAccessException | IllegalStateException e) { toast(e.getMessage()); }
        updatePreview();
    }

    /** One focus search, then the lens stays where it landed (no constant hunting). */
    private void searchAf() {
        if (session == null || preview == null || !ui.auto[0] || !ui.focus.enabled || ui.afc) return;
        try {
            afSearching = true; afSawScan = false; afFrozen = -1f; afSearchStart = SystemClock.uptimeMillis();
            main.removeCallbacks(afTimeout); main.postDelayed(afTimeout, 3000);
            apply(preview, false);
            preview.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
            session.capture(preview.build(), meter, main);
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
            int mode = glShown ? 0 : ui.assistMode();   // With the GPU view the assists are drawn by the GPU itself
            boolean ae = ui.auto[1] || ui.auto[2];
            boolean need = session != null && texture.isAvailable() && ui.viewfinder() && (mode != 0 || ae || ui.fullManual());
            if (need) analyse(mode, ae);
            else if (ui.assist != null) { ui.assist = null; ui.invalidate(); }   // Not analysing (viewfinder off, camera closed, GPU view): no old picture may stay on screen
            syncGl();
            if (rec != null) recStatus();
            if (count++ % 8 == 0) status();
            main.postDelayed(this, need || ui.viewfinder() ? 120 : 400);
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
            if (aeWait > 0) aeWait--;                    // The camera needs a few frames to apply a change; measuring early causes overshoot
            else {
                double a = Math.abs(err);
                if (aeMoving ? a > .15 : a > .40) { aeMoving = true; autoExposure(err); aeWait = 3; }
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
        double p = t * isoV * Math.pow(2, err * .35);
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

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}
