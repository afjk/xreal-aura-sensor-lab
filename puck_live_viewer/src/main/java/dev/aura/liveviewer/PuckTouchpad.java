package dev.aura.liveviewer;

import android.content.Context;
import android.hardware.input.InputManager;
import android.os.Build;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.webkit.WebView;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import static dev.aura.liveviewer.DashboardSensors.object;

/** Capture the physical pad only while measuring. Ordinary window clicks stay with WebView. */
final class PuckTouchpad extends WebView implements InputManager.InputDeviceListener {
    static final String NAME = "IQS9150";
    private final InputManager manager;
    private boolean running, wanted, captured;
    private int deviceId = -1;
    private JSONObject axes;
    private boolean absoluteAxes, pressure;
    private JSONArray contacts = new JSONArray(), lastContacts = new JSONArray();
    private long touches;

    PuckTouchpad(Context context) {
        super(context);
        manager = context.getSystemService(InputManager.class);
        setFocusableInTouchMode(true);
        setOnCapturedPointerListener((view, event) -> accept(event));
    }

    void setRunning(boolean value) {
        running = value;
        if (value) {
            manager.registerInputDeviceListener(this, null);
            refreshDevice();
        } else {
            manager.unregisterInputDeviceListener(this);
            clearContacts();
        }
        syncCapture();
    }

    synchronized void measure(boolean value) {
        if (wanted != value) clearContacts();
        wanted = value;
        syncCapture();
    }

    private synchronized void clearContacts() {
        contacts = new JSONArray();
        lastContacts = new JSONArray();
        touches = 0;
    }

    private void syncCapture() {
        if (running && wanted && deviceId >= 0 && hasWindowFocus()) {
            if (hasPointerCapture()) return;
            requestFocus();
            if (Build.VERSION.SDK_INT >= 37) requestPointerCapture(POINTER_CAPTURE_MODE_ABSOLUTE);
            else requestPointerCapture();
        } else if (hasPointerCapture()) {
            releasePointerCapture();
        }
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) clearContacts();
        syncCapture();
    }

    @Override public synchronized void onPointerCaptureChange(boolean value) {
        super.onPointerCaptureChange(value);
        captured = value;
        if (!value) clearContacts();
        refreshDevice();
        if (value && (!wanted || !running)) releasePointerCapture();
    }

    @Override public void onInputDeviceAdded(int id) { devicesChanged(); }
    @Override public void onInputDeviceRemoved(int id) { devicesChanged(); }
    @Override public void onInputDeviceChanged(int id) { devicesChanged(); }

    private void devicesChanged() {
        int previous = deviceId;
        refreshDevice();
        if (previous != deviceId) syncCapture();
    }

    private synchronized void refreshDevice() {
        InputDevice pad = null;
        for (int id : manager.getInputDeviceIds()) {
            InputDevice d = manager.getInputDevice(id);
            if (d != null && !d.isVirtual() && NAME.equals(d.getName()) && d.supportsSource(InputDevice.SOURCE_TOUCHPAD)) {
                pad = d;
                break;
            }
        }
        int id = pad == null ? -1 : pad.getId();
        if (deviceId != id) clearContacts();
        deviceId = id;
        axes = null;
        absoluteAxes = pressure = false;
        if (pad == null) return;
        var x = pad.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_TOUCHPAD);
        var y = pad.getMotionRange(MotionEvent.AXIS_Y, InputDevice.SOURCE_TOUCHPAD);
        absoluteAxes = x != null && y != null;
        pressure = pad.getMotionRange(MotionEvent.AXIS_PRESSURE, InputDevice.SOURCE_TOUCHPAD) != null;
        if (!absoluteAxes) {
            // In cursor mode this Puck exposes pad extents on GENERIC_1/2; X/Y describe its screen.
            x = pad.getMotionRange(MotionEvent.AXIS_GENERIC_1);
            y = pad.getMotionRange(MotionEvent.AXIS_GENERIC_2);
        }
        if (x != null && y != null && x.getMax() > x.getMin() && y.getMax() > y.getMin())
            axes = object("x",new JSONArray(List.of(x.getMin(),x.getMax())),"y",new JSONArray(List.of(y.getMin(),y.getMax())));
    }

    synchronized boolean accept(MotionEvent e) {
        if (!running || !wanted || !captured || deviceId < 0 || e.getDeviceId() != deviceId
                || e.getSource() != InputDevice.SOURCE_TOUCHPAD) return false;
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP) {
            contacts = new JSONArray();
            return true;
        }
        if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_MOVE
                && action != MotionEvent.ACTION_POINTER_DOWN && action != MotionEvent.ACTION_POINTER_UP) return false;
        var points = new JSONArray();
        for (int i = 0; i < e.getPointerCount(); i++) {
            if (action == MotionEvent.ACTION_POINTER_UP && i == e.getActionIndex()) continue;
            if (e.getToolType(i) != MotionEvent.TOOL_TYPE_FINGER) continue;
            var point = object("slot",e.getPointerId(i),"x",Math.round(e.getX(i)),"y",Math.round(e.getY(i)));
            if (pressure) {
                try { point.put("pressure",e.getPressure(i)); }
                catch (org.json.JSONException invalid) { /* omit unavailable pressure */ }
            }
            points.put(point);
        }
        if (points.length() > 0) {
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) touches++;
            lastContacts = points;
        }
        contacts = points;
        return true;
    }

    synchronized JSONObject snapshot() {
        String state = deviceId < 0 ? "missing" : !wanted ? "idle" : !captured ? "waiting"
                : absoluteAxes ? "capturing" : "unavailable";
        return object("device",deviceId >= 0 ? NAME : null,"axes",axes,"state",state,"requested",wanted,
                "contacts",contacts,"last_contacts",lastContacts,"contact_starts",touches);
    }
}
