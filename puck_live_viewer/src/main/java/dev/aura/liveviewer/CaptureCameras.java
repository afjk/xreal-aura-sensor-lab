package dev.aura.liveviewer;

import static android.hardware.camera2.CameraCharacteristics.*;

import static dev.aura.liveviewer.DashboardSensors.object;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraManager;
import android.util.Size;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class CaptureCameras {
    static final String RGB = "0", DEPTH = "11";
    final JSONObject calibration = new JSONObject(), modes = new JSONObject();

    CaptureCameras(CameraManager manager) {
        for (String stream : new String[] {"rgb", "depth"}) {
            String id = stream.equals("rgb") ? RGB : DEPTH;
            int format = stream.equals("rgb") ? ImageFormat.YUV_420_888 : ImageFormat.DEPTH16;
            var modesForCamera = new JSONObject();
            JSONObject cal = object("camera_id", id, "source", "Camera2 CameraCharacteristics");
            try {
                var c = manager.getCameraCharacteristics(id);
                var map = c.get(SCALER_STREAM_CONFIGURATION_MAP);
                Size[] sizes = map == null ? null : map.getOutputSizes(format);
                if (sizes != null)
                    for (Size size : sizes) {
                        // The shared YUV encoder expects even-sized images.
                        if ((size.getWidth() % 2 != 0 || size.getHeight() % 2 != 0)
                                && stream.equals("rgb")) continue;
                        if (stream.equals("depth")
                                && (size.getWidth() != 160 || size.getHeight() != 160)) continue;
                        long min = map.getOutputMinFrameDuration(format, size);
                        var rates = new JSONArray();
                        var ranges = c.get(CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
                        int ceiling = 0;
                        if (ranges != null)
                            for (var r : ranges) ceiling = Math.max(ceiling, r.getUpper());
                        for (int rate : new int[] {5, 10, 15, 30})
                            if ((min > 0 || ceiling > 0)
                                    && (ceiling == 0 || rate <= ceiling)
                                    && (min == 0 || rate * min <= 1_010_000_000L)) rates.put(rate);
                        // 0 requests native delivery without an assumed frame rate.
                        rates.put(0);
                        modesForCamera.put(size.toString(), rates);
                    }
                Integer source = c.get(SENSOR_INFO_TIMESTAMP_SOURCE);
                cal.put("timestamp_source", source == null ? JSONObject.NULL : source)
                        .put(
                                "clock",
                                source != null && source == SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
                                        ? "android_elapsed_realtime"
                                        : "camera_" + id + "_unknown");
                cal.put(
                                "intrinsics",
                                parameter(
                                        c.get(LENS_INTRINSIC_CALIBRATION),
                                        "LENS_INTRINSIC_CALIBRATION"))
                        .put("distortion", parameter(c.get(LENS_DISTORTION), "LENS_DISTORTION"))
                        .put(
                                "rotation_xyzw",
                                parameter(c.get(LENS_POSE_ROTATION), "LENS_POSE_ROTATION"))
                        .put(
                                "optical_center_m",
                                parameter(c.get(LENS_POSE_TRANSLATION), "LENS_POSE_TRANSLATION"))
                        .put("pose_reference", orNull(c.get(LENS_POSE_REFERENCE)))
                        .put("lens_facing", orNull(c.get(LENS_FACING)))
                        .put(
                                "pre_correction_active_array",
                                rect(c.get(SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)))
                        .put("active_array", rect(c.get(SENSOR_INFO_ACTIVE_ARRAY_SIZE)))
                        .put("sensor_orientation_deg", orNull(c.get(SENSOR_ORIENTATION)));
            } catch (Exception e) {
                try {
                    cal.put("error", e.toString());
                } catch (JSONException ignored) {
                }
            }
            try {
                for (String key :
                        new String[] {
                            "intrinsics", "distortion", "rotation_xyzw", "optical_center_m"
                        })
                    if (!cal.has(key))
                        cal.put(key, missing(cal.optString("error", "Characteristic unavailable")));
                if (!cal.has("timestamp_source")) cal.put("timestamp_source", JSONObject.NULL);
                if (!cal.has("clock")) cal.put("clock", "camera_" + id + "_unknown");
                if (cal.optInt("pose_reference", -1) == LENS_POSE_REFERENCE_UNDEFINED) {
                    for (String key : new String[] {"rotation_xyzw", "optical_center_m"}) {
                        var value = cal.getJSONObject(key);
                        value.put("valid", false)
                                .put("reason", "Camera2 declares the pose reference undefined");
                    }
                }
                modes.put(stream, modesForCamera);
                calibration.put(stream, cal);
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
        try {
            var rgb = calibration.getJSONObject("rgb");
            var depth = calibration.getJSONObject("depth");
            calibration
                    .put(
                            "rgb_to_head",
                            missing(
                                    "Android XR does not expose a calibrated camera-to-head"
                                            + " transform"))
                    .put("rgb_to_depth", relative(rgb, depth, false))
                    .put("imu_to_rgb", relative(null, rgb, true))
                    .put("imu_to_depth", relative(null, depth, true))
                    .put(
                            "intrinsic_space",
                            "Camera2 pre-correction active-array pixels; output crop, rotation and"
                                    + " distortion processing can differ");
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JSONObject relative(JSONObject from, JSONObject to, boolean gyro) {
        int ref = to.optInt("pose_reference", -1);
        if (gyro
                ? ref != LENS_POSE_REFERENCE_GYROSCOPE
                : ref < 0
                        || ref == LENS_POSE_REFERENCE_UNDEFINED
                        || ref != from.optInt("pose_reference", -2)
                        || ref == LENS_POSE_REFERENCE_PRIMARY_CAMERA
                                && (to.isNull("lens_facing")
                                        || to.optInt("lens_facing") != from.optInt("lens_facing")))
            return missing("No confirmed shared Camera2 reference origin");
        try {
            var dst = matrix(to);
            double[][] src = gyro ? new double[][] {{1, 0, 0}, {0, 1, 0}, {0, 0, 1}} : matrix(from);
            var tc = to.getJSONObject("optical_center_m").getJSONArray("value");
            var fc =
                    gyro
                            ? new JSONArray("[0,0,0]")
                            : from.getJSONObject("optical_center_m").getJSONArray("value");
            var rows = new JSONArray();
            for (int i = 0; i < 3; i++) {
                var row = new JSONArray();
                for (int j = 0; j < 3; j++) {
                    double v = 0;
                    for (int k = 0; k < 3; k++) v += dst[i][k] * src[j][k];
                    row.put(v);
                }
                double t = 0;
                for (int k = 0; k < 3; k++) t += dst[i][k] * (fc.getDouble(k) - tc.getDouble(k));
                rows.put(row.put(t));
            }
            rows.put(new JSONArray("[0,0,0,1]"));
            return object(
                    "value",
                    rows,
                    "valid",
                    true,
                    "source",
                    "Camera2 LENS_POSE_*",
                    "convention",
                    "row-major destination_from_source, metres");
        } catch (JSONException e) {
            return missing("Missing Camera2 rotation or translation");
        }
    }

    private static double[][] matrix(JSONObject cam) throws JSONException {
        var q = cam.getJSONObject("rotation_xyzw").getJSONArray("value");
        double x = q.getDouble(0), y = q.getDouble(1), z = q.getDouble(2), w = q.getDouble(3);
        if (Math.abs(x * x + y * y + z * z + w * w - 1) > .01)
            throw new JSONException("Invalid quaternion");
        return new double[][] {
            {1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)},
            {2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)},
            {2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)}
        };
    }

    static Object rect(Rect r) {
        return r == null
                ? JSONObject.NULL
                : new JSONArray(java.util.List.of(r.left, r.top, r.right, r.bottom));
    }

    static Object orNull(Object v) {
        return v == null ? JSONObject.NULL : v;
    }

    static JSONObject missing(String why) {
        return object("value", null, "valid", false, "reason", why);
    }

    static JSONObject parameter(float[] array, String key) throws JSONException {
        return array == null
                ? missing(key + " unavailable")
                : object("value", new JSONArray(array), "valid", true, "source", key);
    }

    boolean supports(String stream, String resolution, int rate) {
        var rates = modes.optJSONObject(stream).optJSONArray(resolution);
        if (rates != null)
            for (int i = 0; i < rates.length(); i++) if (rate == rates.optInt(i)) return true;
        return false;
    }
}
