package dev.aura.liveviewer;

import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

final class DashboardSensors extends AndroidSensors {
    private final JSONObject catalog;
    private final Map<Sensor, Channel> bySensor = new HashMap<>();
    private final Map<String, Channel> channels = new LinkedHashMap<>();
    private Channel gravity, field, rotation, relative;
    private long count, lastReceived = -1;

    DashboardSensors(SensorManager manager, Handler handler, JSONObject catalog) {
        super(manager, handler, SensorManager.SENSOR_DELAY_GAME);
        this.catalog = catalog;
    }

    static JSONObject object(Object... entries) {
        var json = new JSONObject();
        try {
            for (int i = 0; i < entries.length; i += 2)
                json.put((String) entries[i], entries[i + 1] == null ? JSONObject.NULL : entries[i + 1]);
        } catch (JSONException e) { throw new IllegalArgumentException(e); }
        return json;
    }

    private static JSONArray vector(float[] values) {
        var result = new JSONArray();
        for (float v : values) result.put(Float.isFinite(v) ? (Object) v : JSONObject.NULL);
        return result;
    }

    private record Point(long ns, float[] values) {}
    private static final class Channel {
        final JSONObject definition;
        final ArrayDeque<Point> points = new ArrayDeque<>();
        float[] values = new float[0];
        long ns, received = -1, count, rateStart, rateCount, index, wallTimeMs;
        Integer accuracy;
        double hz;

        Channel(JSONObject definition) { this.definition = definition; }

        void append(long time, Integer accuracy, float[] sample, long now, long index) {
            if (count == 0 || time < ns) {
                points.clear(); rateStart = time; rateCount = 0; hz = 0;
            } else if (time - rateStart >= 1_000_000_000L) {
                hz = Math.round(rateCount * 1e10 / (time - rateStart)) / 10.0;
                rateStart = time; rateCount = 0;
            }
            count++; rateCount++;
            ns = time; received = now; this.accuracy = accuracy;
            this.index = index;
            wallTimeMs = System.currentTimeMillis();
            if (values.length != sample.length) values = new float[sample.length];
            System.arraycopy(sample, 0, values, 0, sample.length);
            if (points.isEmpty() || time - points.getLast().ns() >= 25_000_000L) {
                if (points.size() == 240) points.removeFirst();
                points.addLast(new Point(time, Arrays.copyOf(sample, sample.length)));
            }
        }
        boolean fresh(long now) { return received >= 0 && now - received < 2000 && values.length >= 3; }
    }

    static void describe(JSONObject definition, JSONObject catalog) {
        String name = definition.optString("name");
        JSONObject standard =
                catalog.optJSONObject("android")
                        .optJSONObject(Integer.toString(definition.optInt("type_id")));
        JSONObject vendor =
                catalog.optJSONObject("vendor").optJSONObject(definition.optString("type"));
        JSONObject info = vendor != null ? vendor : standard;
        try {
            String label = info != null ? info.getString("label") : name;
            if (name.startsWith("main ")) label = "主 " + label;
            if (name.startsWith("minor ")) label = "副 " + label;
            if (name.startsWith("temperature of ntc"))
                label +=
                        " "
                                + name.substring("temperature of ".length())
                                        .toUpperCase(java.util.Locale.ROOT);
            definition
                    .put("label", label + (definition.optBoolean("wakeup") ? "（Wake-up）" : ""))
                    .put(
                            "meaning",
                    info != null ? info.getString("meaning") : "Androidが公開するチャンネル。生データは機器が報告した順に表示します。");
            JSONObject measurement = vendor != null && vendor.has("fields") ? vendor : standard;
            if (measurement != null && measurement.has("fields")) {
                JSONArray fields = measurement.getJSONArray("fields");
                var units = new JSONArray();
                for (int i = 0; i < fields.length(); i++) units.put(measurement.opt("unit"));
                definition.put("fields", fields).put("units", units);
            }
        } catch (JSONException e) { throw new IllegalArgumentException(e); }
    }

    @Override
    synchronized void defineSensor(Sensor s, JSONObject definition) {
        String id = definition.optString("sensor");
        describe(definition, catalog);
        var channel = new Channel(definition);
        bySensor.put(s, channel);
        channels.put(id, channel);
        if (s.isDynamicSensor()) {
            if ("main accelerometer data".equalsIgnoreCase(s.getName())) gravity = channel;
            if ("magnetometer data".equalsIgnoreCase(s.getName())) field = channel;
        } else if (!s.isWakeUpSensor()) {
            if (s.getType() == Sensor.TYPE_ROTATION_VECTOR) rotation = channel;
            if (s.getType() == Sensor.TYPE_GAME_ROTATION_VECTOR && !"AOSP".equals(s.getVendor().trim())) relative = channel;
        }
    }

    @Override synchronized void removeSensor(Sensor s) {
        Channel c = bySensor.remove(s);
        if (c == null) return;
        channels.remove(c.definition.optString("sensor"));
        if (c == gravity) gravity = null;
        if (c == field) field = null;
        if (c == rotation) rotation = null;
        if (c == relative) relative = null;
    }

    @Override synchronized void sample(Sensor sensor, long time, Integer accuracy, float[] values) {
        var channel = bySensor.get(sensor);
        if (channel == null) return;
        lastReceived = SystemClock.elapsedRealtime();
        channel.append(time, accuracy, values, lastReceived, ++count);
    }

    @Override synchronized void stop() {
        super.stop();
        bySensor.clear(); channels.clear();
        gravity = field = rotation = relative = null;
        lastReceived = -1;
    }

    synchronized JSONObject status() throws JSONException {
        long now = SystemClock.elapsedRealtime();
        var rows = new JSONArray();
        for (var c : channels.values()) {
            JSONObject row = new JSONObject(c.definition.toString());
            rows.put(row.put("count", c.count).put("values", vector(c.values))
                .put("age_s", c.received < 0 ? JSONObject.NULL : (now - c.received) / 1000.0)
                .put("hz", now - c.received < 2000 ? c.hz : 0));
        }
        return object("events", count, "sensors", rows, "sample_age_s", lastReceived < 0 ? null : (now - lastReceived) / 1000.0);
    }

    synchronized Object latest(String id) {
        Channel c = channels.get(id);
        if (c == null || c.count == 0) return JSONObject.NULL;
        var event = object("schema","aura.sensor.v1","kind","sample","index",c.index,
                "sensor",id,"source",c.definition.optString("source"),"values",vector(c.values),
                "device_time_ns",Long.toString(c.ns),"clock","android_elapsed_realtime","accuracy",c.accuracy,"transport","local",
                "host_unix_ns",Long.toString(c.wallTimeMs*1_000_000L),"host_monotonic_ns",Long.toString(c.received*1_000_000L));
        var nonfinite = new JSONObject();
        try {
            for (int i = 0; i < c.values.length; i++) {
                if (!Float.isFinite(c.values[i]))
                    nonfinite.put(Integer.toString(i), Integer.toHexString(Float.floatToRawIntBits(c.values[i])));
            }
            if (nonfinite.length() > 0) event.put("nonfinite_float32_hex",nonfinite);
        } catch (JSONException error) { throw new IllegalStateException(error); }
        return event;
    }

    synchronized JSONArray series(String id) {
        var result = new JSONArray();
        Channel c = channels.get(id);
        if (c != null && !c.points.isEmpty()) {
            long origin = c.points.getFirst().ns();
            for (var p : c.points) result.put(new JSONArray(java.util.List.of((p.ns() - origin) * 1e-9, vector(p.values()))));
        }
        return result;
    }

    synchronized JSONObject poses() {
        long now = SystemClock.elapsedRealtime();
        JSONObject glasses = null, puck = null;
        if (gravity != null && gravity.fresh(now)) {
            boolean magnetic = field != null && field.fresh(now);
            var matrix = new float[9];
            if (magnetic && SensorManager.getRotationMatrix(matrix, null, gravity.values, field.values))
                glasses = orientation(matrix, true, true, (now - gravity.received) / 1000.0, null);
            else {
                // With gravity alone, roll and pitch are observable. Leave the compass unset.
                float[] g = gravity.values;
                if (Math.hypot(Math.hypot(g[0], g[1]), g[2]) > .1)
                    glasses = pose(0, Math.atan2(g[2], Math.hypot(g[0],g[1])), Math.atan2(-g[0],g[1]),
                            null, (now - gravity.received) / 1000.0, null);
            }
        }
        Channel c = rotation != null && rotation.fresh(now) ? rotation : relative;
        if (c != null && c.fresh(now)) {
            var matrix = new float[9];
            SensorManager.getRotationMatrixFromVector(matrix, c.values);
            Double accuracy = c == rotation && c.values.length > 4 && c.values[4] >= 0 && Float.isFinite(c.values[4])
                    ? Math.toDegrees(c.values[4]) : null;
            puck = orientation(matrix, false, c == rotation, (now - c.received) / 1000.0, accuracy);
        }
        return object("glasses", glasses, "puck", puck);
    }

    // Android's matrix maps device axes into east/north/up. The models use forward/left/up in north/west/up.
    private static JSONObject orientation(float[] m, boolean glasses, boolean magnetic, double age, Double accuracy) {
        int front = glasses ? 2 : 1, up = glasses ? 1 : 2, sign = glasses ? -1 : 1;
        double yaw = Math.atan2(-sign*m[front], sign*m[3+front]);
        double pitch = Math.asin(Math.max(-1, Math.min(1, -sign*m[6+front])));
        double roll = Math.atan2(-m[6], m[6+up]);
        return pose(yaw,pitch,roll,magnetic ? (glasses ? "glasses_raw" : "android_rotation_vector") : null,age,accuracy);
    }

    private static JSONObject pose(double yaw, double pitch, double roll, String north, double age, Double accuracy) {
        if (!Double.isFinite(yaw + pitch + roll)) return null;
        double y = yaw/2, p = pitch/2, r = roll/2;
        double cy=Math.cos(y), sy=Math.sin(y), cp=Math.cos(p), sp=Math.sin(p), cr=Math.cos(r), sr=Math.sin(r);
        var q = new JSONArray(java.util.List.of(cr*cp*cy+sr*sp*sy, sr*cp*cy-cr*sp*sy, cr*sp*cy+sr*cp*sy, cr*cp*sy-sr*sp*cy));
        double heading = (360 - Math.toDegrees(yaw)) % 360;
        return object("quaternion",q,"age_s",age,"yaw_deg",heading,"pitch_deg",-Math.toDegrees(pitch),
                "roll_deg",Math.toDegrees(roll),"magnetic_heading_deg",north != null && Math.abs(Math.toDegrees(pitch)) < 85 ? heading : null,
                "heading_source",north,"heading_accuracy_deg",accuracy);
    }
}
