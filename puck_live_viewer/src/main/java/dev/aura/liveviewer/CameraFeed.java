package dev.aura.liveviewer;

import android.annotation.SuppressLint;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.LinkedHashMap;
import java.util.List;

final class CameraFeed {
    record Frame(long sequence, long timeMs, long timestampNs, double fps, byte[] jpeg, byte[] rawDepth) {}

    private static final int NEAR_MM = 250;
    private static final int FAR_MM = 6000;
    private static final int[] DEPTH_COLORS = depthColors();

    volatile int width, height;
    private final int defaultWidth, defaultHeight;
    private DatasetRecorder.Run recording;
    private DatasetRecorder.Run.Stream stream;
    private final LinkedHashMap<Long, TotalCaptureResult> results = new LinkedHashMap<>();
    private boolean preview = true;

    private record Pending(
            DatasetRecorder.Run owner,
            DatasetRecorder.Run.Stream stream,
            long number,
            long ts,
            long received,
            byte[] data) {}

    private final java.util.ArrayDeque<Pending> pending = new java.util.ArrayDeque<>();
    private final Runnable expire = () -> flushPending(false);

    void drainRecording() {
        flushPending(true);
    }

    private void flushPending(boolean all) {
        handler.removeCallbacks(expire);
        while (!pending.isEmpty()) {
            var p = pending.peek();
            var result = results.get(p.ts);
            if (!all
                    && result == null
                    && pending.size() < 4
                    && SystemClock.elapsedRealtimeNanos() - p.received < 100_000_000L) {
                handler.postDelayed(expire, 25);
                break;
            }
            pending.remove();
            results.remove(p.ts);
            p.owner.frame(
                    p.stream,
                    p.number,
                    p.ts,
                    p.received,
                    result == null ? null : result.getFrameNumber(),
                    result == null ? null : result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                    result == null
                            ? null
                            : CaptureCameras.rect(result.get(CaptureResult.SCALER_CROP_REGION)),
                    p.data);
        }
    }

    void recording(DatasetRecorder.Run value) {
        if (recording == value) return;
        flushPending(true);
        recording = value;
        stream =
                value == null
                        ? null
                        : value.streams.get(format == ImageFormat.DEPTH16 ? "depth" : "rgb");
        preview = value == null || value.preview;
        int w = stream == null ? defaultWidth : stream.size.getWidth(),
                h = stream == null ? defaultHeight : stream.size.getHeight();
        if (w != width || h != height) {
            boolean open = reader != null;
            stop();
            width = w;
            height = h;
            if (open) start();
        }
    }

    private final CameraCaptureSession.CaptureCallback captureResults =
            new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(
                        CameraCaptureSession session,
                        CaptureRequest req,
                        TotalCaptureResult result) {
                    if (stream == null || !recording.accepting) return;
                    Long time = result.get(CaptureResult.SENSOR_TIMESTAMP);
                    stream.results.incrementAndGet();
                    if (time == null) return;
                    stream.observe(time, false);
                    try {
                        var parameters = new JSONObject();
                        var intrinsic = result.get(CaptureResult.LENS_INTRINSIC_CALIBRATION);
                        var distortion = result.get(CaptureResult.LENS_DISTORTION);
                        if (intrinsic != null)
                            parameters.put("intrinsics", new org.json.JSONArray(intrinsic));
                        if (distortion != null)
                            parameters.put("distortion", new org.json.JSONArray(distortion));
                        if (parameters.length() > 0
                                && (stream.captureCalibration == null
                                        || !stream.captureCalibration
                                                .optJSONObject("value")
                                                .toString()
                                                .equals(parameters.toString()))) {
                            stream.captureCalibration =
                                    DashboardSensors.object(
                                            "source",
                                            "Camera2 TotalCaptureResult",
                                            "capture_ns",
                                            "" + time,
                                            "value",
                                            parameters);
                            recording.sensor(
                                    DashboardSensors.object(
                                                    "kind",
                                                    "camera_calibration",
                                                    "stream",
                                                    stream.kind,
                                                    "parameters",
                                                    stream.captureCalibration)
                                            .toString());
                        }
                    } catch (JSONException invalid) {
                        Log.w(ViewerActivity.TAG, "Invalid capture calibration", invalid);
                    }
                    results.put(time, result);
                    flushPending(false);
                    if (results.size() > 64) results.remove(results.keySet().iterator().next());
                    Long exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                    recording.sensor(
                            DashboardSensors.object(
                                            "kind",
                                            "camera_result",
                                            "stream",
                                            stream.kind,
                                            "capture_ns",
                                            "" + time,
                                            "camera_frame_number",
                                            result.getFrameNumber(),
                                            "exposure_ns",
                                            exposure == null ? null : "" + exposure,
                                            "crop_region",
                                            CaptureCameras.rect(
                                                    result.get(CaptureResult.SCALER_CROP_REGION)))
                                    .toString());
                }

                @Override
                public void onCaptureFailed(
                        CameraCaptureSession session, CaptureRequest req, CaptureFailure failure) {
                    if (stream != null) stream.failures.incrementAndGet();
                }
            };
    private final CameraManager cameras;
    private final Handler handler;
    private final String id;
    private final int format;
    private final ByteArrayOutputStream output = new ByteArrayOutputStream(65536);
    private CameraDevice camera;
    private ImageReader reader;
    private long sequence;
    private volatile Frame latest;
    private volatile long lastInputMs = -1;
    private volatile String state = "paused";
    private byte[] nv21;
    private byte[] uRow;
    private byte[] vRow;
    private Bitmap depthBitmap;
    private int[] depthPixels;
    private int[] previousRanges;
    private byte[] depthBytes;

    CameraFeed(CameraManager cameras, Handler handler, String id, int format, int width, int height) {
        this.cameras = cameras;
        this.handler = handler;
        this.id = id;
        this.format = format;
        this.width = defaultWidth = width;
        this.height = defaultHeight = height;
    }

    @SuppressLint("MissingPermission")
    void start() {
        if (reader != null) return;
        state = "opening";
        try {
            var openedReader = ImageReader.newInstance(width, height, format, 3);
            reader = openedReader;
            openedReader.setOnImageAvailableListener(this::onImage, handler);
            cameras.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice device) {
                    if (reader != openedReader) {
                        device.close();
                        return;
                    }
                    camera = device;
                    configure(device, openedReader);
                }

                @Override
                public void onDisconnected(CameraDevice device) {
                    device.close();
                    if (reader == openedReader) fail("disconnected", null);
                }

                @Override
                public void onError(CameraDevice device, int error) {
                    device.close();
                    if (reader == openedReader) fail("camera error " + error, null);
                }
            }, handler);
        } catch (CameraAccessException | RuntimeException error) {
            fail("could not open camera", error);
        }
    }

    private void configure(CameraDevice device, ImageReader openedReader) {
        var surface = openedReader.getSurface();
        var config = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                List.of(new OutputConfiguration(surface)), handler::post,
                new CameraCaptureSession.StateCallback() {
                    @Override
                    public void onConfigured(CameraCaptureSession session) {
                        if (camera != device) {
                            session.close();
                            return;
                        }
                        try {
                            var request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                            request.addTarget(surface);
                                    session.setRepeatingRequest(
                                            request.build(), captureResults, handler);
                            state = "waiting for frames";
                        } catch (CameraAccessException | IllegalStateException error) {
                            fail("could not start capture", error);
                        }
                    }

                    @Override
                    public void onConfigureFailed(CameraCaptureSession session) {
                        session.close();
                        if (camera == device) fail("capture configuration failed", null);
                    }
                });
        try {
            device.createCaptureSession(config);
        } catch (CameraAccessException | RuntimeException error) {
            fail("could not configure camera", error);
        }
    }

    private void onImage(ImageReader source) {
        if (source != reader) return;
        try (var image = source.acquireLatestImage()) {
            if (image == null) return;
            long received = SystemClock.elapsedRealtimeNanos(), ts = image.getTimestamp();
            lastInputMs = received / 1_000_000;
            boolean save = stream != null && recording.accepting && stream.select(ts);
            if (!save && !preview) return;
            output.reset();
            boolean depth = format == ImageFormat.DEPTH16;
            boolean encoded = depth ? encodeDepth(image) : encodeRgb(image);
            byte[] jpeg = encoded ? output.toByteArray() : null;
            byte[] raw = depth && (save || encoded) ? depthBytes.clone() : null;
            if (save && (depth || encoded)) {
                pending.add(
                        new Pending(
                                recording,
                                stream,
                                stream.selected,
                                ts,
                                received,
                                depth ? raw : jpeg));
                flushPending(false);
            } else if (save) stream.dropped.incrementAndGet();
            if (encoded && preview) publish(ts, jpeg, raw);
        } catch (RuntimeException error) {
            fail("could not encode camera frames", error);
        }
    }

    private boolean encodeRgb(Image image) {
        var planes = image.getPlanes();
        int lumaSize = width * height;
        int chromaWidth = width / 2;
        int uStride = planes[1].getPixelStride();
        int vStride = planes[2].getPixelStride();
        if (nv21 == null) {
            nv21 = new byte[lumaSize * 3 / 2];
            uRow = new byte[chromaWidth * uStride];
            vRow = new byte[chromaWidth * vStride];
        }
        ByteBuffer y = planes[0].getBuffer();
        ByteBuffer u = planes[1].getBuffer();
        ByteBuffer v = planes[2].getBuffer();
        for (int row = 0; row < height; row++) {
            y.position(row * planes[0].getRowStride());
            y.get(nv21, row * width, width);
        }
        int outputIndex = lumaSize;
        for (int row = 0; row < height / 2; row++) {
            u.position(row * planes[1].getRowStride());
            v.position(row * planes[2].getRowStride());
            u.get(uRow, 0, (chromaWidth - 1) * uStride + 1);
            v.get(vRow, 0, (chromaWidth - 1) * vStride + 1);
            for (int x = 0; x < chromaWidth; x++) {
                nv21[outputIndex++] = vRow[x * vStride];
                nv21[outputIndex++] = uRow[x * uStride];
            }
        }
        var yuv = new YuvImage(nv21, ImageFormat.NV21, width, height, null);
        return yuv.compressToJpeg(
                new Rect(0, 0, width, height), recording == null ? 74 : recording.quality, output);
    }

    private boolean encodeDepth(Image image) {
        if (depthBytes == null) {
            depthBytes = new byte[width * height * 2];
        }
        if (preview && depthBitmap == null) {
            depthBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            depthPixels = new int[width * height];
            previousRanges = new int[width * height];
        }
        var plane = image.getPlanes()[0];
        var samples = plane.getBuffer().order(ByteOrder.nativeOrder());
        boolean changed = latest == null;
        for (int y = 0; y < height; y++) {
            int row = y * plane.getRowStride();
            for (int x = 0; x < width; x++) {
                // DEPTH16 stores the range in millimetres in the low 13 bits.
                int packed = samples.getShort(row + x * plane.getPixelStride()) & 0xffff;
                int range = packed & 0x1fff;
                int index = y * width + x;
                if (preview) {
                changed |= previousRanges[index] != range;
                previousRanges[index] = range;
                    depthPixels[index] = DEPTH_COLORS[range];
                }
                depthBytes[index * 2] = (byte) packed;
                depthBytes[index * 2 + 1] = (byte) (packed >>> 8);
            }
        }
        if (!preview || !changed) return false;
        depthBitmap.setPixels(depthPixels, 0, width, 0, 0, width, height);
        return depthBitmap.compress(Bitmap.CompressFormat.JPEG, 90, output);
    }

    private static int[] depthColors() {
        // Match the legend in viewer.html. Zero is an unknown range.
        int[][] stops = {{250, 215, 113}, {249, 117, 91}, {137, 74, 180}, {44, 57, 123}, {16, 27, 56}};
        int[] palette = new int[8192];
        palette[0] = 0xff080b11;
        for (int range = 1; range < palette.length; range++) {
            double at = Math.max(0, Math.min(1, (double) (range - NEAR_MM) / (FAR_MM - NEAR_MM)));
            double colorIndex = at * (stops.length - 1);
            int segment = Math.min((int) colorIndex, stops.length - 2);
            double blend = colorIndex - segment;
            int color = 0xff000000;
            for (int channel = 0; channel < 3; channel++) {
                int value = (int) Math.round(stops[segment][channel] * (1 - blend)
                        + stops[segment + 1][channel] * blend);
                color |= value << ((2 - channel) * 8);
            }
            palette[range] = color;
        }
        return palette;
    }

    private synchronized void publish(long timestampNs, byte[] jpeg, byte[] rawDepth) {
        long now = SystemClock.elapsedRealtime();
        Frame previous = latest;
        double fps = 0;
        if (previous != null && now > previous.timeMs()) {
            double interval = now - previous.timeMs();
            double smoothed = previous.fps() == 0 || interval > 1000 ? interval
                    : 1000.0 / previous.fps() * 0.92 + interval * 0.08;
            fps = 1000.0 / smoothed;
        }
        latest = new Frame(++sequence, now, timestampNs, fps, jpeg, rawDepth);
        state = "live";
        notifyAll();
    }

    synchronized Frame awaitFrame(long after) throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + 1500;
        Frame frame = latest;
        while (frame == null || frame.sequence() <= after) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) return null;
            wait(remaining);
            frame = latest;
        }
        return frame;
    }

    JSONObject status() throws JSONException {
        var frame = latestFrame();
        long now = SystemClock.elapsedRealtime();
        long lastInput = lastInputMs();
        return new JSONObject().put("state", state())
                .put("width", width).put("height", height)
                .put("fps", frame == null ? 0 : frame.fps())
                .put("ageMs", frame == null ? -1 : Math.max(0, now - frame.timeMs()))
                .put("inputAgeMs", lastInput < 0 ? -1 : Math.max(0, now - lastInput));
    }

    Frame latestFrame() {
        return latest;
    }

    String state() {
        return state;
    }

    long lastInputMs() {
        return lastInputMs;
    }

    private void fail(String message, Throwable error) {
        if (error == null) Log.w(ViewerActivity.TAG, id + ": " + message);
        else Log.e(ViewerActivity.TAG, id + ": " + message, error);
        if (recording != null && stream != null)
            recording.sensor(
                    DashboardSensors.object(
                                    "kind",
                                    "camera_status",
                                    "stream",
                                    stream.kind,
                                    "state",
                                    message)
                            .toString());
        stop();
        state = message;
    }

    synchronized void stop() {
        if (camera != null) camera.close();
        if (reader != null) reader.close();
        camera = null;
        reader = null;
        nv21 = null;
        uRow = null;
        vRow = null;
        if (depthBitmap != null) depthBitmap.recycle();
        depthBitmap = null;
        depthPixels = null;
        previousRanges = null;
        depthBytes = null;
        flushPending(true);
        results.clear();
        latest = null;
        lastInputMs = -1;
        state = "paused";
        notifyAll();
    }
}
