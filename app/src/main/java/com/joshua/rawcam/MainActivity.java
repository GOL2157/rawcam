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
    private static final int WHITE = 0xFFF2F2F2;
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
    private long rawSince;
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
        ui.dng = prefs.getBoolean("dng", true);
        ui.afc = prefs.getBoolean("afc", false);
        ui.hwf = prefs.getBoolean("hwf", false);
        ui.sd = prefs.getInt("sd", 0);
        ui.sf = prefs.getInt("sf", 0);
        ui.seq = prefs.getBoolean("seq", false);
        ui.ghost = prefs.getBoolean("ghost", true);
        ui.ab = prefs.getInt("ab", 3);
        ui.timer = prefs.getInt("timer", 0);
        ui.mtM = prefs.getInt("meter", 0);
        ui.speed.pos = Ruler.Speed.tickForMs(20);   // 20 ms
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
        glShown = false;                       // The GPU view is shown again as soon as frames arrive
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
                .putBoolean("nightOn", night)
                .putInt("cmp", ui.cmp).putInt("meter", ui.mtM).putInt("timer", ui.timer)
                .apply();
    }

    @Override protected void onStop() {
        saveAll();
        super.onStop();
    }

    @Override protected void onPause() {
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

    @Override public void changed() {
        main.removeCallbacks(saver);
        main.postDelayed(saver, 800);
        ui.invalidate();
        if (gl != null && glShown) { gl.setAssist(ui.assistMode()); gl.setZoom(ui.zoom, ui.zx, ui.zy); }
        applyMono();
        if (updateQueued) return;
        updateQueued = true;
        main.postDelayed(() -> { updateQueued = false; updatePreview(); }, 33);
    }

    @Override public void shutter() { takePhoto(); }
    @Override public void lensPick(int index) { if (index < allLenses.size() && allLenses.get(index).usable) switchLens(lenses.indexOf(allLenses.get(index))); else toast(allLenses.get(index).problem); }
    @Override public void lastPhoto() { openLast(); }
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
            case "ghost": e.putBoolean("ghost", ui.ghost); break;
            case "rot": e.putInt("rot", ui.rot); break;
            case "hwf": case "seq": case "sf": e.putBoolean("hwf", ui.hwf).putBoolean("seq", ui.seq).putInt("sf", ui.sf); break;
            case "sd": e.putInt("sd", ui.sd); break;
            case "afc": e.putBoolean("afc", ui.afc); if (ui.afc) { afRegion = null; ui.afTouch = false; ui.afHold = false; } changed(); break;
            case "ab": e.putInt("ab", ui.ab); changed(); break;
            case "timer": e.putInt("timer", ui.timer); break;
            case "night": if (ui.night != night) toggleNight(); break;
            default: break;
        }
        e.apply();
    }

    @Override public void quick(int index, boolean on) {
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
    private float[] monoWeights() {
        float[] w = ui.mono ? ui.monoGains() : CameraUi.DEFAULT;
        float n = .3f * CameraUi.DEFAULT[0] + .59f * CameraUi.DEFAULT[1] + .11f * CameraUi.DEFAULT[2];
        return new float[]{.3f * w[0] / n, .59f * w[1] / n, .11f * w[2] / n};
    }

    /** Gray preview: MONO mode (sliders weight each color like a filter) or while shutter / ISO / EV is being adjusted. */
    private void applyMono() {
        if (texture == null) return;
        if (!ui.grayPreview()) { texture.setLayerPaint(null); return; }
        float[] w = ui.mono ? ui.monoGains() : CameraUi.DEFAULT;
        float n = .3f * CameraUi.DEFAULT[0] + .59f * CameraUi.DEFAULT[1] + .11f * CameraUi.DEFAULT[2];
        float a = .3f * w[0] / n, b = .59f * w[1] / n, c = .11f * w[2] / n;
        Paint p = new Paint();
        p.setColorFilter(new ColorMatrixColorFilter(new float[]{
                a, b, c, 0, 0,
                a, b, c, 0, 0,
                a, b, c, 0, 0,
                0, 0, 0, 1, 0}));
        texture.setLayerPaint(p);
    }

    // ---------- camera ----------

    private void findLenses() {
        allLenses = Lens.find(manager);
        for (Lens l : allLenses) if (l.usable) lenses.add(l);
    }

    private void openCamera() {
        if (camera != null || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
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
            reader = ImageReader.newInstance(rawSize.getWidth(), rawSize.getHeight(), ImageFormat.RAW_SENSOR, 6);
            reader.setOnImageAvailableListener(r -> {
                Image img;
                try { img = r.acquireNextImage(); } catch (IllegalStateException e) { return; }
                if (img == null) return;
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
            camera.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, getMainExecutor(), callback));
        } catch (CameraAccessException | IllegalArgumentException e) { toast("Lens failed: " + e.getMessage()); }
    }

    private void closeCamera() {
        cancelTimer();
        main.removeCallbacks(shoot);
        main.removeCallbacks(lightOff);
        torch = false;
        strobeToken.incrementAndGet();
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
        long exposure = ui.shutter.ns(ui.shutter.tick());
        int iso = ui.iso.value(ui.iso.tick());
        Range<Integer> isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        iso = Math.max(isoRange.getLower(), Math.min(isoRange.getUpper(), iso));
        if (still && evOffset != 0) {
            Range<Long> limits = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            exposure = limits.clamp((long) (exposure * Math.pow(2, evOffset)));
        }
        if (!still && exposure > 500_000_000L) {
            iso = (int) Math.min(isoRange.getUpper(), iso * (exposure / 500_000_000.0));
            exposure = 500_000_000L;
        }
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure);
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(exposure, 33_333_333L));
        // Torch rather than a single pulse: many phones will not fire a pulse with auto exposure off.
        // Hardware pulse: the camera's own flash driver fires one short pulse inside this exposure, timed by the sensor.
        boolean pulse = still && hwPulse() && ui.power.tick() > 0 && hasFlash();
        b.set(CaptureRequest.FLASH_MODE, pulse ? CameraMetadata.FLASH_MODE_SINGLE
                : torch ? CameraMetadata.FLASH_MODE_TORCH : CameraMetadata.FLASH_MODE_OFF);
        if ((torch || pulse) && Build.VERSION.SDK_INT >= 35 && flashMax() > 1)
            b.set(new CaptureRequest.Key<>("android.flash.strengthLevel", Integer.class), Math.max(1, Math.round(ui.power.tick() / 100f * flashMax())));
        if (ui.auto[0] && ui.focus.enabled && !ui.afc && afFrozen >= 0 && !afSearching) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, afFrozen);
        } else if (ui.auto[0] && ui.focus.enabled) {
            b.set(CaptureRequest.CONTROL_AF_MODE, (ui.afHold || !ui.afc) ? CameraMetadata.CONTROL_AF_MODE_AUTO : CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            if (afRegion != null) b.set(CaptureRequest.CONTROL_AF_REGIONS, new MeteringRectangle[]{afRegion});
        } else {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
            if (ui.focus.enabled) b.set(CaptureRequest.LENS_FOCUS_DISTANCE, (float) ui.focus.diopters(ui.focus.tick()));
        }
        b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
        int[] abModes = {CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ,
                CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO};
        b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, abModes[Math.max(0, Math.min(3, ui.ab))]);
        // Stabilization: optical (OIS) follows the quick toggle; electronic (EIS / preview stabilization) is always off.
        boolean stab = ui.quick[0];
        int[] ois = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        if (ois != null) {
            boolean canOn = false, canOff = false;
            for (int m : ois) {
                if (m == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) canOn = true;
                if (m == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF) canOff = true;
            }
            if (stab && canOn) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON);
            else if (!stab && canOff) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF);
        }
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
            Long sk = r.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);
            if (sk != null && sk > 0 && sk < 200_000_000L) skewNs = sk;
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
                if (afSearching && done && SystemClock.uptimeMillis() - afSearchStart > 150) freezeAf();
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
    private boolean afSearching;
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
            if (!ui.viewfinder() && !busy) {      // Viewfinder off: stop streaming to save power
                if (rawAdded) { preview.removeTarget(reader.getSurface()); rawAdded = false; gl.clear(); }
                session.stopRepeating();
                return;
            }
            boolean want = ui.viewfinder() && !glFailed && reader != null && gl != null;
            if (want && !rawAdded) { preview.addTarget(reader.getSurface()); rawAdded = true; rawSince = SystemClock.uptimeMillis(); }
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

    private void takePhoto() {
        if (session == null || busy) return;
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
        boolean wantFlash = ui.power.tick() > 0;
        if (wantFlash && hasFlash() && hwPulse()) {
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
        strobeToken.incrementAndGet();   // A new shot cancels any timed LED work left over from the last one
        if (externalFailed) { flashPath("Flash: only through the camera"); cameraFlash(); return; }
        if (torchId == null) torchId = getPreferences(MODE_PRIVATE).getString("torch_" + lenses.get(cameraIndex).openId, null);   // Remembered from an earlier run
        if (torchId != null && !ui.seq) { torchReady(torchId, 0); return; }   // The LED route is known and the pulse is timed from the shutter: nothing to switch on yet
        if (torchId != null) {   // The LED route is known: no 80 ms test wait. The switch and the lead time run on the strobe thread.
            final String id = torchId;
            final long leadMs = ui.seq ? Math.round(Ruler.Speed.seconds(ui.speed.tick()) * 1000) : 0;
            strobe.post(() -> {
                boolean ok = torchOn(id);
                final long on = System.nanoTime();
                ledOnNano = on;
                long left;
                if (ok && leadMs > 0) while ((left = on + leadMs * 1_000_000L - System.nanoTime()) > 0) if (left > 4_000_000L) SystemClock.sleep(1);
                final boolean worked = ok;
                main.post(() -> {
                    if (worked) torchReady(id, leadMs);
                    else {   // The route stopped working: forget it and look again
                        torchId = null;
                        getPreferences(MODE_PRIVATE).edit().remove("torch_" + lenses.get(cameraIndex).openId).apply();
                        flashShot();
                    }
                });
            });
            return;
        }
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

    private final java.util.concurrent.ConcurrentHashMap<String, Integer> levelCache = new java.util.concurrent.ConcurrentHashMap<>();

    private int torchLevels(String id) {
        Integer known = levelCache.get(id);   // Cached: this was a call into the camera service on every LED switch
        if (known != null) return known;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                Integer m = manager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL);
                int v = m == null ? 1 : m;
                levelCache.put(id, v);
                return v;
            }
        } catch (CameraAccessException | IllegalArgumentException ignored) { return 1; }
        return 1;
    }

    /** LED on at the flash power from the dial, or full power on phones with a single level. */
    private boolean torchOn(String id) {
        try {
            int max = torchLevels(id);
            if (Build.VERSION.SDK_INT >= 33 && max > 1)
                manager.turnOnTorchWithStrengthLevel(id, Math.max(1, Math.round(ui.power.tick() / 100f * max)));
            else manager.setTorchMode(id, true);
            return true;
        } catch (CameraAccessException | IllegalArgumentException e) { return false; }
    }

    private volatile long onCallNs = 2_000_000L;

    /** The camera's own one-shot pulse. Off while the strobe is on, because the strobe drives the LED itself. */
    private boolean hwPulse() { return ui.hwf && ui.sf == 0 && !ui.seq; }

    private volatile long ledOnNano;   // When the LED was last switched on for a shot (System.nanoTime)

    private final java.util.concurrent.atomic.AtomicLong strobeToken = new java.util.concurrent.atomic.AtomicLong();

    /** Strobe-app logic inside the exposure: the LED blinks between two System.nanoTime moments, one cycle every periodNs and lit for onNs of it. */
    private void strobeWindowAt(final long startNano, final long endNano, final long periodNs, final long onNs) {
        final String id = torchId != null ? torchId : lenses.get(cameraIndex).openId;
        final long token = strobeToken.incrementAndGet();   // A newer shot, a failed shot or a closed camera cancels what is left of this one
        strobe.post(() -> {
            long t = startNano, left;
            while (t < endNano && token == strobeToken.get()) {
                while ((left = t - onCallNs - System.nanoTime()) > 0) if (left > 4_000_000L) SystemClock.sleep(1);
                long t0 = System.nanoTime();
                torchOn(id);
                onCallNs = (onCallNs * 3 + Math.max(200_000L, Math.min(40_000_000L, System.nanoTime() - t0))) / 4;
                long off = Math.min(t + onNs, endNano);
                while ((left = off - offCallNs - System.nanoTime()) > 0) if (left > 4_000_000L) SystemClock.sleep(1);
                t0 = System.nanoTime();
                try { manager.setTorchMode(id, false); } catch (CameraAccessException | IllegalArgumentException ignored) { }
                offCallNs = (offCallNs * 3 + Math.max(200_000L, Math.min(40_000_000L, System.nanoTime() - t0))) / 4;
                t += periodNs;
            }
            try { manager.setTorchMode(id, false); } catch (CameraAccessException | IllegalArgumentException ignored) { }   // Always end dark
            externalTorch = false;
            reportLatency();
        });
    }

    /** Time the sensor takes to start its last row after its first (rolling shutter). Rows do not expose at the same moment. */
    private volatile long skewNs = 20_000_000L;

    /** True when the exposure is long enough for one pulse that every sensor row sees: it must start after the last row has started. */
    private boolean pulseFits(long exposureNs, double flashLenSeconds) {
        return exposureNs > skewNs + (long) (flashLenSeconds * 1e9);
    }

    /** The exposure the next still will use (same maths as apply()). */
    private long stillExposureNs() {
        long exposure = ui.shutter.ns(ui.shutter.tick());
        if (evOffset != 0) {
            Range<Long> limits = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            exposure = limits.clamp((long) (exposure * Math.pow(2, evOffset)));
        }
        return exposure;
    }

    /** LED on at one exact moment and off at another (System.nanoTime), both started early by the measured call time. Own thread. */
    private void flashWindowAt(final long onNano, final long offNano) {
        final String id = torchId != null ? torchId : lenses.get(cameraIndex).openId;
        strobe.post(() -> {
            long left;
            while ((left = onNano - onCallNs - System.nanoTime()) > 0) if (left > 4_000_000L) SystemClock.sleep(1);
            long t0 = System.nanoTime();
            torchOn(id);
            onCallNs = (onCallNs * 3 + Math.max(200_000L, Math.min(40_000_000L, System.nanoTime() - t0))) / 4;
            while ((left = offNano - offCallNs - System.nanoTime()) > 0) if (left > 4_000_000L) SystemClock.sleep(1);
            t0 = System.nanoTime();
            try { manager.setTorchMode(id, false); } catch (CameraAccessException | IllegalArgumentException ignored) { }
            offCallNs = (offCallNs * 3 + Math.max(200_000L, Math.min(40_000_000L, System.nanoTime() - t0))) / 4;
            externalTorch = false;
            reportLatency();
        });
    }

    private void tryTorch(final java.util.List<String> ids, final int i) {
        if (i >= ids.size()) { externalFailed = true; torchId = null; flashPath("Flash: only through the camera (tried " + ids.size() + " LED ids)"); cameraFlash(); return; }
        final String id = ids.get(i);
        if (!torchOn(id)) { tryTorch(ids, i + 1); return; }
        ledOnNano = System.nanoTime();
        main.postDelayed(() -> {
            if (litIds.contains(id)) {
                getPreferences(MODE_PRIVATE).edit().putString("torch_" + lenses.get(cameraIndex).openId, id).apply();   // Remember it: the next shot skips this test
                torchReady(id, 80);
                return;
            }
            try { manager.setTorchMode(id, false); } catch (CameraAccessException | IllegalArgumentException ignored) { }
            tryTorch(ids, i + 1);
        }, 80);
    }

    /** The LED is on and driven by us. waitedMs have passed since it was switched on. Applies the flash mode, then takes the photo. */
    private void torchReady(String id, long waitedMs) {
        torchId = id; externalTorch = true;
        int lv = torchLevels(id);
        flashPath("Flash: direct LED control via camera " + id + (lv > 1 ? ", " + lv + " power levels" : ", ONE power level (intensity can't change)"));
        if (ui.seq) {   // Flash first, then the shutter after the lead time. The LED stays on
            long lead = Math.round(Ruler.Speed.seconds(ui.speed.tick()) * 1000);
            if (lead > waitedMs) main.postDelayed(shoot, lead - waitedMs); else shootNow();
            return;
        }
        if (waitedMs > 0) { try { manager.setTorchMode(id, false); } catch (CameraAccessException | IllegalArgumentException ignored) { } }   // Only the first-time LED test left it on. The pulse itself comes after the shutter opens
        shootNow();
    }

    /** This phone will not let the LED be driven while the camera is open, so the camera lights it: on just before the exposure, off as soon as it ends. */
    private void cameraFlash() {
        externalTorch = false;
        torch = true;
        updatePreview();
        main.postDelayed(shoot, 60);
    }

    private int flashMaxLevels() {
        if (Build.VERSION.SDK_INT >= 33 && chars != null) {
            Integer m = chars.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL);
            return m == null ? 1 : m;
        }
        return 1;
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
            final boolean pulseShot = (hwPulse() && ui.power.tick() > 0 && hasFlash()) || externalTorch;
            if (pulseShot) { try { session.abortCaptures(); } catch (CameraAccessException | IllegalStateException ignored) { } }
            session.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest q, long timestamp, long frame) {
                    stillTs = timestamp;
                    double flashLen = Ruler.Speed.seconds(ui.speed.tick());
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
                        long delayNs = CameraUi.DELAYS[Math.max(0, Math.min(CameraUi.DELAYS.length - 1, ui.sd))] * 1_000_000L;
                        Long qe = q.get(CaptureRequest.SENSOR_EXPOSURE_TIME);
                        long expo = qe == null ? 0L : qe;
                        long lenNs = (long) (flashLen * 1e9);
                        final long skewMs = Math.round(skewNs / 1e6);
                        if (ui.seq) {
                            // Flash first, shutter after, flash off a while after the exposure (same dial for both waits). The LED is already on.
                            stopFlashAt(base + expo + skewNs + lenNs);
                            final long lead = Math.round((base - ledOnNano) / 1e6);
                            final long hold = Math.round(flashLen * 1000);
                            main.post(() -> flashPath("Flash on " + lead + " ms before the exposure, off " + hold + " ms after it"));
                        } else if (ui.sf > 0) {
                            // Strobe: blink through the whole readout. Lit for the flash length of each cycle, at the chosen rate.
                            long period = 1_000_000_000L / CameraUi.STROBE[Math.min(ui.sf, CameraUi.STROBE.length - 1)];
                            long end = base + expo + skewNs;
                            if (lenNs >= period) flashWindowAt(base, end);   // Lit for the whole cycle: just stay on
                            else strobeWindowAt(base + delayNs, end, period, Math.max(100_000L, lenNs));
                            final int hz = CameraUi.STROBE[Math.min(ui.sf, CameraUi.STROBE.length - 1)];
                            final double onMs = Math.max(0.1, flashLen * 1000);
                            main.post(() -> flashPath("Strobe: " + hz + " Hz, " + onMs + " ms lit per flash"));
                        } else if (pulseFits(expo, flashLen)) {
                            // Long exposure: LED stays dark until every sensor row is exposing, then one pulse that all rows share.
                            long on = base + Math.max(delayNs, skewNs);
                            flashWindowAt(on, on + lenNs);
                            main.post(() -> flashPath("Flash: pulse after sensor readout (" + skewMs + " ms)"));
                        } else {
                            // The shutter is too short for one moment when every row is exposing, so no pulse can light the whole frame.
                            // The pulse keeps the length of the dial (that is what freezes motion) and goes where most rows are exposing.
                            long on = expo >= skewNs ? base + skewNs : base + Math.max(0L, (expo + skewNs - lenNs) / 2);
                            flashWindowAt(on, on + lenNs);
                            main.post(() -> flashPath("Flash: short pulse, part of the frame lit (shutter shorter than the " + skewMs + " ms sensor readout)"));
                        }
                    }
                    else if (torch && !hwPulse()) { main.removeCallbacks(lightOff); main.postDelayed(lightOff, Math.round(flashLen * 1000)); }   // Cut the LED while the exposure is still running
                }
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest q, TotalCaptureResult r) {
                    main.post(() -> finishShot(r));
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest q, CaptureFailure f) {
                    main.post(() -> failShot());
                }
            }, shot);
            if (pulseShot) updatePreview();
        } catch (CameraAccessException e) { torchOff(); setBusy(false); toast(e.getMessage()); }
    }

    /** Main thread: the photo's exposure is done. */
    private void finishShot(TotalCaptureResult r) {
        main.postDelayed(stillWatch, 2000);
        if (hwPulse() && ui.power.tick() > 0 && hasFlash()) {
            Integer fs = r.get(CaptureResult.FLASH_STATE);
            if (fs == null || fs != CaptureResult.FLASH_STATE_FIRED) toast("Phone did not fire the hardware pulse");
            else if (Build.VERSION.SDK_INT < 35 || flashMax() <= 1) toast("Pulse fired at full power: intensity needs Android 15 and a phone that supports it");
        }
        if (externalTorch) {
            if (ui.seq) {   // The LED is still held on after the exposure: cut it here only if the timed off never happened
                final long tok = strobeToken.get();
                main.postDelayed(() -> { if (tok == strobeToken.get()) externalTorchOff(); }, Math.round(Ruler.Speed.seconds(ui.speed.tick()) * 1000) + 400);
            } else externalTorchOff();   // Failsafe if the start callback never came
        }
        long keep = (long) (Ruler.Speed.seconds(ui.speed.tick()) * 1000) - (SystemClock.uptimeMillis() - shotStart);
        if (torch) main.postDelayed(lightOff, hwPulse() ? 0 : Math.max(0, keep));
        String physical = lenses.get(cameraIndex).physicalId;
        pendingResult = physical == null ? r : r.getPhysicalCameraResults().get(physical);
        if (pendingResult == null) { setBusy(false); toast("This lens returned no RAW data"); return; }
        saveIfReady();
    }

    /** Main thread: the camera could not take the photo. */
    private void failShot() {
        strobeToken.incrementAndGet();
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
        final android.location.Location where = locTag ? lastLocation() : null;
        final android.content.Context app = getApplicationContext();
        pendingImage = null;
        pendingResult = null;
        stillWaiting = false;
        stillTs = -1;
        main.removeCallbacks(stillWatch);
        saving++;
        setBusy(false);                          // The next photo can be taken while this one is still being written
        final Bitmap thumb = ui.viewfinder() ? grabThumb() : null;
        io.post(() -> {
            ContentValues v = new ContentValues();
            final String base = "RAW_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
            java.io.File temp = null;
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, base + ".dng");
            v.put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/RawCam");
            Uri uri = null;
            String error = null;
            try (DngCreator dng = new DngCreator(c, result)) {
                dng.setOrientation(orientation);
                if (where != null) dng.setLocation(where);
                java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                dng.writeImage(bytes, image);
                byte[] file = bytes.toByteArray();
                if (keepDng) {
                    uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                    try (OutputStream out = getContentResolver().openOutputStream(uri)) { out.write(file); }
                }
                if (wantPng) {   // PNG only: the DNG never reaches the gallery, it is a private temp file for the converter
                    temp = new java.io.File(app.getCacheDir(), base + ".dng");
                    try (java.io.FileOutputStream t = new java.io.FileOutputStream(temp)) { t.write(file); }
                }
            } catch (Exception | OutOfMemoryError e) {
                error = e.getMessage();
                if (uri != null) getContentResolver().delete(uri, null, null);
                if (temp != null) temp.delete();
                temp = null;
            } finally {
                image.close();
            }
            final Uri saved = uri;
            final String failure = error;
            if (failure == null && temp != null) {
                final java.io.File input = temp;
                CONVERTER.execute(() -> convertToPng(app, input, base, 1.0, monoW));
            }
            main.post(() -> {
                saving--;
                if (failure != null) { toast("Save failed: " + failure); return; }
                lastPhoto = saved;
                if (thumb != null) { ui.thumb = thumb; ui.showGhost(thumb); }
                toast(keepDng ? "DNG saved to DCIM/RawCam" : "Developing PNG…");
            });
        });
    }

    /** Runs on its own thread: LibRaw develop, then publish the PNG next to the DNG. */
    private void convertToPng(android.content.Context app, java.io.File dng, String base, double zoom, float[] monoW) {
        java.io.File png = new java.io.File(app.getCacheDir(), base + ".png");
        String message;
        try {
            String error = monoW != null ? Raw.convertMono(dng.getPath(), png.getPath(), zoom, monoW) : Raw.convert(dng.getPath(), png.getPath(), zoom);
            if (error != null) {
                message = "PNG failed: " + error;
            } else {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, base + ".png");
                v.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/RawCam");
                Uri uri = app.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                try (OutputStream out = app.getContentResolver().openOutputStream(uri);
                     java.io.FileInputStream in = new java.io.FileInputStream(png)) {
                    byte[] buffer = new byte[1 << 16];
                    for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
                } catch (Exception e) {
                    app.getContentResolver().delete(uri, null, null);
                    throw e;
                }
                message = "PNG saved";
            }
        } catch (Throwable t) {
            message = "PNG failed: " + t.getMessage();
        } finally {
            dng.delete();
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

    // ---------- dials ----------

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
        ui.focus.limit(closest == null ? 0 : closest);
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
        externalFailed = false;
        torchId = null;
        openCamera();
        toast(lenses.get(cameraIndex).name);
    }

    private LinearLayout panel() {
        LinearLayout panel = column();
        panel.setPadding(dp(20), dp(8), dp(20), dp(8));
        return panel;
    }

    private android.app.AlertDialog dialog(String title, View content) {
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        android.app.AlertDialog d = new android.app.AlertDialog.Builder(this)
                .setTitle(title).setView(scroll).setPositiveButton("Close", null).create();
        d.show();
        return d;
    }

    private void showLenses() {
        LinearLayout panel = panel();
        final android.app.AlertDialog[] open = new android.app.AlertDialog[1];
        for (Lens lens : allLenses) {
            int index = lenses.indexOf(lens);
            Button b = button(lens.usable ? lens.name : lens.name + ": " + lens.problem, v -> {
                open[0].dismiss();
                switchLens(index);
            });
            b.setTextColor(0xFF222222);
            b.setEnabled(lens.usable);
            b.setAlpha(lens.usable ? 1f : 0.45f);
            panel.addView(b, new LinearLayout.LayoutParams(-1, dp(48)));
        }
        open[0] = dialog("Lens", panel);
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

    private void openLast() {
        if (lastPhoto == null) { toast("No photo yet"); return; }
        try {
            String type = getContentResolver().getType(lastPhoto);
            startActivity(new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(lastPhoto, type == null ? "image/*" : type)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (android.content.ActivityNotFoundException e) { toast("No app can open this photo"); }
    }

    /** Square thumbnail of the live view, taken as the photo is saved. */
    private Bitmap grabThumb() {
        try {
            Bitmap b = texture.getBitmap(144, 192);
            if (b == null) return null;
            Bitmap square = Bitmap.createBitmap(b, 0, 24, 144, 144);
            b.recycle();
            return square;
        } catch (Throwable t) { return null; }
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
                Bitmap b = app.getContentResolver().loadThumbnail(uri, new Size(144, 144), null);
                main.post(() -> { if (ui.thumb == null) ui.thumb = b; if (lastPhoto == null) lastPhoto = uri; ui.invalidate(); });
            } catch (Throwable ignored) { }
        });
    }

    /** Direct preview: shows the GPU view of the RAW frames once they arrive, and falls back if this lens cannot stream RAW. */
    private void syncGl() {
        boolean on = ui.viewfinder() && rawAdded && gl.recent();
        float alpha = (!ui.viewfinder() || on) ? 0f : 1f;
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
        } else if (ui.viewfinder() && rawAdded && !glFailed && SystemClock.uptimeMillis() - rawSince > 3000) {
            glFailed = true;
            toast("This lens cannot stream RAW for the GPU preview; using the standard viewfinder");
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
            int half = Math.round(Math.min(a.width(), a.height()) * 0.08f);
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
            afSearching = true; afFrozen = -1f; afSearchStart = SystemClock.uptimeMillis();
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
            else if (mode == 0 && ui.assist != null) { ui.assist = null; ui.invalidate(); }
            syncGl();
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
        if (ui != null) { ui.busy = value; ui.invalidate(); }
        if (ui != null && session != null && !ui.viewfinder()) updatePreview();
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(4), dp(4), dp(4), dp(4));
        return l;
    }

    private Button button(String text, View.OnClickListener click) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(WHITE);
        b.setTextSize(12);
        b.setAllCaps(false);
        b.setPadding(0, 0, 0, 0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setStateListAnimator(null);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setOnClickListener(click);
        return b;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}
