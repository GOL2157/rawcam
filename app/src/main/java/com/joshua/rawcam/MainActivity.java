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

/** RAW-only manual camera: every still is saved as a DNG, never JPEG. */
public class MainActivity extends Activity implements SensorEventListener {
    private static final int AMBER = 0xFFFFB000, WHITE = 0xFFF2F2F2;
    private static final int SS = 0, ISO = 1, MF = 2, WB = 3;
    private static final String[] NAMES = {"SHUTTER", "ISO", "FOCUS", "WB"};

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

    private final Param[] params = new Param[4];
    private final Handler main = new Handler(Looper.getMainLooper());
    private Handler io;
    private HandlerThread ioThread;

    private CameraManager manager;
    private final List<Lens> lenses = new ArrayList<>();      // usable ones
    private List<Lens> allLenses = new ArrayList<>();
    private int timerSeconds, countdown;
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
    private final Button[] tiles = new Button[4];
    private Button shutter, autoButton;
    private ImageButton gridButton, nightButton, flashButton;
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
        for (int i = 0; i < 4; i++) params[i] = new Param();
        params[SS].log = params[ISO].log = true;
        params[MF].squared = true; // finer control near infinity
        params[WB].manual = false;
        findLenses();
        buildUi();
        android.content.SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        overlay.grid = prefs.getBoolean("grid", true);
        overlay.level = prefs.getBoolean("level", true);
        overlay.histogram = prefs.getBoolean("histogram", true);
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
        countdown = timerSeconds;
        tick.run();
    }

    private void cancelTimer() {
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
        if (session == null) { setBusy(false); return; }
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
        dial.setVisibility(selected < 0 ? View.GONE : View.VISIBLE);
        if (selected >= 0) slider.setPosition(params[selected].position);
        refresh();
    }

    private void refresh() {
        for (int i = 0; i < 4; i++) {
            if (chars != null) tiles[i].setText(NAMES[i] + "\n" + format(i));
            tiles[i].setBackground(box(0xFF111111, selected == i ? AMBER : 0xFF111111));
        }
        if (selected >= 0 && chars != null) dialText.setText(NAMES[selected] + "   " + format(selected));
        autoButton.setVisibility(selected == WB ? View.VISIBLE : View.INVISIBLE);
        gridButton.setColorFilter(overlay.grid ? AMBER : WHITE);
        nightButton.setColorFilter(night ? AMBER : WHITE);
        flashButton.setColorFilter(flash ? AMBER : WHITE);
        flashButton.setImageResource(flash ? R.drawable.ic_flash_on : R.drawable.ic_flash_off);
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
        b.setBackground(box(0xFF111111, 0));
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

    private void showSettings() {
        LinearLayout panel = column();
        panel.setPadding(dp(20), dp(8), dp(20), dp(8));
        panel.addView(toggle("Grid", overlay.grid, on -> overlay.grid = on, "grid"));
        panel.addView(toggle("Level line", overlay.level, on -> overlay.level = on, "level"));
        panel.addView(toggle("Histogram", overlay.histogram, on -> overlay.histogram = on, "histogram"));

        final int[] choices = {0, 2, 10};
        Button timer = button("", null);
        Runnable label = () -> timer.setText("Self-timer: " + (timerSeconds == 0 ? "off" : timerSeconds + "s"));
        label.run();
        timer.setOnClickListener(v -> {
            int next = 0;
            for (int i = 0; i < choices.length; i++)
                if (choices[i] == timerSeconds) next = choices[(i + 1) % choices.length];
            timerSeconds = next;
            getPreferences(MODE_PRIVATE).edit().putInt("timer", next).apply();
            label.run();
        });
        panel.addView(timer, new LinearLayout.LayoutParams(-1, dp(48)));

        TextView heading = new TextView(this);
        heading.setText("Lenses found (tap to use)");
        heading.setPadding(0, dp(12), 0, dp(4));
        panel.addView(heading);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(panel);
        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle("Settings").setView(scroll).setPositiveButton("Close", null).create();
        for (Lens lens : allLenses) {
            int index = lenses.indexOf(lens);
            Button b = button(lens.usable ? lens.name : lens.name + ": no RAW, can't use", v -> {
                dialog.dismiss();
                switchLens(index);
            });
            b.setEnabled(lens.usable);
            b.setAlpha(lens.usable ? 1f : 0.45f);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(44));
            lp.setMargins(0, dp(3), 0, dp(3));
            panel.addView(b, lp);
        }
        dialog.show();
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
        root = new LinearLayout(this);
        root.setBackgroundColor(Color.BLACK);

        root.setOrientation(LinearLayout.VERTICAL);
        LinearLayout bar = new LinearLayout(this);
        bar.setPadding(dp(4), dp(4), dp(4), 0);
        gridButton = iconButton(R.drawable.ic_grid, "Grid", v -> {
            overlay.grid = !overlay.grid;
            getPreferences(MODE_PRIVATE).edit().putBoolean("grid", overlay.grid).apply();
            overlay.invalidate();
            refresh();
        });
        nightButton = iconButton(R.drawable.ic_night, "Night mode", v -> toggleNight());
        flashButton = iconButton(R.drawable.ic_flash_off, "Flash", v -> { flash = !flash; refresh(); });
        ImageButton switchButton = iconButton(R.drawable.ic_switch, "Switch lens", v -> switchLens(cameraIndex + 1));
        ImageButton settingsButton = iconButton(R.drawable.ic_settings, "Settings", v -> showSettings());
        ImageButton last = iconButton(R.drawable.ic_photo, "Open last photo", v -> openLast());
        for (ImageButton b : new ImageButton[]{gridButton, nightButton, flashButton, last}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, 1);
            lp.setMargins(dp(3), 0, dp(3), 0);
            bar.addView(b, lp);
        }
        root.addView(bar, new LinearLayout.LayoutParams(-1, dp(48)));
        LinearLayout body = new LinearLayout(this);
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout side = column();
        for (ImageButton b : new ImageButton[]{settingsButton, switchButton}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(56), dp(56));
            lp.setMargins(0, dp(4), 0, dp(4));
            side.addView(b, lp);
        }
        body.addView(side, new LinearLayout.LayoutParams(dp(64), -1));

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
        autoButton = button("AUTO", v -> {
            params[WB].manual = false;
            updatePreview();
        });
        head.addView(autoButton, new LinearLayout.LayoutParams(dp(80), dp(40)));
        dial.addView(head);
        slider = new Slider(this);
        slider.listener = position -> {
            if (selected < 0 || chars == null) return;
            params[selected].position = position;
            params[selected].manual = true;
            queueUpdate();
        };
        dial.addView(slider, new LinearLayout.LayoutParams(-1, dp(48)));
        stage.addView(dial, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        body.addView(stage, new LinearLayout.LayoutParams(0, -1, 1));

        LinearLayout list = column();
        for (int i = 0; i < 4; i++) {
            final int index = i;
            tiles[i] = button(NAMES[i], v -> select(index));
            tiles[i].setTextSize(14);
            list.addView(tiles[i], weighted());
        }
        body.addView(list, new LinearLayout.LayoutParams(dp(112), -1));

        LinearLayout right = column();
        right.setGravity(Gravity.CENTER);
        shutter = new Button(this);
        shutter.setContentDescription("Take RAW photo");
        shutter.setTextColor(Color.BLACK);
        shutter.setTextSize(28);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(Color.WHITE);
        circle.setStroke(dp(4), 0xFF777777);
        shutter.setBackground(circle);
        shutter.setOnClickListener(v -> takePhoto());
        right.addView(shutter, new LinearLayout.LayoutParams(dp(84), dp(84)));
        body.addView(right, new LinearLayout.LayoutParams(dp(112), -1));

        setContentView(root);
        refresh();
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
