package com.fantstudios.normalcamera;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.BlackLevelPattern;
import android.hardware.camera2.params.MandatoryStreamCombination;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.util.Size;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Reads what the camera reports about RAW output. Read-only: opens nothing and starts no stream. */
class RawCapabilityChecker {
    private RawCapabilityChecker() { }

    /**
     * @param rawSize        RAW size the app is using now, or null (then the largest reported size is checked)
     * @param previewSize    preview size the app is using now, or null
     * @param sessionRunning true when the app's preview + RAW session is open right now
     * @return the fastest frame rate the RAW stream timing allows at the checked size, 0 when unknown
     */
    static double check(RecordingStatusModel m, Lens lens, Size rawSize, Size previewSize, boolean sessionRunning) {
        CameraCharacteristics c = lens.chars;
        m.section("CAMERA " + lens.name);

        boolean rawCap = false;
        int[] caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps != null) for (int cap : caps) rawCap |= cap == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW;

        StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.RAW_SENSOR);

        sensorDetails(m, c);

        // ---- RAW sizes and frame durations ----
        double maxFps = 0;
        if (!rawCap) {
            m.add(RecordingStatusModel.Level.FAIL, "RAW capability is not listed by this camera");
            m.gate(RecordingStatusModel.Gate.RAW_CAPTURE, RecordingStatusModel.Level.FAIL, "camera does not list RAW capability");
        } else if (sizes == null || sizes.length == 0) {
            m.add(RecordingStatusModel.Level.FAIL, "No RAW_SENSOR output sizes reported");
            m.gate(RecordingStatusModel.Gate.RAW_CAPTURE, RecordingStatusModel.Level.FAIL, "no RAW output sizes");
        } else {
            Size[] sorted = sizes.clone();
            Arrays.sort(sorted, (a, b) -> Long.compare((long) b.getWidth() * b.getHeight(), (long) a.getWidth() * a.getHeight()));
            Size use = rawSize != null ? rawSize : sorted[0];
            m.section("RAW OUTPUT SIZES");
            for (int i = 0; i < sorted.length && i < 4; i++) {
                Size s = sorted[i];
                long dur = map.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, s);
                long stall = map.getOutputStallDuration(ImageFormat.RAW_SENSOR, s);
                m.info(String.format(Locale.US, "%dx%d%s  %s  stall %s", s.getWidth(), s.getHeight(),
                        s.equals(use) ? " (checked)" : "", fpsText(dur), stall > 0 ? ms(stall) : "none reported"));
            }
            long dur = map.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, use);
            if (dur <= 0) {
                m.add(RecordingStatusModel.Level.FAIL, "No minimum frame duration reported for " + use);
                m.gate(RecordingStatusModel.Gate.RAW_CAPTURE, RecordingStatusModel.Level.FAIL, "no frame duration for " + use);
            } else {
                maxFps = 1e9 / dur;
                m.rawW = use.getWidth();
                m.rawH = use.getHeight();
                m.rawMaxFps = maxFps;
                m.add(RecordingStatusModel.Level.PASS, String.format(Locale.US, "RAW %dx%d, up to %.1f fps by frame duration", use.getWidth(), use.getHeight(), maxFps));
                m.gate(RecordingStatusModel.Gate.RAW_CAPTURE, RecordingStatusModel.Level.PASS,
                        String.format(Locale.US, "%dx%d up to %.1f fps (reported, not measured)", use.getWidth(), use.getHeight(), maxFps));
            }
        }

        previewCombination(m, c, rawSize, previewSize, sessionRunning);
        return maxFps;
    }

    private static void sensorDetails(RecordingStatusModel m, CameraCharacteristics c) {
        m.section("SENSOR");
        Size pixel = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        Rect active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Rect pre = c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE);
        m.info("Pixel array: " + (pixel == null ? "missing" : pixel.toString()));
        m.info("Active array: " + (active == null ? "missing" : active.width() + "x" + active.height()));
        m.info("Pre-correction active: " + (pre == null ? "missing" : pre.width() + "x" + pre.height()));
        Integer orient = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
        m.info("Sensor orientation: " + (orient == null ? "missing" : orient + " deg"));

        Integer cfa = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
        String[] cfaNames = {"RGGB", "GRBG", "GBRG", "BGGR", "RGB (no mosaic)"};
        m.add(cfa == null ? RecordingStatusModel.Level.FAIL : RecordingStatusModel.Level.INFO,
                "CFA: " + (cfa == null ? "missing" : cfa >= 0 && cfa < cfaNames.length ? cfaNames[cfa] : "unknown " + cfa));

        BlackLevelPattern bl = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
        m.add(bl == null ? RecordingStatusModel.Level.FAIL : RecordingStatusModel.Level.INFO,
                "Black level: " + (bl == null ? "missing"
                        : bl.getOffsetForIndex(0, 0) + " " + bl.getOffsetForIndex(1, 0) + " " + bl.getOffsetForIndex(0, 1) + " " + bl.getOffsetForIndex(1, 1)));
        Integer white = c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
        if (white == null) m.add(RecordingStatusModel.Level.FAIL, "White level: missing");
        else m.info("White level: " + white + " (about " + (32 - Integer.numberOfLeadingZeros(white)) + " bits)");

        Integer ts = c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
        m.info("Timestamp source: " + (ts == null ? "missing" : ts == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME ? "realtime (matches the clock)" : "unknown / sensor start"));

        m.section("COLOUR CALIBRATION (needed to develop RAW)");
        presence(m, "Illuminant 1", c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) != null);
        presence(m, "Colour transform 1", c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) != null);
        presence(m, "Forward matrix 1", c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1) != null);
        presence(m, "Calibration transform 1", c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1) != null);
        m.info("Second illuminant set: " + (c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2) != null ? "yes" : "no"));
    }

    private static void presence(RecordingStatusModel m, String name, boolean present) {
        m.add(present ? RecordingStatusModel.Level.PASS : RecordingStatusModel.Level.FAIL, name + (present ? ": present" : ": missing"));
    }

    /**
     * RAW + preview together. Only an open session proves it, so the answer is a pass only while the app's own
     * preview + RAW session is running; the list of required combinations is shown as information.
     */
    private static void previewCombination(RecordingStatusModel m, CameraCharacteristics c, Size raw, Size preview, boolean running) {
        m.section("RAW + PREVIEW");
        int combosWithBoth = -1;
        try {
            MandatoryStreamCombination[] combos = c.get(CameraCharacteristics.SCALER_MANDATORY_STREAM_COMBINATIONS);
            if (combos != null) {
                combosWithBoth = 0;
                for (MandatoryStreamCombination combo : combos) {
                    boolean hasRaw = false, hasPrivate = false;
                    List<MandatoryStreamCombination.MandatoryStreamInformation> streams = combo.getStreamsInformation();
                    for (MandatoryStreamCombination.MandatoryStreamInformation s : streams) {
                        hasRaw |= s.getFormat() == ImageFormat.RAW_SENSOR;
                        hasPrivate |= s.getFormat() == ImageFormat.PRIVATE;
                    }
                    if (hasRaw && hasPrivate) combosWithBoth++;
                }
            }
        } catch (Exception ignored) { }
        m.info(combosWithBoth < 0 ? "Required stream combinations: not reported"
                : "Required combinations with preview + RAW: " + combosWithBoth);

        if (running && raw != null) {
            String p = preview == null ? "preview" : "preview " + preview;
            m.add(RecordingStatusModel.Level.PASS, "Session open now: " + p + " + RAW " + raw);
            m.gate(RecordingStatusModel.Gate.RAW_PREVIEW, RecordingStatusModel.Level.PASS, "session open with " + p + " + RAW " + raw);
        } else {
            m.add(RecordingStatusModel.Level.NV, "No open session to prove it. Turn the viewfinder on and check again.");
            m.gate(RecordingStatusModel.Gate.RAW_PREVIEW, RecordingStatusModel.Level.NV, "camera not open; open it and check again");
        }
    }

    private static String fpsText(long durNs) {
        return durNs > 0 ? String.format(Locale.US, "max %.1f fps (%s)", 1e9 / durNs, ms(durNs)) : "no frame duration";
    }

    private static String ms(long ns) { return String.format(Locale.US, "%.1f ms", ns / 1e6); }
}
