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
import android.hardware.camera2.params.ColorSpaceTransform;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.RggbChannelVector;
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
    private final List<Lens> lenses = new ArrayList<>();      // usable ones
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
    private boolean busy, night, updateQueued, torch, rulersReady, savePng = true, assists = true;
    private int timerSeconds, countdown, bracketShots = 1, bracketStep = 1, evOffset;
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
        ui.grid = prefs.getBoolean("grid", true);
        ui.level = prefs.getBoolean("level", true);
        ui.showHist = prefs.getBoolean("histogram", true);
        assists = prefs.getBoolean("assists", true);
        bracketShots = prefs.getInt("shots", 1);
        bracketStep = prefs.getInt("step", 1);
        savePng = prefs.getBoolean("png", true);
        timerSeconds = prefs.getInt("timer", 0);
        ui.speed.pos = 999;   // 1/1000
        ui.power.pos = 0;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
        loadLastThumbnail();
    }

    @Override protected void onResume() {
        super.onResume();
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        ioThread = new HandlerThread("dng");
        ioThread.start();
        io = new Handler(ioThread.getLooper());
        Sensor s = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (s != null) sensors.registerListener(this, s, SensorManager.SENSOR_DELAY_UI);
        if (texture.isAvailable()) openCamera();
        main.post(ticker);
    }

    @Override protected void onPause() {
        main.removeCallbacks(ticker);
        sensors.unregisterListener(this);
        ioThread.quitSafely();
        try { ioThread.join(); } catch (InterruptedException ignored) { }
        closeCamera();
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

    @Override public void changed() {
        ui.invalidate();
        applyMono();
        if (updateQueued) return;
        updateQueued = true;
        main.postDelayed(() -> { updateQueued = false; updatePreview(); }, 33);
    }

    @Override public void shutter() { takePhoto(); }
    @Override public void settings() { showSettings(); }
    @Override public void lenses() { showLenses(); }
    @Override public void lastPhoto() { openLast(); }
    @Override public void terminal() { new Terminal(this).show(); }

    @Override public void previewRect(int left, int top, int width, int height) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) stage.getLayoutParams();
        lp.leftMargin = left;
        lp.topMargin = top;
        lp.width = width;
        lp.height = height;
        stage.setLayoutParams(lp);
        stage.post(this::fitPreview);
    }

    /** MONO mode: the preview is shown grey, and the R, G and B sliders weight each colour like a filter on B&W film. */
    private void applyMono() {
        if (texture == null) return;
        if (!ui.mono) { texture.setLayerPaint(null); return; }
        float[] w = ui.gains;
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
            ui.status = "No RAW lens available";
            ui.invalidate();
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
            reader = ImageReader.newInstance(rawSize.getWidth(), rawSize.getHeight(), ImageFormat.RAW_SENSOR, 2);
            reader.setOnImageAvailableListener(r -> {
                Image img = r.acquireNextImage();
                if (img == null) return;
                pendingImage = img;
                saveIfReady();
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
            camera.createCaptureSessionByOutputConfigurations(outputs, callback, main);
        } catch (CameraAccessException | IllegalArgumentException e) { toast("Lens failed: " + e.getMessage()); }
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
        session = null; camera = null; reader = null; previewSurface = null;
        pendingImage = null; pendingResult = null;
        setBusy(false);
    }

    private int flashMax() {
        if (Build.VERSION.SDK_INT >= 35) {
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
        if (!still && exposure > 100_000_000L) {
            iso = (int) Math.min(isoRange.getUpper(), iso * (exposure / 100_000_000.0));
            exposure = 100_000_000L;
        }
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure);
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(exposure, 33_333_333L));
        // Torch rather than a single pulse: many phones will not fire a pulse with auto exposure off.
        b.set(CaptureRequest.FLASH_MODE, torch ? CameraMetadata.FLASH_MODE_TORCH : CameraMetadata.FLASH_MODE_OFF);
        if (torch && Build.VERSION.SDK_INT >= 35 && flashMax() > 1)
            b.set(new CaptureRequest.Key<>("android.flash.strengthLevel", Integer.class), Math.max(1, Math.round(ui.power.tick() / 100f * flashMax())));
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
        if (ui.focus.enabled) b.set(CaptureRequest.LENS_FOCUS_DISTANCE, (float) ui.focus.diopters(ui.focus.tick()));
        if (ui.gainsManual && !ui.mono && lastCcm != null) {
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
            if (ui.gainsManual && !ui.mono) return;
            ColorSpaceTransform c = r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
            if (c != null) lastCcm = c;
            // Show what the camera's automatic white balance chose, until a slider is touched.
            RggbChannelVector g = r.get(CaptureResult.COLOR_CORRECTION_GAINS);
            if (g != null && !ui.mono) {
                float green = (g.getGreenEven() + g.getGreenOdd()) / 2f;
                float[] v = {g.getRed() / green, 1f, g.getBlue() / green};
                for (int i = 0; i < 3; i++) {
                    ui.autoGains[i] = Math.max(CameraUi.LO, Math.min(CameraUi.HI, v[i]));
                    ui.gains[i] = ui.autoGains[i];
                }
            }
        }
    };

    private void updatePreview() {
        ui.invalidate();
        if (session == null) return;
        try {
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

    private void takePhoto() {
        if (session == null || busy) return;
        setBusy(true);
        bracket.clear();
        bracket.add(0);
        for (int i = 1; i <= bracketShots / 2; i++) {
            bracket.add(-i * bracketStep);
            bracket.add(i * bracketStep);
        }
        countdown = timerSeconds;
        tick.run();
    }

    private void cancelTimer() {
        bracket.clear();
        main.removeCallbacks(tick);
        countdown = 0;
        if (ui != null) { ui.countdown = ""; ui.invalidate(); }
    }

    private boolean hasFlash() {
        try {
            // Ask the camera that is opened: a lens inside it may not report the LED itself.
            return Boolean.TRUE.equals(manager.getCameraCharacteristics(lenses.get(cameraIndex).openId)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
        } catch (CameraAccessException | IllegalArgumentException e) { return false; }
    }

    private final Runnable shoot = this::shootNow;

    private void capture() {
        if (session == null || bracket.isEmpty()) { setBusy(false); return; }
        evOffset = bracket.poll();
        boolean wantFlash = ui.power.tick() > 0;
        if (wantFlash && hasFlash()) {
            torch = true;
            updatePreview();
            main.postDelayed(shoot, 700); // let the LED reach full brightness
        } else {
            if (wantFlash) toast("This lens has no flash");
            shootNow();
        }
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
        try {
            CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(reader.getSurface());
            apply(b, true);
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON);
            session.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest q, TotalCaptureResult r) {
                    long keep = (long) (Ruler.Speed.seconds(ui.speed.tick()) * 1000) - (SystemClock.uptimeMillis() - shotStart);
                    if (torch) main.postDelayed(lightOff, Math.max(0, keep));
                    String physical = lenses.get(cameraIndex).physicalId;
                    pendingResult = physical == null ? r : r.getPhysicalCameraResults().get(physical);
                    if (pendingResult == null) { setBusy(false); toast("This lens returned no RAW data"); return; }
                    saveIfReady();
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest q, CaptureFailure f) {
                    torchOff();
                    bracket.clear();
                    setBusy(false);
                    toast("Capture failed");
                }
            }, main);
        } catch (CameraAccessException e) { torchOff(); setBusy(false); toast(e.getMessage()); }
    }

    private void saveIfReady() {
        if (pendingImage == null || pendingResult == null) return;
        final Image image = pendingImage;
        final CaptureResult result = pendingResult;
        final CameraCharacteristics c = chars;
        final int orientation = exifOrientation();
        final boolean wantPng = savePng;
        final android.content.Context app = getApplicationContext();
        pendingImage = null;
        pendingResult = null;
        final Bitmap thumb = grabThumb();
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
                uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                    dng.writeImage(bytes, image);
                    byte[] file = bytes.toByteArray();
                    if (wantPng) {
                        temp = new java.io.File(app.getCacheDir(), base + ".dng");
                        try (java.io.FileOutputStream t = new java.io.FileOutputStream(temp)) { t.write(file); }
                    }
                    out.write(file);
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
                CONVERTER.execute(() -> convertToPng(app, input, base, 1.0));
            }
            main.post(() -> {
                if (failure != null) {
                    bracket.clear();
                    setBusy(false);
                    toast("Save failed: " + failure);
                    return;
                }
                lastPhoto = saved;
                if (thumb != null) { ui.thumb = thumb; ui.invalidate(); }
                if (!bracket.isEmpty()) capture();
                else { setBusy(false); toast("DNG saved to DCIM/RawCam"); }
            });
        });
    }

    /** Runs on its own thread: LibRaw develop, then publish the PNG next to the DNG. */
    private void convertToPng(android.content.Context app, java.io.File dng, String base, double zoom) {
        java.io.File png = new java.io.File(app.getCacheDir(), base + ".png");
        String message;
        try {
            String error = Raw.convert(dng.getPath(), png.getPath(), zoom);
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
        int display = getWindowManager().getDefaultDisplay().getRotation() * 90;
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
        rulersReady = true;
        ui.invalidate();
    }

    // ---------- dialogs ----------

    private void switchLens(int index) {
        if (busy || lenses.isEmpty()) return;
        closeCamera();
        cameraIndex = index % lenses.size();
        lastCcm = null;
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

    private void showSettings() {
        LinearLayout panel = panel();
        panel.addView(toggle("Grid", ui.grid, on -> ui.grid = on, "grid"));
        panel.addView(toggle("Level line", ui.level, on -> ui.level = on, "level"));
        panel.addView(toggle("Histogram", ui.showHist, on -> ui.showHist = on, "histogram"));
        panel.addView(toggle("Focus peaking and zebra while using dials", assists, on -> assists = on, "assists"));
        panel.addView(toggle("Also save processed PNG (16-bit sRGB)", savePng, on -> savePng = on, "png"));
        panel.addView(toggle("Red night mode", night, on -> { if (on != night) toggleNight(); }, "night"));
        panel.addView(cycle("Self-timer", "timer", new int[]{0, 2, 10}, new String[]{"off", "2s", "10s"},
                () -> timerSeconds, v -> timerSeconds = v), new LinearLayout.LayoutParams(-1, dp(48)));
        panel.addView(cycle("Exposure bracketing", "shots", new int[]{1, 3, 5}, new String[]{"off", "3 shots", "5 shots"},
                () -> bracketShots, v -> bracketShots = v), new LinearLayout.LayoutParams(-1, dp(48)));
        panel.addView(cycle("Bracket step", "step", new int[]{1, 2}, new String[]{"1 stop", "2 stops"},
                () -> bracketStep, v -> bracketStep = v), new LinearLayout.LayoutParams(-1, dp(48)));
        dialog("Settings", panel);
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

    /** A button that steps through a few choices and remembers the one picked. */
    private Button cycle(String title, String key, int[] values, String[] names,
                         java.util.function.IntSupplier get, java.util.function.IntConsumer set) {
        Button b = button("", null);
        b.setTextColor(0xFF222222);
        Runnable label = () -> {
            for (int i = 0; i < values.length; i++)
                if (values[i] == get.getAsInt()) b.setText(title + ": " + names[i]);
        };
        label.run();
        b.setOnClickListener(v -> {
            int next = values[0];
            for (int i = 0; i < values.length; i++)
                if (values[i] == get.getAsInt()) next = values[(i + 1) % values.length];
            set.accept(next);
            getPreferences(MODE_PRIVATE).edit().putInt(key, next).apply();
            label.run();
        });
        return b;
    }

    private Switch toggle(String text, boolean value, java.util.function.Consumer<Boolean> set, String key) {
        Switch s = new Switch(this);
        s.setText(text);
        s.setChecked(value);
        s.setMinHeight(dp(44));
        s.setOnCheckedChangeListener((v, on) -> {
            set.accept(on);
            getPreferences(MODE_PRIVATE).edit().putBoolean(key, on).apply();
            ui.invalidate();
        });
        return s;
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
        double ratio = (double) previewSize.getHeight() / previewSize.getWidth(); // portrait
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
        int rotation = getWindowManager().getDefaultDisplay().getRotation();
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

    /** Histogram, focus peaking and zebra from the processed preview (not the RAW data), plus storage and battery. */
    private final Runnable ticker = new Runnable() {
        private int count = 0;
        public void run() {
            int mode = assists ? ui.assistMode() : 0;
            if (session != null && texture.isAvailable() && (ui.showHist || mode != 0)) analyse(mode);
            else if (mode == 0 && ui.assist != null) { ui.assist = null; ui.invalidate(); }
            if (count++ % 10 == 0) {
                BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
                long gb = new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes() / 1_000_000_000L;
                ui.status = String.format(Locale.US, "%d GB  \u00b7  %d%%", gb,
                        bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY));
                ui.invalidate();
            }
            main.postDelayed(this, mode != 0 ? 100 : 400);
        }
    };

    private final int[] pixels = new int[180 * 240];
    private final float[] luma = new float[180 * 240];
    private Bitmap overlayBitmap;

    private void analyse(int mode) {
        final int w = 180, h = 240;
        if (analysis == null) analysis = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        try { texture.getBitmap(analysis); } catch (Throwable t) { return; }
        analysis.getPixels(pixels, 0, w, 0, 0, w, h);
        for (int[] ch : ui.hist) Arrays.fill(ch, 0);
        for (int i = 0; i < pixels.length; i++) {
            int p = pixels[i];
            int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
            ui.hist[0][r >> 3]++;
            ui.hist[1][g >> 3]++;
            ui.hist[2][b >> 3]++;
            luma[i] = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f;
        }
        if (mode == 0) { ui.assist = null; ui.invalidate(); return; }
        int[] out = new int[w * h];
        if (mode == 1) {                         // focus peaking: strong edges in green
            for (int y = 1; y < h - 1; y++)
                for (int x = 1; x < w - 1; x++) {
                    int i = y * w + x;
                    float e = 8 * luma[i] - luma[i - 1] - luma[i + 1] - luma[i - w] - luma[i + w]
                            - luma[i - w - 1] - luma[i - w + 1] - luma[i + w - 1] - luma[i + w + 1];
                    if (Math.abs(e) > 0.25f) out[i] = 0xFF00FF00;
                }
        } else {                                 // zebra: red = clipped highlights, blue = crushed shadows
            for (int y = 0; y < h; y++)
                for (int x = 0; x < w; x++) {
                    int i = y * w + x;
                    if (((x + y) / 3) % 2 != 0) continue;
                    if (luma[i] >= 0.94f) out[i] = 0xCCFF3B30;
                    else if (luma[i] <= 0.04f) out[i] = 0xCC2D7DFF;
                }
        }
        if (overlayBitmap == null) overlayBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        overlayBitmap.setPixels(out, 0, w, 0, 0, w, h);
        ui.assist = overlayBitmap;
        ui.invalidate();
    }

    @Override public void onSensorChanged(SensorEvent e) {
        ui.tilt = (float) Math.toDegrees(Math.atan2(-e.values[0], e.values[1]));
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
