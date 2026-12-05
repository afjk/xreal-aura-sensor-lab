package dev.aura.liveviewer;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.TriggerEvent;
import android.hardware.TriggerEventListener;
import android.os.Handler;
import java.util.HashSet;
import java.util.Set;
import org.json.JSONException;
import org.json.JSONObject;

/** Android inventory and subscriptions shared by the USB stream and the on-device dashboard. */
abstract class AndroidSensors implements SensorEventListener {
    private final SensorManager manager;
    private final Handler handler;
    private final int period;
    private final Set<Sensor> inventory = new HashSet<>(), triggers = new HashSet<>();
    private boolean active;

    AndroidSensors(SensorManager manager, Handler handler, int period) {
        this.manager = manager;
        this.handler = handler;
        this.period = period;
    }

    abstract void defineSensor(Sensor sensor, JSONObject definition);
    abstract void removeSensor(Sensor sensor);
    abstract void sample(Sensor sensor, long time, Integer accuracy, float[] values);

    private final SensorManager.DynamicSensorCallback dynamic = new SensorManager.DynamicSensorCallback() {
        @Override public void onDynamicSensorConnected(Sensor s) { subscribe(s); }
        @Override public void onDynamicSensorDisconnected(Sensor s) {
            if (!inventory.remove(s)) return;
            manager.unregisterListener(AndroidSensors.this, s);
            if (triggers.remove(s)) manager.cancelTriggerSensor(trigger, s);
            removeSensor(s);
        }
    };
    private final TriggerEventListener trigger = new TriggerEventListener() {
        @Override public void onTrigger(TriggerEvent event) {
            var sensor = event.sensor;
            long time = event.timestamp;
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
        for (Sensor s : manager.getSensorList(Sensor.TYPE_ALL)) subscribe(s);
        for (Sensor s : manager.getDynamicSensorList(Sensor.TYPE_ALL)) subscribe(s);
    }

    void stop() {
        if (!active) return;
        active = false;
        manager.unregisterDynamicSensorCallback(dynamic);
        manager.unregisterListener(this);
        for (Sensor s : triggers) manager.cancelTriggerSensor(trigger, s);
        triggers.clear();
        inventory.clear();
    }

    private void subscribe(Sensor s) {
        if (!active || "android.sensor.dynamic_sensor_meta".equals(s.getStringType()) || !inventory.add(s)) return;
        boolean oneShot = s.getReportingMode() == Sensor.REPORTING_MODE_ONE_SHOT;
        boolean registered = false;
        try {
            registered = oneShot ? manager.requestTriggerSensor(trigger, s) : manager.registerListener(this, s, period, 0, handler);
            if (oneShot && registered) triggers.add(s);
        } catch (RuntimeException ignored) {
            // Keep inaccessible channels in the inventory so the UI can show their status.
        }
        String source = s.isDynamicSensor() ? "glasses" : "puck";
        String id = source + "/" + s.getStringType() + "/" + s.getName() + (s.isWakeUpSensor() ? "/wake" : "");
        try {
            defineSensor(s, new JSONObject().put("kind", "sensor").put("sensor", id).put("source", source)
                    .put("name", s.getName()).put("vendor", s.getVendor()).put("type", s.getStringType())
                    .put("type_id", s.getType()).put("dynamic", s.isDynamicSensor()).put("wakeup", s.isWakeUpSensor())
                    .put("reporting_mode", s.getReportingMode()).put("min_delay_us", s.getMinDelay()).put("registered", registered));
        } catch (JSONException error) { throw new IllegalStateException(error); }
    }

    @Override public void onSensorChanged(SensorEvent e) { if (active) sample(e.sensor, e.timestamp, e.accuracy, e.values); }
    @Override public void onAccuracyChanged(Sensor s, int accuracy) {}
}
