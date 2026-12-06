package com.joshua.rawcam;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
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
import android.util.Rational;
import android.util.Size;
import android.view.*;
import android.widget.*;

import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.ArrayDeque;

/** RAW-only manual camera: every still is saved as a DNG, never JPEG. */
public class MainActivity extends Activity implements SensorEventListener {
    private static final int AMBER = 0xFFFFB000, WHITE = 0xFFF2F2F2;
    private static final int SS = 0, ISO = 1, MF = 2, WB = 3, ZOOM = 4;
    private static final String[] NAMES = {"SHUTTER", "ISO", "FOCUS", "WB", "ZOOM"};

    /** One continuously adjustable setting. Position runs from 0 to 1. */
    private static class Param {
        double min, max, position;
        boolean log, squared;
        boolean manual = true;

        double value() {
            if (log) return min * Math.pow(max / min, position);
            return min + (max - min) * (squared ? position * position : position);
        }

        void range(double lo, double hi, double v) {
            min = lo;
            max = hi;
            v = Math.max(lo, Math.min(hi, v));
            if (hi <= lo) position = 0;
            else if (log) position = Math.log(v / lo) / Math.log(hi / lo);
            else position = squared ? Math.sqrt((v - lo) / (hi - lo)) : (v - lo) / (hi - lo);
        }
    }

    private final Param[] params = new Param[5];
    private final Handler main = new Handler(Looper.getMainLooper());
    private Handler io;
    private HandlerThread ioThread;

    private CameraManager manager;
    private final List<Lens> lenses = new ArrayList<>();      // usable ones
    private List<Lens> allLenses = new ArrayList<>();
    private int timerSeconds, countdown;
    private boolean savePng = true;
    private int taps;
    private long lastTap;
    private static final java.util.concurrent.ExecutorService CONVERTER = java.util.concurrent.Executors.newSingleThreadExecutor();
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
    private boolean busy, flash, night, updateQueued, torch;
    private ColorSpaceTransform lastCcm;
    private Uri lastPhoto;

    private TextureView texture;
    private Overlay overlay;
    private FrameLayout finder;
    private LinearLayout root, dial;
    private final Button[] tiles = new Button[5];
    private Button shutter, autoButton;
    private Button flashButton, lensButton;
    private Histogram histogram;
    private boolean showHistogram = true;
    private int bracketShots = 1, bracketStep = 1;
    private final ArrayDeque<Integer> bracket = new ArrayDeque<>();
    private int evOffset;
    private TextView status, dialText;
    private Slider slider;
    private int selected = SS;
    private SensorManager sensors;

    // ---------- lifecycle ----------

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        manager = (CameraManager) getSystemService(CAMERA_SERVICE);
        sensors = (SensorManager) getSystemService(SENSOR_SERVICE);
        for (int i = 0; i < 5; i++) params[i] = new Param();
        params[SS].log = params[ISO].log = params[ZOOM].log = true;
        params[ZOOM].range(1, 8, 1);
        params[MF].squared = true; // finer control near infinity
        params[WB].manual = false;
        findLenses();
        buildUi();
        android.content.SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        overlay.grid = prefs.getBoolean("grid", true);
        overlay.level = prefs.getBoolean("level", true);
        showHistogram = prefs.getBoolean("histogram", true);
        histogram.setVisibility(showHistogram ? View.VISIBLE : View.INVISIBLE);
        bracketShots = prefs.getInt("shots", 1);
        bracketStep = prefs.getInt("step", 1);
        savePng = prefs.getBoolean("png", true);
        timerSeconds = prefs.getInt("timer", 0);
        refresh();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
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

    // ---------- camera ----------

    private void findLenses() {
        allLenses = Lens.find(manager);
        for (Lens l : allLenses) if (l.usable) lenses.add(l);
    }

    private void openCamera() {
        if (camera != null || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        if (lenses.isEmpty()) {
            status.setText("This phone exposes no camera with RAW + manual sensor to apps");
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
            buildParams();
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

    /** Writes the current settings into a request. Preview exposure is capped so long shutters stay usable. */
    private void apply(CaptureRequest.Builder b, boolean still) {
        long exposure = (long) params[SS].value();
        int iso = (int) Math.round(params[ISO].value());
        if (still && evOffset != 0) {
            Range<Long> limits = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            exposure = limits.clamp((long) (exposure * Math.pow(2, evOffset)));
        }
        if (!still && exposure > 100_000_000L) {
            Range<Integer> r = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            iso = (int) Math.min(r.getUpper(), iso * (exposure / 100_000_000.0));
            exposure = 100_000_000L;
        }
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure);
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(exposure, 33_333_333L));
        // Torch rather than a single pulse: many phones will not fire a pulse with auto exposure off.
        b.set(CaptureRequest.FLASH_MODE, torch ? CameraMetadata.FLASH_MODE_TORCH : CameraMetadata.FLASH_MODE_OFF);
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
        if (params[MF].max > 0) b.set(CaptureRequest.LENS_FOCUS_DISTANCE, (float) params[MF].value());
        RggbChannelVector gains = params[WB].manual && lastCcm != null ? gainsFor(params[WB].value()) : null;
        if (gains != null) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF);
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX);
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, lastCcm);
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, gains);
        } else {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO);
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_FAST);
        }
    }

    /** White balance gains for a colour temperature, from the sensor's XYZ-to-camera matrices. */
    private RggbChannelVector gainsFor(double kelvin) {
        ColorSpaceTransform d65 = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1);
        ColorSpaceTransform a = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2);
        Integer first = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1);
        if (d65 == null) return null;
        if (a == null) a = d65;
        else if (first != null && first == CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_A) {
            ColorSpaceTransform t = d65; d65 = a; a = t;
        }
        double t = kelvin;
        double x = t <= 4000
                ? -0.2661239e9 / (t * t * t) - 0.2343589e6 / (t * t) + 0.8776956e3 / t + 0.179910
                : -3.0258469e9 / (t * t * t) + 2.1070379e6 / (t * t) + 0.2226347e3 / t + 0.240390;
        double y = t <= 4000
                ? -0.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
                : 3.0817580 * x * x * x - 5.87338670 * x * x + 3.75112997 * x - 0.37001483;
        double[] xyz = {x / y, 1, (1 - x - y) / y};
        double mix = Math.max(0, Math.min(1, (1 / t - 1 / 6504.0) / (1 / 2856.0 - 1 / 6504.0)));
        double[] n = new double[3];
        for (int row = 0; row < 3; row++)
            for (int col = 0; col < 3; col++) {
                double m = d65.getElement(col, row).doubleValue() * (1 - mix) + a.getElement(col, row).doubleValue() * mix;
                n[row] += m * xyz[col];
            }
        if (n[0] <= 0 || n[1] <= 0 || n[2] <= 0) return null;
        float r = (float) Math.max(1, n[1] / n[0]), blue = (float) Math.max(1, n[1] / n[2]);
        return new RggbChannelVector(r, 1, 1, blue);
    }

    private final CameraCaptureSession.CaptureCallback meter = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest q, TotalCaptureResult r) {
            if (!params[WB].manual) {
                ColorSpaceTransform c = r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
                if (c != null) lastCcm = c;
            }
        }
    };

    private void updatePreview() {
        refresh();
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
                shutter.setText("");
                capture();
                return;
            }
            shutter.setText(String.valueOf(countdown--));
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
        if (shutter != null) shutter.setText("");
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
        if (flash && hasFlash()) {
            torch = true;
            updatePreview();
            main.postDelayed(shoot, 700); // let the LED reach full brightness
        } else {
            if (flash) toast("This lens has no flash");
            shootNow();
        }
    }

    private void torchOff() {
        if (!torch) return;
        torch = false;
        updatePreview();
    }

    private void shootNow() {
        if (session == null) { setBusy(false); return; }
        try {
            CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(reader.getSurface());
            apply(b, true);
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON);
            session.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest q, TotalCaptureResult r) {
                    torchOff();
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
        final double zoom = params[ZOOM].value();
        final boolean wantPng = savePng;
        final android.content.Context app = getApplicationContext();
        pendingImage = null;
        pendingResult = null;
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
                        // The converter crops itself, so it gets the DNG before the crop tags are added.
                        temp = new java.io.File(app.getCacheDir(), base + ".dng");
                        try (java.io.FileOutputStream t = new java.io.FileOutputStream(temp)) { t.write(file); }
                    }
                    DngCrop.apply(file, zoom);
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
                CONVERTER.execute(() -> convertToPng(app, input, base, zoom));
            }
            main.post(() -> {
                if (failure != null) {
                    bracket.clear();
                    setBusy(false);
                    toast("Save failed: " + failure);
                    return;
                }
                lastPhoto = saved;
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

    // ---------- settings ----------

    private void buildParams() {
        // Keep the current values when switching cameras; use defaults the first time.
        boolean first = params[SS].max == 0;
        double exposureNow = first ? 20_000_000 : params[SS].value();
        double isoNow = first ? 400 : params[ISO].value();
        double focusNow = first ? 0 : params[MF].value();
        double kelvinNow = first ? 5600 : params[WB].value();
        Range<Long> exposure = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Range<Integer> iso = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        Float closest = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        params[SS].range(exposure.getLower(), exposure.getUpper(), exposureNow);
        params[ISO].range(iso.getLower(), iso.getUpper(), isoNow);
        params[MF].range(0, closest == null ? 0 : closest, focusNow);
        params[WB].range(2500, 8000, kelvinNow);
        lensButton.setText(lenses.get(cameraIndex).name.replaceAll(" \\(.*", "") + "  \u25be");
        transform();
        if (selected >= 0) slider.setPosition(params[selected].position);
        refresh();
    }

    private String format(int i) {
        double v = params[i].value();
        if (i == SS) {
            double s = v / 1e9;
            if (s < 0.1) return "1/" + Math.round(1 / s);
            if (s < 0.4) return String.format(Locale.US, "1/%.1f", 1 / s);
            return String.format(Locale.US, s < 10 ? "%.2fs" : "%.1fs", s);
        }
        if (i == ZOOM) return String.format(Locale.US, "%.1fx", v);
        if (i == ISO) return String.valueOf(Math.round(v));
        if (i == MF) {
            if (params[MF].max <= 0) return "FIXED";
            if (v < 0.005) return "\u221e";
            double m = 1 / v;
            return m < 1 ? String.format(Locale.US, "%.1fcm", m * 100) : String.format(Locale.US, "%.2fm", m);
        }
        return params[WB].manual ? Math.round(v) + "K" : "AUTO";
    }

    private void select(int i) {
        selected = selected == i ? -1 : i;
        dial.setVisibility(selected < 0 ? View.INVISIBLE : View.VISIBLE);
        if (selected >= 0) slider.setPosition(params[selected].position);
        refresh();
    }

    private void refresh() {
        for (int i = 0; i < 5; i++) {
            String value = chars == null && i != ZOOM ? "-" : format(i);
            tiles[i].setText(NAMES[i].replace("SHUTTER", "SHUT") + "\n" + value);
            tiles[i].setTextColor(selected == i ? AMBER : WHITE);
        }
        if (selected >= 0) dialText.setText(NAMES[selected] + "  " + (chars == null && selected != ZOOM ? "" : format(selected)));
        autoButton.setVisibility(selected == WB ? View.VISIBLE : View.INVISIBLE);
        flashButton.setText("FLASH\n" + (flash ? "ON" : "OFF"));
        flashButton.setTextColor(flash ? AMBER : WHITE);
    }

    /** Limits camera updates to about 30 per second while the slider moves. */
    private void queueUpdate() {
        refresh();
        if (updateQueued) return;
        updateQueued = true;
        main.postDelayed(() -> { updateQueued = false; updatePreview(); }, 33);
    }

    private ImageButton iconButton(int drawable, String description, View.OnClickListener click) {
        ImageButton b = new ImageButton(this);
        b.setImageResource(drawable);
        b.setColorFilter(WHITE);
        b.setContentDescription(description);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setOnClickListener(click);
        return b;
    }

    // ---------- UI ----------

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
        panel.addView(toggle("Grid", overlay.grid, on -> overlay.grid = on, "grid"));
        panel.addView(toggle("Level line", overlay.level, on -> overlay.level = on, "level"));
        panel.addView(toggle("Histogram", showHistogram, on -> {
            showHistogram = on;
            histogram.setVisibility(on ? View.VISIBLE : View.INVISIBLE);
        }, "histogram"));
        panel.addView(toggle("Also save processed PNG (16-bit sRGB)", savePng, on -> savePng = on, "png"));
        panel.addView(toggle("Red night mode", night, on -> { if (on != night) toggleNight(); }, "night"));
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
            b.setEnabled(lens.usable);
            b.setAlpha(lens.usable ? 1f : 0.45f);
            panel.addView(b, new LinearLayout.LayoutParams(-1, dp(48)));
        }
        open[0] = dialog("Lens", panel);
    }

    private void showPhotoSettings() {
        LinearLayout panel = panel();
        panel.addView(cycle("Self-timer", "timer", new int[]{0, 2, 10}, new String[]{"off", "2s", "10s"},
                () -> timerSeconds, v -> timerSeconds = v), new LinearLayout.LayoutParams(-1, dp(48)));
        panel.addView(cycle("Exposure bracketing", "shots", new int[]{1, 3, 5}, new String[]{"off", "3 shots", "5 shots"},
                () -> bracketShots, v -> bracketShots = v), new LinearLayout.LayoutParams(-1, dp(48)));
        panel.addView(cycle("Bracket step", "step", new int[]{1, 2}, new String[]{"1 stop", "2 stops"},
                () -> bracketStep, v -> bracketStep = v), new LinearLayout.LayoutParams(-1, dp(48)));
        dialog("Photo", panel);
    }

    /** A button that steps through a few choices and remembers the one picked. */
    private Button cycle(String title, String key, int[] values, String[] names,
                         java.util.function.IntSupplier get, java.util.function.IntConsumer set) {
        Button b = button("", null);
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
            overlay.invalidate();
            refresh();
        });
        return s;
    }

    private void buildUi() {
        root = column();
        root.setPadding(0, 0, 0, dp(8));
        root.setBackgroundColor(Color.BLACK);

        // Lens | storage and battery | settings
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        lensButton = button("LENS", v -> showLenses());
        top.addView(lensButton, new LinearLayout.LayoutParams(dp(112), -1));
        status = new TextView(this);
        status.setTextColor(0xFFBBBBBB);
        status.setTextSize(12);
        status.setGravity(Gravity.CENTER);
        status.setMinHeight(dp(48));
        // Hidden: tap the storage and battery text five times to open the terminal.
        status.setOnClickListener(v -> {
            long now = SystemClock.uptimeMillis();
            if (now - lastTap > 1500) taps = 0;
            lastTap = now;
            if (++taps >= 5) { taps = 0; new Terminal(this).show(); }
        });
        top.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        FrameLayout end = new FrameLayout(this);
        end.addView(iconButton(R.drawable.ic_settings, "Settings", v -> showSettings()),
                new FrameLayout.LayoutParams(dp(48), -1, Gravity.END));
        top.addView(end, new LinearLayout.LayoutParams(dp(112), -1));
        root.addView(top, new LinearLayout.LayoutParams(-1, dp(48)));

        // Live view
        FrameLayout stage = new FrameLayout(this);
        finder = new FrameLayout(this);
        texture = new TextureView(this);
        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) { openCamera(); }
            public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) { transform(); }
            public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { return true; }
            public void onSurfaceTextureUpdated(SurfaceTexture s) { }
        });
        overlay = new Overlay(this);
        finder.addView(texture, new FrameLayout.LayoutParams(-1, -1));
        finder.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        stage.addView(finder, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        root.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));

        histogram = new Histogram(this);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(-1, dp(40));
        hp.setMargins(dp(16), dp(6), dp(16), 0);
        root.addView(histogram, hp);

        // Slider
        dial = column();
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        dialText = new TextView(this);
        dialText.setTextColor(AMBER);
        dialText.setTextSize(14);
        dialText.setPadding(dp(12), 0, 0, 0);
        head.addView(dialText, new LinearLayout.LayoutParams(0, -2, 1));
        autoButton = button("AUTO", v -> {
            params[WB].manual = false;
            updatePreview();
        });
        head.addView(autoButton, new LinearLayout.LayoutParams(dp(64), dp(32)));
        dial.addView(head);
        slider = new Slider(this);
        slider.listener = position -> {
            if (selected < 0 || (chars == null && selected != ZOOM)) return;
            params[selected].position = position;
            if (selected == ZOOM) { transform(); refresh(); return; }
            params[selected].manual = true;
            queueUpdate();
        };
        slider.setPosition(params[SS].position);
        dial.addView(slider, new LinearLayout.LayoutParams(-1, dp(44)));
        root.addView(dial, new LinearLayout.LayoutParams(-1, -2));

        // Flash | WB | ISO | shutter | focus | zoom
        LinearLayout controls = new LinearLayout(this);
        flashButton = button("FLASH", v -> { flash = !flash; refresh(); });
        controls.addView(flashButton, new LinearLayout.LayoutParams(0, -1, 1));
        for (int i : new int[]{WB, ISO, SS, MF, ZOOM}) {
            tiles[i] = button(NAMES[i], v -> select(i));
            controls.addView(tiles[i], new LinearLayout.LayoutParams(0, -1, 1));
        }
        root.addView(controls, new LinearLayout.LayoutParams(-1, dp(52)));

        // Last photo | shutter | photo settings
        LinearLayout bottom = new LinearLayout(this);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        shutter = new Button(this);
        shutter.setContentDescription("Take RAW photo");
        shutter.setTextColor(Color.BLACK);
        shutter.setTextSize(24);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(Color.WHITE);
        circle.setStroke(dp(4), 0xFF777777);
        shutter.setBackground(circle);
        shutter.setOnClickListener(v -> takePhoto());
        View[] items = {
                iconButton(R.drawable.ic_photo, "Open last photo", v -> openLast()),
                shutter,
                iconButton(R.drawable.ic_timer, "Timer and bracketing", v -> showPhotoSettings())};
        for (View item : items) {
            FrameLayout cell = new FrameLayout(this);
            int size = dp(item == shutter ? 76 : 52);
            cell.addView(item, new FrameLayout.LayoutParams(size, size, Gravity.CENTER));
            bottom.addView(cell, new LinearLayout.LayoutParams(0, -1, 1));
        }
        root.addView(bottom, new LinearLayout.LayoutParams(-1, dp(92)));

        setContentView(root);
        refresh();
        stage.addOnLayoutChangeListener((v, a, b, c, d, e, f, g, h) -> v.post(this::fitPreview));
    }

    /** Sizes the viewfinder to the sensor's aspect ratio so nothing is cropped or stretched. */
    private void fitPreview() {
        if (previewSize == null) return;
        View stage = (View) finder.getParent();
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
        float zoom = (float) params[ZOOM].value();
        m.postScale(zoom, zoom, w / 2, h / 2);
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
        refresh();
    }

    private void openLast() {
        if (lastPhoto == null) { toast("No photo yet this session"); return; }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(lastPhoto, "image/x-adobe-dng")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (android.content.ActivityNotFoundException e) { toast("No app can open DNG"); }
    }

    /** Histogram (from the processed preview, not the RAW data) and status line. */
    private final Runnable ticker = new Runnable() {
        private int count = 0;
        public void run() {
            if (session != null && texture.isAvailable()) {
                Bitmap b = texture.getBitmap(72, 96);
                if (b != null) {
                    Arrays.fill(histogram.bins, 0);
                    for (int y = 0; y < b.getHeight(); y++)
                        for (int x = 0; x < b.getWidth(); x++) {
                            int c = b.getPixel(x, y);
                            int luma = (Color.red(c) * 54 + Color.green(c) * 183 + Color.blue(c) * 19) >> 8;
                            histogram.bins[luma >> 2]++;
                        }
                    b.recycle();
                    histogram.invalidate();
                }
                if (count++ % 10 == 0) {
                    BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
                    long gb = new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes() / 1_000_000_000L;
                    status.setText(String.format(Locale.US, "%d GB  \u00b7  %d%%", gb,
                            bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)));
                }
            }
            main.postDelayed(this, 500);
        }
    };

    @Override public void onSensorChanged(SensorEvent e) {
        overlay.roll = (float) Math.toDegrees(Math.atan2(-e.values[0], e.values[1]));
        overlay.invalidate();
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
        if (shutter != null) shutter.setAlpha(value ? 0.35f : 1f);
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private GradientDrawable box(int fill, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(12));
        if (stroke != 0) g.setStroke(dp(2), stroke);
        return g;
    }

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(4), dp(4), dp(4), dp(4));
        return l;
    }

    private LinearLayout.LayoutParams weighted() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, 0, 1);
        lp.setMargins(0, dp(3), 0, dp(3));
        return lp;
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
