package dev.aura.liveviewer;

import android.view.KeyEvent;
import java.util.Set;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import static dev.aura.liveviewer.DashboardSensors.object;

/** Snapshots in the same shape as the desktop /api/telemetry response. */
final class DashboardTelemetry {
    private final Map<String, JSONObject> events = new HashMap<>(), seenHands = new HashMap<>();
    private final LinkedHashSet<String> keys = new LinkedHashSet<>(), pressed = new LinkedHashSet<>();
    private final ArrayDeque<JSONObject> buttons = new ArrayDeque<>();
    private static final Set<String> BUTTON_DEVICES = Set.of(PuckTouchpad.NAME,"gpio-keys","pmic_resin","pmic_pwrkey","gf-keys");
    private boolean active;
    private long sequence;

    private static String nowNs() { return Long.toString(System.currentTimeMillis()*1_000_000L); }

    synchronized void event(JSONObject value) {
        String kind = value.optString("kind");
        try { value.put("host_unix_ns", nowNs()).put("index", ++sequence); }
        catch (JSONException e) { throw new IllegalArgumentException(e); }
        events.put(kind, value);
        if ("hand_frame".equals(kind)) {
            for (String side : List.of("left","right")) {
                var hand = value.optJSONObject(side);
                if (hand != null && "tracking".equals(hand.optString("state")) && hand.optJSONObject("joints") != null)
                    seenHands.put(side, object("host_unix_ns",value.opt("host_unix_ns"),"joints",hand.optJSONObject("joints").length()));
            }
        }
    }

    synchronized void setActive(boolean value) {
        active = value;
        if (!value) {
            events.clear(); pressed.clear(); buttons.clear(); seenHands.clear();
        }
    }

    synchronized void key(KeyEvent e) {
        if (!active || e.getRepeatCount() != 0 || e.getAction() == KeyEvent.ACTION_MULTIPLE) return;
        var device = e.getDevice();
        if (device == null || device.isVirtual() || !BUTTON_DEVICES.contains(device.getName())) return;
        String code = switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_VOLUME_UP -> "KEY_VOLUMEUP";
            case KeyEvent.KEYCODE_VOLUME_DOWN -> "KEY_VOLUMEDOWN";
            case KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> "KEY_OK";
            default -> KeyEvent.keyCodeToString(e.getKeyCode()).replace("KEYCODE_", "KEY_");
        };
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        keys.add(code);
        if (down) pressed.add(code); else pressed.remove(code);
        if (buttons.size() == 16) buttons.removeFirst();
        buttons.addLast(object("code",code,"value",down ? 1 : 0,"host_unix_ns",nowNs()));
    }

    synchronized JSONObject snapshot(JSONObject poses, JSONObject touch) {
        var devices = new JSONArray();
        if (!touch.isNull("device"))
            devices.put(object("device",PuckTouchpad.NAME,"axes",touch.opt("axes"),"buttons",new JSONArray()));
        devices.put(object("device","Puck buttons","buttons",new JSONArray(keys)));
        return object("pose",poses, "head",object("status",events.get("head_status"),"frame",events.get("head_pose")),
                "hands",object("status",events.get("hand_status"),"frame",events.get("hand_frame"),"last_seen",new JSONObject(seenHands)),
                "gps",object("fix",events.get("gps_fix"),"status",events.get("gps_status"),"satellites",events.get("gps_satellites")),
                "inputs",object("active",active,"inventory",object("devices",devices),
                        "touch",touch,"pressed",new JSONArray(pressed),"buttons",new JSONArray(buttons)));
    }
}
