package dev.aura.liveviewer;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.xr.arcore.ArDevice;
import androidx.xr.arcore.Hand;
import androidx.xr.arcore.TrackingState;
import androidx.xr.runtime.Config;
import androidx.xr.runtime.DeviceTrackingMode;
import androidx.xr.runtime.HandTrackingMode;
import androidx.xr.runtime.Session;
import androidx.xr.runtime.SessionConfigureSuccess;
import androidx.xr.runtime.SessionCreateSuccess;
import androidx.xr.runtime.math.Pose;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.UUID;
import java.util.function.Consumer;

final class XrFeed {
    private final Activity activity;
    private final Consumer<JSONObject> output;
    private final boolean useHead;
    private final boolean useHands;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String sessionId;
    private Session session;
    private Hand left;
    private Hand right;
    private ArDevice head;
    private Hand.State lastLeft;
    private Hand.State lastRight;
    private String lastLeftState;
    private String lastRightState;
    private String lastHeadState;
    private boolean running;
    private boolean focused;
    boolean sampleHandJoints = true;
    private final Runnable poll = this::sample;

    XrFeed(Activity activity, Consumer<JSONObject> output, boolean useHead, boolean useHands) {
        this.activity = activity;
        this.output = output;
        this.useHead = useHead;
        this.useHands = useHands;
    }

    @SuppressWarnings("deprecation")
    void start(boolean headPermitted, boolean handsPermitted) {
        boolean configureHead = useHead && headPermitted;
        boolean configureHands = useHands && handsPermitted;
        if (running && (!configureHead || head != null) && (!configureHands || left != null)) return;
        if (useHead && !headPermitted) status("head", "permission_required");
        if (useHands && !handsPermitted) status("hand", "permission_required");
        if (!configureHead && !configureHands) return;
        try {
            if (session == null) {
                var created = Session.create(activity);
                if (!(created instanceof SessionCreateSuccess success))
                    throw new IllegalStateException(created.getClass().getSimpleName());
                session = success.getSession();
                sessionId = UUID.randomUUID().toString();
            }
            if (configureHead && head == null) {
                var config = new Config.Builder(session.getConfig()).setDeviceTracking(DeviceTrackingMode.SPATIAL).build();
                if (session.configure(config) instanceof SessionConfigureSuccess) head = ArDevice.getInstance(session);
                else status("head", "unavailable");
            }
            if (configureHands && left == null) {
                var config = new Config.Builder(session.getConfig()).setHandTracking(HandTrackingMode.BOTH).build();
                if (session.configure(config) instanceof SessionConfigureSuccess) {
                    left = Hand.left(session);
                    right = Hand.right(session);
                } else status("hand", "unavailable");
            }
            running = head != null || left != null;
            if (running) focusChanged(activity.hasWindowFocus());
        } catch (RuntimeException error) {
            if (configureHead) status("head", "unavailable");
            if (configureHands) status("hand", "unavailable");
            Log.w(ViewerActivity.TAG, "Could not start XR tracking", error);
        }
    }

    void focusChanged(boolean focused) {
        if (!running) return;
        this.focused = focused;
        handler.removeCallbacks(poll);
        setActiveStatus(focused ? "ready" : "background");
        if (focused) {
            lastHeadState = null;
            lastLeftState = null;
            lastRightState = null;
            handler.post(poll);
        }
    }

    void stop() {
        if (!running) return;
        running = false;
        handler.removeCallbacks(poll);
        setActiveStatus("paused");
    }

    private void setActiveStatus(String value) {
        if (head != null) status("head", value);
        if (left != null) status("hand", value);
    }

    private void sample() {
        if (!running || !focused) return;
        try {
            String timestamp = Long.toString(SystemClock.elapsedRealtimeNanos());
            Object headPose = head == null ? JSONObject.NULL : sampleHead(timestamp);
            if (sampleHandJoints && left != null) sampleHands(timestamp, headPose);
            handler.postDelayed(poll, 33);
        } catch (RuntimeException | JSONException error) {
            running = false;
            setActiveStatus("unavailable");
            Log.w(ViewerActivity.TAG, "XR data", error);
        }
    }

    private Object sampleHead(String timestamp) throws JSONException {
        var state = head.getState().getValue();
        String tracking = tracking(state.getTrackingState());
        Object value = "tracking".equals(tracking) ? pose(state.getDevicePose()) : JSONObject.NULL;
        if ("tracking".equals(tracking) && value == JSONObject.NULL) tracking = "invalid";
        if (value != JSONObject.NULL || !tracking.equals(lastHeadState)) {
            output.accept(
                    frame("head_pose", timestamp)
                            .put("state", tracking)
                            .put("pose", value)
                            .put("pose_read_ns", timestamp)
                            .put("pose_target_ns", JSONObject.NULL));
            lastHeadState = tracking;
        }
        return value;
    }

    private void sampleHands(String timestamp, Object headPose) throws JSONException {
        var l = left.getState().getValue();
        var r = right.getState().getValue();
        String ls = tracking(l.getTrackingState()), rs = tracking(r.getTrackingState());
        if (!ls.equals(lastLeftState) || !rs.equals(lastRightState)
                || ("tracking".equals(ls) && l != lastLeft) || ("tracking".equals(rs) && r != lastRight)) {
            output.accept(frame("hand_frame", timestamp).put("head_pose", headPose)
                    .put("left", joints(l, ls)).put("right", joints(r, rs)));
            lastLeft = l;
            lastRight = r;
            lastLeftState = ls;
            lastRightState = rs;
        }
    }

    private JSONObject frame(String kind, String timestamp) throws JSONException {
        return event(kind).put("session_id", sessionId).put("device_time_ns", timestamp)
                .put("space", "android_xr_local").put("position_unit", "m").put("rotation_order", "xyzw");
    }

    private static String tracking(TrackingState state) {
        if (state.equals(TrackingState.TRACKING)) return "tracking";
        if (state.equals(TrackingState.STOPPED)) return "stopped";
        return "paused";
    }

    private static JSONObject joints(Hand.State state, String tracking) throws JSONException {
        var joints = new JSONObject();
        if ("tracking".equals(tracking)) {
            for (var entry : state.getHandJoints().entrySet()) {
                var value = pose(entry.getValue());
                if (value != JSONObject.NULL) joints.put(entry.getKey().name(), value);
            }
        }
        return new JSONObject().put("state", tracking).put("joints", joints);
    }

    private static Object pose(Pose value) throws JSONException {
        var p = value.getTranslation();
        var q = value.getRotation();
        if (!Float.isFinite(p.getX()) || !Float.isFinite(p.getY()) || !Float.isFinite(p.getZ())
                || !Float.isFinite(q.getX()) || !Float.isFinite(q.getY()) || !Float.isFinite(q.getZ())
                || !Float.isFinite(q.getW())) return JSONObject.NULL;
        return new JSONObject().put("position", new JSONArray().put(p.getX()).put(p.getY()).put(p.getZ()))
                .put("rotation", new JSONArray().put(q.getX()).put(q.getY()).put(q.getZ()).put(q.getW()));
    }

    private static JSONObject event(String kind) throws JSONException {
        return new JSONObject().put("kind", kind).put("source", "glasses").put("clock", "android_elapsed_realtime");
    }

    private void status(String stream, String value) {
        try {
            output.accept(event(stream + "_status").put("state", value)
                    .put("device_time_ns", Long.toString(SystemClock.elapsedRealtimeNanos())));
        } catch (JSONException error) {
            Log.w(ViewerActivity.TAG, "XR status", error);
        }
    }
}
