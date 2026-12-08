package dev.aura.liveviewer;

import android.Manifest;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraManager;
import android.location.LocationManager;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.ComponentActivity;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;

public final class ViewerActivity extends ComponentActivity {
    static final String TAG = "AuraLiveViewer";
    private static final int DEVICE_PORT = 18766;
    private static final int CAMERA_REQUEST = 1;

    private TextView status;
    private String key;
    private HandlerThread captureThread;
    private Handler captureHandler;
    private FrameServer server;
    private DatasetRecorder recorder;
    private CameraFeed rgb;
    private CameraFeed depth;
    private SensorFeed sensors;
    private GpsFeed gps;
    private XrFeed xr;
    private HandlerThread sensorThread;
    private Handler sensorHandler;
    private boolean camerasEnabled;
    private boolean capturing;
    private boolean batteryListening;
    private final BroadcastReceiver battery = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent data) {
            int level = data.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = data.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            int state = data.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
            int voltage = data.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1);
            int temperature = data.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
            try {
                sensors.event(new JSONObject().put("kind", "battery_status").put("source", "puck")
                        .put("level", level).put("scale", scale)
                        .put("percent", level >= 0 && scale > 0 ? 100.0 * level / scale : JSONObject.NULL)
                        .put("status", state).put("plugged", data.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0))
                        .put("voltage_mv", voltage >= 0 ? voltage : JSONObject.NULL)
                        .put("temperature_c", temperature != Integer.MIN_VALUE ? temperature / 10.0 : JSONObject.NULL));
            } catch (JSONException error) {
                Log.w(TAG, "Battery status", error);
            }
        }
    };
    private final Runnable reopenDepth = () -> {
        if (capturing) depth.start();
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        windowContent();
        key = getIntent().getStringExtra("key");
        if (key == null || !key.matches("[0-9a-f]{32}")) {
            startActivity(new Intent(this, StandaloneActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            finish();
            return;
        }

        captureThread = new HandlerThread("AURA capture");
        captureThread.start();
        captureHandler = new Handler(captureThread.getLooper());
        camerasEnabled = getIntent().getBooleanExtra("cameras", true);
        if (getIntent().getBooleanExtra("sensors", false)) {
            sensorThread = new HandlerThread("AURA sensors");
            sensorThread.start();
            sensorHandler = new Handler(sensorThread.getLooper());
            sensors = new SensorFeed(getSystemService(SensorManager.class), sensorHandler);
            if (getIntent().getBooleanExtra("gps", false)) {
                gps = new GpsFeed(getSystemService(LocationManager.class), sensorHandler, sensors::event);
            }
            boolean hands = getIntent().getBooleanExtra("hands", false);
            boolean head = getIntent().getBooleanExtra("head_pose", false);
            if (hands || head) xr = new XrFeed(this, sensors::event, head, hands);
        }
        CameraManager cameras = getSystemService(CameraManager.class);
        rgb = new CameraFeed(cameras, captureHandler, "0", ImageFormat.YUV_420_888, 1920, 1080);
        depth = new CameraFeed(cameras, captureHandler, "11", ImageFormat.DEPTH16, 160, 160);
        recorder = new DatasetRecorder(this, this::datasetChanged);
        recorder.drainFrames =
                done ->
                        captureHandler.postDelayed(
                                () -> {
                                    rgb.drainRecording();
                                    depth.drainRecording();
                                    done.run();
                                },
                                110);
        if (sensors != null) sensors.recorder = recorder;
        try (var html = getAssets().open("viewer.html")) {
            server = new FrameServer(DEVICE_PORT, key, html.readAllBytes(), rgb, depth, sensors,
                            this::restartDepth,
                            () -> runOnUiThread(this::finish),
                            recorder);
        } catch (IOException error) {
            Log.e(TAG, "Could not start USB viewer", error);
            status.setText("Could not start the USB viewer.");
        }
    }

    private void datasetChanged() {
        var run = recorder.run;
        if (xr != null) xr.sampleHandJoints = run == null || run.preview;
        if (run != null) recorder.seed(sensors);
        captureHandler.post(
                () -> {
                    rgb.recording(run);
                    depth.recording(run);
                });
    }

    private void windowContent() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        var layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        status = new TextView(this);
        status.setGravity(Gravity.CENTER);
        status.setTextSize(20);
        status.setText("AURA Live Viewer\nUse the browser on your Mac.");
        var stop = new Button(this);
        stop.setText("Stop streaming");
        stop.setOnClickListener(button -> finish());
        layout.addView(status);
        layout.addView(stop);
        setContentView(layout);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (server == null) return;
        if (sensorHandler != null) {
            boolean locationPermitted = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
            sensorHandler.post(() -> {
                sensors.start();
                if (gps != null) gps.start(locationPermitted);
            });
            if (!batteryListening) {
                registerReceiver(battery, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                batteryListening = true;
            }
            reportInputState();
            if (xr != null) xr.start(checkSelfPermission("android.permission.HEAD_TRACKING")
                    == PackageManager.PERMISSION_GRANTED, checkSelfPermission("android.permission.HAND_TRACKING")
                    == PackageManager.PERMISSION_GRANTED);
        }
        if (!camerasEnabled) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCameras();
        } else {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_REQUEST);
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request != CAMERA_REQUEST) return;
        if (grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) {
            startCameras();
        } else {
            status.setText("Camera permission is required.");
        }
    }

    private void startCameras() {
        if (server == null) return;
        captureHandler.post(() -> {
            capturing = true;
            rgb.start();
            depth.start();
        });
    }

    private void restartDepth() {
        captureHandler.post(() -> {
            if (!capturing) return;
            captureHandler.removeCallbacks(reopenDepth);
            depth.stop();
            captureHandler.postDelayed(reopenDepth, 300);
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (recorder != null) recorder.stop(null, "USB viewer paused");
        if (captureHandler != null) captureHandler.post(this::stopCameras);
        if (xr != null) xr.stop();
        if (sensorHandler != null) {
            emitInputState(false);
            sensorHandler.post(this::stopSensors);
        }
        if (batteryListening) {
            unregisterReceiver(battery);
            batteryListening = false;
        }
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (xr != null) xr.focusChanged(focused);
        if (focused && sensorHandler != null) reportInputState();
    }

    private void reportInputState() {
        emitInputState(!getSystemService(KeyguardManager.class).isKeyguardLocked());
    }

    private void emitInputState(boolean active) {
        try {
            sensors.event(new JSONObject().put("kind", "input_gate").put("source", "puck").put("active", active));
        } catch (JSONException error) {
            Log.w(TAG, "Input monitor state", error);
        }
    }

    private void stopCameras() {
        capturing = false;
        captureHandler.removeCallbacks(reopenDepth);
        rgb.stop();
        depth.stop();
    }

    private void stopSensors() {
        if (gps != null) gps.stop();
        sensors.stop();
    }

    @Override
    protected void onDestroy() {
        if (server != null) server.close();
        if (captureHandler != null) captureHandler.post(() -> {
            stopCameras();
            captureThread.quitSafely();
        });
        if (sensorHandler != null) sensorHandler.post(() -> {
            stopSensors();
            sensors.close();
            sensorThread.quitSafely();
        });
        super.onDestroy();
    }
}
