package dev.aura.liveviewer;

import static dev.aura.liveviewer.DashboardSensors.object;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraManager;
import android.location.LocationManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class StandaloneActivity extends ComponentActivity {
    private static final String HOST = "dashboard.aura.invalid", HEAD = "android.permission.HEAD_TRACKING", HAND = "android.permission.HAND_TRACKING";
    private static final Set<String> PAGES =
            Set.of(
                    "home",
                    "sensors",
                    "pose",
                    "head",
                    "hands",
                    "gps",
                    "input",
                    "cameras",
                    "recording");
    private static final Set<String> ASSETS =
            Set.of(
                    "/",
                    "/attitude.js",
                    "/gps.js",
                    "/recording.js",
                    "/leaflet/leaflet.js",
                    "/leaflet/leaflet.css");
    private final String key = UUID.randomUUID().toString().replace("-","");
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread ioThread = new HandlerThread("Dashboard sensors"), cameraThread = new HandlerThread("Dashboard cameras");
    private final DashboardTelemetry telemetry = new DashboardTelemetry();
    private Handler io, cameraHandler;
    private DashboardSensors sensors;
    private XrFeed xr;
    private GpsFeed gps;
    private CameraFeed rgb, depth;
    private DatasetRecorder recorder;
    private SensorFeed recordingSensors;
    private boolean rawStarted;
    private PuckTouchpad web;
    private final OnBackPressedCallback stopMeasuring = new OnBackPressedCallback(false) {
        @Override public void handleOnBackPressed() { measurePad(false); }
    };
    private volatile JSONObject battery;
    private String page = "home";
    private long pageSequence;
    private volatile boolean resumed;
    private boolean capturing;
    private final Runnable reopenDepth = () -> depth.start();
    private final BroadcastReceiver power = new BroadcastReceiver() {
        @Override public void onReceive(Context ctx, Intent data) {
            int level = data.getIntExtra(BatteryManager.EXTRA_LEVEL,-1), scale = data.getIntExtra(BatteryManager.EXTRA_SCALE,0);
            int temp = data.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,Integer.MIN_VALUE);
            battery = object("percent",level >= 0 && scale > 0 ? level*100.0/scale : null,
                    "status",data.getIntExtra(BatteryManager.EXTRA_STATUS,0),"temperature_c",temp == Integer.MIN_VALUE ? null : temp/10.0,
                    "voltage_mv",data.getIntExtra(BatteryManager.EXTRA_VOLTAGE,0));
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        ioThread.start(); cameraThread.start();
        io = new Handler(ioThread.getLooper()); cameraHandler = new Handler(cameraThread.getLooper());
        try (var stream = getAssets().open("sensor_catalog.json")) {
            sensors = new DashboardSensors(getSystemService(SensorManager.class),io,
                    new JSONObject(new String(stream.readAllBytes(),StandardCharsets.UTF_8)));
        } catch (IOException | JSONException e) { throw new IllegalStateException(e); }
        recorder = new DatasetRecorder(this, this::datasetChanged);
        recorder.drainFrames =
                done ->
                        cameraHandler.postDelayed(
                                () -> {
                                    rgb.drainRecording();
                                    depth.drainRecording();
                                    done.run();
                                },
                                110);
        recordingSensors = new SensorFeed(getSystemService(SensorManager.class), io);
        recordingSensors.recorder = recorder;
        xr = new XrFeed(this, this::xrEvent, true, true);
        gps = new GpsFeed(getSystemService(LocationManager.class), main, this::xrEvent);
        var manager = getSystemService(CameraManager.class);
        rgb = new CameraFeed(manager,cameraHandler,"0",ImageFormat.YUV_420_888,1920,1080);
        depth = new CameraFeed(manager,cameraHandler,"11",ImageFormat.DEPTH16,160,160);
        if (state != null && PAGES.contains(state.getString("page","home"))) page = state.getString("page");
        web = new PuckTouchpad(this);
        getOnBackPressedDispatcher().addCallback(this,stopMeasuring);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setAllowFileAccess(false); web.getSettings().setAllowContentAccess(false);
        web.getSettings().setUserAgentString(web.getSettings().getUserAgentString()
                + " AURASensorLab (+https://github.com/afjk/xreal-aura-sensor-lab)");
        web.setBackgroundColor(0xff121714);
        web.setWebViewClient(new DashboardClient());
        setContentView(web);
        web.loadUrl("https://" + HOST + "/#" + key + "/" + page);
    }

    private boolean has(String p) { return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }

    private void xrEvent(JSONObject event) {
        telemetry.event(event);
        recorder.event(event);
    }

    private void datasetChanged() {
        if (isDestroyed()) return;
        var run = recorder.run;
        xr.sampleHandJoints = run == null || run.preview;
        cameraHandler.post(
                () -> {
                    rgb.recording(run);
                    depth.recording(run);
                });
        io.post(
                () -> {
                    if (run != null) {
                        if (!run.preview) sensors.stop();
                        if (run.settings.optBoolean("imu", true) && !rawStarted) {
                            rawStarted = true;
                            recordingSensors.start();
                        }
                    } else {
                        if (rawStarted) {
                            recordingSensors.stop();
                            rawStarted = false;
                        }
                        if (resumed) sensors.start();
                    }
                });
        if (!isDestroyed()) syncStreams();
    }

    private void syncStreams() {
        boolean home = page.equals("home");
        var capture = recorder.run;
        boolean track = capture != null && capture.settings.optBoolean("head", true);
        boolean location = capture != null && capture.settings.optBoolean("gps", true);
        if (resumed && (track || home || page.equals("head") || page.equals("hands")))
            xr.start(has(HEAD), has(HAND));
        else xr.stop();
        if (resumed && (location || home || page.equals("gps") || page.equals("pose")))
            gps.start(has(Manifest.permission.ACCESS_FINE_LOCATION));
        else gps.stop();
        boolean wantCamera =
                resumed
                        && has(Manifest.permission.CAMERA)
                        && (capture != null && !capture.streams.isEmpty()
                                || home
                                || page.equals("cameras"));
        if (capturing == wantCamera) return;
        capturing = wantCamera;
        cameraHandler.post(() -> {
            cameraHandler.removeCallbacks(reopenDepth);
            if (wantCamera) { rgb.start(); depth.start(); }
            else { rgb.stop(); depth.stop(); }
        });
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        web.onResume();
        web.setRunning(true);
        telemetry.setActive(true);
        registerReceiver(power,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        io.post(sensors::start);
        syncStreams();
    }

    @Override protected void onPause() {
        resumed = false;
        recorder.stop(null, "Standalone activity paused");
        syncStreams();
        io.post(sensors::stop);
        unregisterReceiver(power);
        telemetry.setActive(false);
        web.setRunning(false);
        web.onPause();
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (resumed) xr.focusChanged(focused);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("page",page);
    }

    @Override protected void onDestroy() {
        recorder.stop(null, "Standalone activity destroyed");
        ioThread.quitSafely(); cameraThread.quitSafely();
        web.destroy();
        super.onDestroy();
    }

    private void measurePad(boolean value) {
        web.measure(value);
        stopMeasuring.setEnabled(value);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if (resumed && web.accept(e)) return true;
        return super.dispatchGenericMotionEvent(e);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (resumed) telemetry.key(e);
        return super.dispatchKeyEvent(e);
    }

    private void permission(String group) {
        if (!resumed || group == null) return;
        String[] permissions = switch (group) {
            case "camera" -> new String[]{Manifest.permission.CAMERA};
            case "gps" -> new String[]{Manifest.permission.ACCESS_COARSE_LOCATION,Manifest.permission.ACCESS_FINE_LOCATION};
            case "xr" -> new String[]{HEAD,HAND};
            default -> new String[0];
        };
        if (permissions.length > 0) requestPermissions(permissions,41);
    }

    @Override public void onRequestPermissionsResult(int request,String[] names,int[] grants) {
        super.onRequestPermissionsResult(request,names,grants);
        if (request == 41 && resumed) syncStreams();
    }

    private JSONObject status() throws JSONException {
        return sensors.status().put("mode","puck").put("detail","AURA単体").put("standalone",true)
                .put("battery",battery).put("cameras",true).put("gps",true).put("inputs",true).put("hands",true).put("head",true)
                .put("permissions",object("camera",has(Manifest.permission.CAMERA),"gps",has(Manifest.permission.ACCESS_FINE_LOCATION),
                        "xr",has(HEAD) && has(HAND)));
    }

    private static WebResourceResponse response(int code,String mime,InputStream input,Map<String,String> headers) {
        String reason = switch (code) { case 200 -> "OK"; case 204 -> "No Content"; case 403 -> "Forbidden"; case 404 -> "Not Found"; default -> "Error"; };
        return new WebResourceResponse(mime,mime.equals("image/jpeg") ? null : "utf-8",code,reason,headers,input);
    }

    private static WebResourceResponse json(int code,Object value) {
        return response(code,"application/json",new ByteArrayInputStream(value == null ? new byte[0] :
                value.toString().getBytes(StandardCharsets.UTF_8)),Map.of("Cache-Control","no-store"));
    }

    // Intercept the dashboard's private HTTPS origin inside WebView. No HTTP server or USB connection is involved.
    private final class DashboardClient extends WebViewClient {
        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            if (request.isForMainFrame() && request.hasGesture()
                    && "https://www.openstreetmap.org/copyright".equals(request.getUrl().toString())) {
                try { startActivity(new Intent(Intent.ACTION_VIEW, request.getUrl())); }
                catch (ActivityNotFoundException ignored) { /* No browser installed. */ }
            }
            return true;
        }

        @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
            Uri uri = req.getUrl();
            if (!"https".equals(uri.getScheme())) return json(403,null);
            if (!req.isForMainFrame() && "GET".equals(req.getMethod())
                    && "tile.openstreetmap.org".equals(uri.getEncodedAuthority()) && uri.getEncodedQuery() == null
                    && uri.getEncodedPath().matches("/[0-9]{1,2}/[0-9]{1,6}/[0-9]{1,6}\\.png")) return null;
            if (!HOST.equals(uri.getEncodedAuthority())) return json(403,null);
            String path = uri.getPath();
            try {
                if (ASSETS.contains(path)) {
                    boolean html = "/".equals(path);
                    String mime = html ? "text/html" : path.endsWith(".css") ? "text/css" : "application/javascript";
                    return response(200,mime,getAssets().open(html ? "index.html" : path.substring(1)),
                            Map.of(
                                    "Cache-Control",
                                    "no-store",
                                    "Content-Security-Policy",
                                    "default-src 'none'; script-src 'self' 'unsafe-inline';"
                                        + " style-src 'self' 'unsafe-inline'; connect-src 'self';"
                                        + " img-src 'self' blob: data:"
                                        + " https://tile.openstreetmap.org; base-uri 'none';"
                                        + " form-action 'none'"));
                }
                if (!key.equals(req.getRequestHeaders().entrySet().stream()
                        .filter(e -> e.getKey().equalsIgnoreCase("X-Viewer-Key")).map(Map.Entry::getValue).findFirst().orElse("")))
                    return json(403,null);
                if ("POST".equals(req.getMethod())) return command(path,uri);
                if (!"GET".equals(req.getMethod())) return json(404,null);
                return switch (path) {
                    case "/api/status" -> json(200, status());
                    case "/api/dataset/options" -> json(200, recorder.options());
                    case "/api/dataset/status" -> json(200, recorder.status());
                    case "/api/telemetry" -> json(200,telemetry.snapshot(sensors.poses(),web.snapshot()));
                    case "/api/latest" -> json(200,sensors.latest(uri.getQueryParameter("sensor")));
                    case "/api/series" -> json(200,sensors.series(uri.getQueryParameter("sensor")));
                    case "/api/camera/status" -> json(200,object("rgb",rgb.status(),"depth",depth.status()));
                    case "/api/camera/rgb", "/api/camera/depth" -> {
                        var frame = (path.endsWith("/rgb") ? rgb : depth).latestFrame();
                        String after = uri.getQueryParameter("after");
                        if (frame == null || Long.toString(frame.sequence()).equals(after)) yield json(204,null);
                        yield response(200,"image/jpeg",new ByteArrayInputStream(frame.jpeg()),
                                Map.of("X-Frame-Sequence",Long.toString(frame.sequence()),"Cache-Control","no-store"));
                    }
                    default -> json(404,null);
                };
            } catch (IOException | JSONException | IllegalArgumentException e) {
                Log.w(ViewerActivity.TAG,"Dashboard request " + path,e);
                return json(500,null);
            }
        }

        private WebResourceResponse command(String path, Uri uri) {
            switch (path) {
                case "/api/dataset/start" -> {
                    try {
                        var settings = new JSONObject(uri.getQueryParameter("settings"));
                        if ((settings.optBoolean("rgb", true) || settings.optBoolean("depth", true))
                                && !has(Manifest.permission.CAMERA))
                            throw new IllegalArgumentException("カメラ権限を許可してください");
                        recorder.local(settings);
                        return json(200, recorder.status());
                    } catch (Exception e) {
                        return json(400, object("error", e.getMessage()));
                    }
                }
                case "/api/dataset/stop" -> {
                    recorder.stop(uri.getQueryParameter("id"), null);
                    return json(200, recorder.status());
                }
                case "/api/view" -> {
                    String tab = uri.getQueryParameter("tab");
                    if (tab == null || !PAGES.contains(tab)) return json(404,null);
                    long seq = Long.parseLong(uri.getQueryParameter("seq"));
                    main.post(() -> {
                        if (seq <= pageSequence || isDestroyed()) return;
                        pageSequence = seq;
                        page = tab;
                        measurePad((tab.equals("input") || tab.equals("home")) && "1".equals(uri.getQueryParameter("pad")));
                        if (resumed) syncStreams();
                    });
                }
                case "/api/permission" -> main.post(() -> permission(uri.getQueryParameter("group")));
                case "/api/camera/restart-depth" -> main.post(() -> {
                    if (capturing) cameraHandler.post(() -> {
                        depth.stop(); cameraHandler.removeCallbacks(reopenDepth); cameraHandler.postDelayed(reopenDepth,300);
                    });
                });
                default -> { return json(404,null); }
            }
            return json(204,null);
        }
    }
}
