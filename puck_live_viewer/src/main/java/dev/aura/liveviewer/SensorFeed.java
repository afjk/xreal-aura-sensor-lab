package dev.aura.liveviewer;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.TriggerEvent;
import android.hardware.TriggerEventListener;
import android.os.Handler;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class SensorFeed implements SensorEventListener {
    record Batch(long first, long next, List<String> lines) {}

    private static final int CAPACITY = 32768;
    private final String[] ring = new String[CAPACITY];
    private final SensorManager manager;
    private final Handler handler;
    private final Map<Sensor, String> sensors = new HashMap<>();
    private final Set<Sensor> triggers = new HashSet<>();
    private final Map<String, String> definitions = new HashMap<>();
    private final Map<String, String> stateSnapshot = new LinkedHashMap<>();
    private long next = 1;
    private boolean active;
    private boolean closed;

    SensorFeed(SensorManager manager, Handler handler) {
        this.manager = manager;
        this.handler = handler;
    }

    private final SensorManager.DynamicSensorCallback dynamic = new SensorManager.DynamicSensorCallback() {
        @Override public void onDynamicSensorConnected(Sensor sensor) { subscribe(sensor); }
        @Override public void onDynamicSensorDisconnected(Sensor sensor) {
            manager.unregisterListener(SensorFeed.this, sensor);
            if (triggers.remove(sensor)) manager.cancelTriggerSensor(trigger, sensor);
            var id = sensors.remove(sensor);
            if (id != null) removeDefinition(id);
        }
    };

    private final TriggerEventListener trigger = new TriggerEventListener() {
        @Override public void onTrigger(TriggerEvent event) {
            var sensor = event.sensor;
            var time = event.timestamp;
            var values = event.values.clone();
            handler.post(() -> {
                if (!active || !triggers.contains(sensor)) return;
                sample(sensor, time, null, values);
                manager.requestTriggerSensor(this, sensor);
            });
        }
    };

    void start() {
        if (active) return;
        active = true;
        manager.registerDynamicSensorCallback(dynamic, handler);
        for (Sensor sensor : manager.getSensorList(Sensor.TYPE_ALL)) subscribe(sensor);
        for (Sensor sensor : manager.getDynamicSensorList(Sensor.TYPE_ALL)) subscribe(sensor);
    }

    void stop() {
        if (!active) return;
        active = false;
        manager.unregisterDynamicSensorCallback(dynamic);
        manager.unregisterListener(this);
        for (Sensor sensor : triggers) manager.cancelTriggerSensor(trigger, sensor);
        triggers.clear();
        sensors.clear();
    }

    private void subscribe(Sensor sensor) {
        if (!active || "android.sensor.dynamic_sensor_meta".equals(sensor.getStringType())
                || sensors.containsKey(sensor)) return;
        boolean oneShot = sensor.getReportingMode() == Sensor.REPORTING_MODE_ONE_SHOT;
        String source = sensor.isDynamicSensor() ? "glasses" : "puck";
        String id = source + "/" + sensor.getStringType() + "/" + sensor.getName()
                + (sensor.isWakeUpSensor() ? "/wake" : "");
        String idJson = JSONObject.quote(id);
        boolean registered = false;
        try {
            registered = oneShot ? manager.requestTriggerSensor(trigger, sensor)
                    : manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_FASTEST, 0, handler);
        } catch (RuntimeException error) {
            // Inventory still exposes a channel that Android does not allow this app to register.
        }
        if (registered) {
            sensors.put(sensor, idJson);
            if (oneShot) triggers.add(sensor);
        }
        try {
            define(idJson, new JSONObject().put("kind", "sensor").put("sensor", id).put("source", source)
                    .put("name", sensor.getName()).put("vendor", sensor.getVendor())
                    .put("type", sensor.getStringType()).put("type_id", sensor.getType())
                    .put("dynamic", sensor.isDynamicSensor()).put("wakeup", sensor.isWakeUpSensor())
                    .put("reporting_mode", sensor.getReportingMode()).put("min_delay_us", sensor.getMinDelay())
                    .put("registered", registered).toString());
        } catch (JSONException error) {
            throw new IllegalStateException(error);
        }
    }

    @Override public void onSensorChanged(SensorEvent event) {
        sample(event.sensor, event.timestamp, event.accuracy, event.values);
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    private void sample(Sensor sensor, long timestamp, Integer accuracy, float[] values) {
        String id = sensors.get(sensor);
        if (id == null) return;
        var line = new StringBuilder(240).append("{\"kind\":\"sample\",\"sensor\":").append(id)
                .append(",\"source\":\"").append(sensor.isDynamicSensor() ? "glasses" : "puck")
                .append("\",\"device_time_ns\":\"").append(timestamp)
                .append("\",\"clock\":\"android_elapsed_realtime\",\"accuracy\":")
                .append(accuracy).append(",\"values\":[");
        StringBuilder special = null;
        for (int index = 0; index < values.length; index++) {
            if (index > 0) line.append(',');
            float value = values[index];
            if (Float.isFinite(value)) line.append(value);
            else {
                line.append("null");
                if (special == null) special = new StringBuilder();
                else special.append(',');
                special.append('"').append(index).append("\":\"")
                        .append(Integer.toHexString(Float.floatToRawIntBits(value))).append('"');
            }
        }
        line.append(']');
        if (special != null) line.append(",\"nonfinite_float32_hex\":{").append(special).append('}');
        append(line.append('}').toString());
    }

    private synchronized void append(String line) {
        if (closed) return;
        long number = next++;
        ring[(int) (number % CAPACITY)] = "{\"transport_seq\":" + number + "," + line.substring(1);
        notifyAll();
    }

    synchronized void event(JSONObject event) {
        String kind = event.optString("kind");
        String line = event.toString();
        stateSnapshot.remove(kind);
        stateSnapshot.put(kind, line);
        append(line);
    }

    private synchronized void define(String idJson, String definition) {
        definitions.put(idJson, definition);
        append(definition);
    }

    private synchronized void removeDefinition(String idJson) {
        definitions.remove(idJson);
        append("{\"kind\":\"sensor_removed\",\"sensor\":" + idJson + "}");
    }

    record Snapshot(long last, List<String> definitions) {}

    synchronized Snapshot snapshot() {
        var latest = new ArrayList<>(definitions.values());
        latest.addAll(stateSnapshot.values());
        return new Snapshot(next - 1, latest);
    }

    synchronized Batch await(long after) throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + 1000;
        while (!closed && next <= after + 1) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) break;
            wait(remaining);
        }
        if (closed) return null;
        long first = Math.max(1, next - CAPACITY);
        long from = Math.max(first, after + 1);
        long end = Math.min(next, from + 512);
        var lines = new ArrayList<String>((int) Math.max(0, end - from));
        for (long number = from; number < end; number++) lines.add(ring[(int) (number % CAPACITY)]);
        return new Batch(first, end, lines);
    }

    synchronized void close() {
        closed = true;
        notifyAll();
    }
}
