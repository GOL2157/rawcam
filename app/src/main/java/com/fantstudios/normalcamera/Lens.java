package com.fantstudios.normalcamera;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.util.SizeF;

import java.util.*;

/** A camera sensor found on the phone, including ones not in the public camera list. */
class Lens {
    final String openId;      // Id passed to openCamera
    final String physicalId;  // Set when the lens is only reachable through a logical camera
    final CameraCharacteristics chars;
    final String problem;     // Why the lens cannot be used, or null
    final boolean usable;     // RAW + manual sensor + the metadata a DNG needs     // supports RAW and manual sensor control
    final String name;

    private Lens(String openId, String physicalId, CameraCharacteristics c) {
        this.openId = openId;
        this.physicalId = physicalId;
        this.chars = c;
        boolean raw = false, manual = false;
        int[] caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps != null)
            for (int cap : caps) {
                raw |= cap == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW;
                manual |= cap == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR;
            }
        android.hardware.camera2.params.StreamConfigurationMap map =
                c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        // DngCreator refuses to write a DNG unless the camera reports its color calibration.
        String missing = null;
        if (map == null || map.getOutputSizes(android.graphics.ImageFormat.RAW_SENSOR) == null) missing = "no RAW output";
        else if (c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) == null) missing = "no color calibration (CalibrationIlluminant1)";
        else if (c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) == null) missing = "no color matrix";
        else if (c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1) == null) missing = "no forward matrix";
        else if (c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1) == null) missing = "no calibration transform";
        else if (c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) == null) missing = "no CFA pattern";
        else if (c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN) == null) missing = "no black level";
        else if (c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) == null) missing = "no white level";
        else if (!(raw && manual)) missing = "no RAW or manual control";
        problem = missing;
        usable = missing == null;
        Integer facing = c.get(CameraCharacteristics.LENS_FACING);
        float[] focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        String side = facing != null && facing == CameraMetadata.LENS_FACING_FRONT ? "Front" : "Back";
        String mm = "";
        if (focal != null && focal.length > 0 && size != null) {
            double diagonal = Math.hypot(size.getWidth(), size.getHeight());
            mm = " " + Math.round(focal[0] * 43.27 / diagonal) + "mm";
        }
        name = side + mm + " (id " + (physicalId == null ? openId : openId + "/" + physicalId) + ")";
    }

    private String key() {
        float[] focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        return chars.get(CameraCharacteristics.LENS_FACING) + "|" + Arrays.toString(focal) + "|"
                + chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) + "|" + usable;
    }

    /** Public cameras first, then physical lenses inside logical cameras, then hidden ids. */
    static List<Lens> find(CameraManager manager) {
        Map<String, Lens> found = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        try {
            String[] listed = manager.getCameraIdList();
            for (String id : listed) {
                seen.add(id);
                add(found, new Lens(id, null, manager.getCameraCharacteristics(id)));
            }
            for (String id : listed)
                for (String physical : manager.getCameraCharacteristics(id).getPhysicalCameraIds()) {
                    if (!seen.add(physical)) continue;
                    add(found, new Lens(id, physical, manager.getCameraCharacteristics(physical)));
                }
        } catch (Exception ignored) { }
        for (int i = 0; i < 128; i++) {
            String id = String.valueOf(i);
            if (seen.contains(id)) continue;
            try {
                add(found, new Lens(id, null, manager.getCameraCharacteristics(id)));
            } catch (Exception ignored) { } // No camera with this id
        }
        return new ArrayList<>(found.values());
    }

    private static void add(Map<String, Lens> found, Lens lens) {
        if (!found.containsKey(lens.key())) found.put(lens.key(), lens);
    }
}
