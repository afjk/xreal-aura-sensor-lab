package dev.aura.liveviewer;

import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.SystemClock;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class SensorFeed extends AndroidSensors {
    record Batch(long first, long next, List<String> lines) {}

    private static final int CAPACITY = 32768;
    private final String[] ring = new String[CAPACITY];

    private record Id(String plain, String quoted) {}

    private final Map<Sensor, Id> sensors = new HashMap<>();
    private final Map<String, String> definitions = new HashMap<>();
    private final Map<String, String> stateSnapshot = new LinkedHashMap<>();
    private long next = 1;
    private boolean closed;
    volatile DatasetRecorder recorder;

    SensorFeed(SensorManager manager, Handler handler) {
        super(manager, handler, SensorManager.SENSOR_DELAY_FASTEST);
    }

    @Override void defineSensor(Sensor sensor, JSONObject definition) {
        String id = JSONObject.quote(definition.optString("sensor"));
        sensors.put(sensor, new Id(definition.optString("sensor"), id));
        define(id, definition.toString());
    }

    @Override void removeSensor(Sensor sensor) {
        var id = sensors.remove(sensor);
        if (id != null) removeDefinition(id.quoted());
    }

    @Override void stop() {
        super.stop();
        sensors.clear();
    }

    @Override void sample(Sensor sensor, long timestamp, Integer accuracy, float[] values) {
        Id id = sensors.get(sensor);
        if (id == null) return;
        var line =
                new StringBuilder(240)
                        .append("{\"kind\":\"sample\",\"sensor\":")
                        .append(id.quoted())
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
        append(line.append('}').toString(), id.plain());
    }

    private void append(String line) {
        append(line, null);
    }

    private synchronized void append(String line, String sensorId) {
        if (closed) return;
        var capture = recorder;
        if (capture != null) {
            var active = capture.run;
            if (active != null) active.sensor(line, sensorId);
        }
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
