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

/** RAW-only manual camera: every still is saved as a DNG, never JPEG. */
public class MainActivity extends Activity implements SensorEventListener {
    private static final int AMBER = 0xFFFFB000, WHITE = 0xFFF2F2F2;
    private static final int SS = 0, ISO = 1, WB = 2, MF = 3, EV = 4;
    private static final String[] NAMES = {"SHUTTER", "ISO", "WB", "FOCUS", "EV"};

    /** One adjustable setting. */
    private static class Param {
        final List<String> labels = new ArrayList<>();
        final List<Double> values = new ArrayList<>();
        int index;
        boolean manual;
        void add(String l, double v) { labels.add(l); values.add(v); }
        double value() { return values.get(index); }
        String label() { return labels.get(index); }
        void nearest(double v) {
            for (int i = 0; i < values.size(); i++)
                if (Math.abs(values.get(i) - v) < Math.abs(values.get(index) - v)) index = i;
        }
    }

    private final Param[] params = new Param[5];
    private final Handler main = new Handler(Looper.getMainLooper());
    private Handler io;
    private HandlerThread ioThread;

    private CameraManager manager;
    private final List<String> rawIds = new ArrayList<>();
    private int cameraIndex = 0, generation = 0;
    private CameraCharacteristics chars;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private CaptureRequest.Builder preview;
    private ImageReader reader;
    private Surface previewSurface;
    private Size rawSize, previewSize;

    private Image pendingImage;
    private TotalCaptureResult pendingResult;
    private boolean busy, aeLock, flash, night;
    private long lastExposure = 10_000_000L;
    private int lastIso = 100;
    private float lastFocus = 0;
    private ColorSpaceTransform lastCcm;
    private Uri lastPhoto;

    private TextureView texture;
    private Overlay overlay;
    private FrameLayout finder;
    private LinearLayout root, dial;
    private final Button[] tiles = new Button[5];
    private Button shutter, aeButton, gridButton, nightButton, flashButton;
    private TextView modeView, status, dialText;
    private SeekBar seek;
    private int selected = -1;
    private SensorManager sensors;

    // ---------- lifecycle ----------

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        manager = (CameraManager) getSystemService(CAMERA_SERVICE);
        sensors = (SensorManager) getSystemService(SENSOR_SERVICE);
        for (int i = 0; i < 5; i++) params[i] = new Param();
        findRawCameras();
        buildUi();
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

    private void findRawCameras() {
        try {
            for (String id : manager.getCameraIdList()) {
                int[] caps = manager.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
                boolean raw = false, manual = false;
                for (int c : caps) {
                    raw |= c == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW;
                    manual |= c == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR;
                }
                if (raw && manual) rawIds.add(id);
            }
        } catch (CameraAccessException e) { toast(e.getMessage()); }
    }

    private void openCamera() {
        if (camera != null || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        if (rawIds.isEmpty()) {
            status.setText("This phone exposes no camera with RAW + manual sensor to apps");
            return;
        }
        final int gen = ++generation;
        try {
            String id = rawIds.get(cameraIndex);
            chars = manager.getCameraCharacteristics(id);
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
        } catch (CameraAccessException e) { toast(e.getMessage()); }
    }

    private void startPreview(final int gen) {
        try {
            SurfaceTexture st = texture.getSurfaceTexture();
            st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            previewSurface = new Surface(st);
            preview = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            preview.addTarget(previewSurface);
            camera.createCaptureSession(Arrays.asList(previewSurface, reader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        public void onConfigured(CameraCaptureSession s) {
                            if (gen != generation) return;
                            session = s;
                            updatePreview();
                        }
                        public void onConfigureFailed(CameraCaptureSession s) { toast("Could not start preview"); }
                    }, main);
        } catch (CameraAccessException e) { toast(e.getMessage()); }
    }

    private void closeCamera() {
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
        boolean manualExposure = params[SS].manual || params[ISO].manual;
        if (manualExposure) {
            long exposure = params[SS].manual ? (long) params[SS].value() : lastExposure;
            int iso = params[ISO].manual ? (int) params[ISO].value() : lastIso;
            if (!still && exposure > 100_000_000L) {
                Range<Integer> r = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
                iso = (int) Math.min(r.getUpper(), iso * (exposure / 100_000_000.0));
                exposure = 100_000_000L;
            }
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure);
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(exposure, 33_333_333L));
            b.set(CaptureRequest.FLASH_MODE, still && flash ? CameraMetadata.FLASH_MODE_SINGLE : CameraMetadata.FLASH_MODE_OFF);
        } else {
            boolean fire = still && flash && Boolean.TRUE.equals(chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON);
            b.set(CaptureRequest.FLASH_MODE, fire ? CameraMetadata.FLASH_MODE_SINGLE : CameraMetadata.FLASH_MODE_OFF);
            b.set(CaptureRequest.CONTROL_AE_LOCK, aeLock);
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, (int) params[EV].value());
        }
        if (params[MF].manual) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, (float) params[MF].value());
        } else {
            Float min = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            b.set(CaptureRequest.CONTROL_AF_MODE, min != null && min > 0
                    ? CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE : CameraMetadata.CONTROL_AF_MODE_OFF);
        }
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
            // Remember what auto chose, so switching to manual starts from there.
            if (!params[SS].manual && !params[ISO].manual) {
                Long e = r.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                Integer i = r.get(CaptureResult.SENSOR_SENSITIVITY);
                if (e != null) lastExposure = e;
                if (i != null) lastIso = i;
            }
            Float f = r.get(CaptureResult.LENS_FOCUS_DISTANCE);
            if (f != null) lastFocus = f;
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

    private void takePhoto() {
        if (session == null || busy) return;
        setBusy(true);
        try {
            CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(reader.getSurface());
            apply(b, true);
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON);
            session.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest q, TotalCaptureResult r) {
                    pendingResult = r;
                    saveIfReady();
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest q, CaptureFailure f) {
                    setBusy(false);
                    toast("Capture failed");
                }
            }, main);
        } catch (CameraAccessException e) { setBusy(false); toast(e.getMessage()); }
    }

    private void saveIfReady() {
        if (pendingImage == null || pendingResult == null) return;
        final Image image = pendingImage;
        final TotalCaptureResult result = pendingResult;
        final CameraCharacteristics c = chars;
        final int orientation = exifOrientation();
        pendingImage = null;
        pendingResult = null;
        io.post(() -> {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME,
                    "RAW_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date()) + ".dng");
            v.put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/RawCam");
            Uri uri = null;
            String error = null;
            try (DngCreator dng = new DngCreator(c, result)) {
                dng.setOrientation(orientation);
                uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    dng.writeImage(out, image);
                }
            } catch (Exception e) {
                error = e.getMessage();
                if (uri != null) getContentResolver().delete(uri, null, null);
            } finally {
                image.close();
            }
            final Uri saved = uri;
            final String failure = error;
            main.post(() -> {
                setBusy(false);
                if (failure == null) { lastPhoto = saved; toast("DNG saved to DCIM/RawCam"); }
                else toast("Save failed: " + failure);
            });
        });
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
        for (int i = 0; i < 5; i++) params[i] = new Param();
        Range<Long> exposure = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        for (int d : new int[]{8000, 4000, 2000, 1000, 500, 250, 125, 60, 30, 15, 8, 4, 2}) {
            long ns = 1_000_000_000L / d;
            if (exposure.contains(ns)) params[SS].add("1/" + d, ns);
        }
        for (int s : new int[]{1, 2, 4, 8, 15, 30}) {
            long ns = s * 1_000_000_000L;
            if (exposure.contains(ns)) params[SS].add(s + "s", ns);
        }
        if (params[SS].values.isEmpty()) params[SS].add("MIN", exposure.getLower());
        params[SS].nearest(1e9 / 60);

        Range<Integer> iso = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        for (int s = iso.getLower(); s < iso.getUpper(); s *= 2) params[ISO].add("" + s, s);
        params[ISO].add("" + iso.getUpper(), iso.getUpper());

        for (int k : new int[]{2800, 3200, 4000, 4600, 5000, 5600, 6500, 7500}) params[WB].add(k + "K", k);
        params[WB].index = 5;

        Float min = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        float closest = min == null ? 0 : min;
        String[] names = {"10cm", "30cm", "50cm", "1m", "2m", "5m", "∞"};
        double[] diopters = {10, 3.33, 2, 1, 0.5, 0.2, 0};
        for (int i = 0; i < names.length; i++)
            if (diopters[i] <= closest) params[MF].add(names[i], diopters[i]);
        params[MF].index = params[MF].values.size() - 1;

        Range<Integer> ev = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        Rational step = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        for (int i = ev.getLower(); i <= ev.getUpper(); i++)
            params[EV].add(String.format(Locale.US, "%+.1f", i * step.doubleValue()), i);
        if (params[EV].values.isEmpty()) params[EV].add("0.0", 0);
        params[EV].nearest(0);
        selected = -1;
        dial.setVisibility(View.GONE);
    }

    private void select(int i) {
        if (chars == null || params[i].values.isEmpty()) return;
        selected = selected == i ? -1 : i;
        dial.setVisibility(selected < 0 ? View.GONE : View.VISIBLE);
        if (selected >= 0) {
            Param p = params[i];
            if (!p.manual) {
                if (i == SS) p.nearest(lastExposure);
                if (i == ISO) p.nearest(lastIso);
                if (i == MF) p.nearest(lastFocus);
            }
            seek.setMax(p.values.size() - 1);
            seek.setProgress(p.index);
        }
        refresh();
    }

    private void refresh() {
        if (params[SS].values.isEmpty()) return;
        for (int i = 0; i < 5; i++) {
            Param p = params[i];
            String value = i == EV ? p.label() : p.manual ? p.label() : i == MF ? "AF" : "AUTO";
            tiles[i].setText(NAMES[i] + (i == EV ? "" : p.manual ? "  M" : "  A") + "\n" + value);
            tiles[i].setBackground(box(0xFF111111, selected == i ? AMBER : 0xFF111111));
        }
        boolean manual = params[SS].manual || params[ISO].manual;
        modeView.setText(manual ? "M" : "P");
        if (selected >= 0) dialText.setText(NAMES[selected] + "   " + params[selected].label());
        aeButton.setText(aeLock ? "AE LOCK" : "AE");
        aeButton.setTextColor(aeLock ? AMBER : WHITE);
        gridButton.setTextColor(overlay.grid ? AMBER : WHITE);
        nightButton.setTextColor(night ? AMBER : WHITE);
        flashButton.setText(flash ? "FLASH ON" : "FLASH OFF");
    }

    // ---------- UI ----------

    private void buildUi() {
        root = new LinearLayout(this);
        root.setBackgroundColor(Color.BLACK);

        LinearLayout rail = column();
        aeButton = button("AE", v -> { aeLock = !aeLock; updatePreview(); });
        gridButton = button("GRID", v -> { overlay.grid = !overlay.grid; overlay.invalidate(); refresh(); });
        nightButton = button("NIGHT", v -> toggleNight());
        flashButton = button("FLASH OFF", v -> { flash = !flash; refresh(); });
        Button last = button("LAST", v -> openLast());
        for (Button b : new Button[]{aeButton, gridButton, nightButton, flashButton, last}) rail.addView(b, weighted());
        root.addView(rail, new LinearLayout.LayoutParams(dp(80), -1));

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

        status = new TextView(this);
        status.setTextColor(AMBER);
        status.setTextSize(12);
        status.setPadding(dp(8), dp(4), dp(8), dp(4));
        status.setBackgroundColor(0xBF000000);
        stage.addView(status, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END));

        dial = column();
        dial.setBackground(box(0xD9000000, 0));
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        dialText = new TextView(this);
        dialText.setTextColor(AMBER);
        dialText.setTextSize(18);
        dialText.setPadding(dp(12), 0, 0, 0);
        head.addView(dialText, new LinearLayout.LayoutParams(0, -2, 1));
        head.addView(button("AUTO", v -> {
            if (selected < 0) return;
            params[selected].manual = false;
            if (selected == EV) params[EV].nearest(0);
            select(selected);
            updatePreview();
        }), new LinearLayout.LayoutParams(dp(80), dp(44)));
        dial.addView(head);
        seek = new SeekBar(this);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int value, boolean user) {
                if (!user || selected < 0) return;
                params[selected].index = value;
                params[selected].manual = true;
                updatePreview();
            }
            public void onStartTrackingTouch(SeekBar s) { }
            public void onStopTrackingTouch(SeekBar s) { }
        });
        dial.addView(seek, new LinearLayout.LayoutParams(-1, dp(44)));
        dial.setVisibility(View.GONE);
        stage.addView(dial, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        root.addView(stage, new LinearLayout.LayoutParams(0, -1, 1));

        LinearLayout list = column();
        for (int i = 0; i < 5; i++) {
            final int index = i;
            tiles[i] = button(NAMES[i], v -> select(index));
            tiles[i].setTextSize(14);
            list.addView(tiles[i], weighted());
        }
        root.addView(list, new LinearLayout.LayoutParams(dp(112), -1));

        LinearLayout right = column();
        right.setGravity(Gravity.CENTER_HORIZONTAL);
        modeView = new TextView(this);
        modeView.setText("P");
        modeView.setTextSize(30);
        modeView.setTextColor(AMBER);
        modeView.setGravity(Gravity.CENTER);
        right.addView(modeView, new LinearLayout.LayoutParams(-1, 0, 1));
        shutter = new Button(this);
        shutter.setContentDescription("Take RAW photo");
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(Color.WHITE);
        circle.setStroke(dp(4), 0xFF777777);
        shutter.setBackground(circle);
        shutter.setOnClickListener(v -> takePhoto());
        right.addView(shutter, new LinearLayout.LayoutParams(dp(84), dp(84)));
        FrameLayout below = new FrameLayout(this);
        below.addView(button("SWITCH", v -> {
            if (busy || rawIds.size() < 2) return;
            closeCamera();
            cameraIndex = (cameraIndex + 1) % rawIds.size();
            lastCcm = null;
            openCamera();
        }), new FrameLayout.LayoutParams(dp(80), dp(48), Gravity.CENTER));
        right.addView(below, new LinearLayout.LayoutParams(-1, 0, 1));
        root.addView(right, new LinearLayout.LayoutParams(dp(112), -1));

        setContentView(root);
        stage.addOnLayoutChangeListener((v, a, b, c, d, e, f, g, h) -> v.post(this::fitPreview));
    }

    /** Sizes the viewfinder to the sensor's aspect ratio so nothing is cropped or stretched. */
    private void fitPreview() {
        if (previewSize == null) return;
        View stage = (View) finder.getParent();
        double ratio = (double) previewSize.getWidth() / previewSize.getHeight();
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
                Bitmap b = texture.getBitmap(96, 72);
                if (b != null) {
                    Arrays.fill(overlay.hist, 0);
                    for (int y = 0; y < b.getHeight(); y++)
                        for (int x = 0; x < b.getWidth(); x++) {
                            int c = b.getPixel(x, y);
                            int luma = (Color.red(c) * 54 + Color.green(c) * 183 + Color.blue(c) * 19) >> 8;
                            overlay.hist[luma >> 2]++;
                        }
                    b.recycle();
                    overlay.invalidate();
                }
                if (count++ % 10 == 0) {
                    BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
                    long gb = new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes() / 1_000_000_000L;
                    status.setText(String.format(Locale.US, "RAW %.1f MP  |  %d GB  |  %d%%",
                            rawSize.getWidth() * rawSize.getHeight() / 1e6, gb,
                            bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)));
                }
            }
            main.postDelayed(this, 500);
        }
    };

    @Override public void onSensorChanged(SensorEvent e) {
        double angle = Math.toDegrees(Math.atan2(e.values[1], e.values[0]));
        if (getWindowManager().getDefaultDisplay().getRotation() == Surface.ROTATION_270) angle += angle > 0 ? -180 : 180;
        overlay.roll = (float) angle;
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
        b.setBackground(box(0xFF111111, 0));
        b.setOnClickListener(click);
        return b;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}
