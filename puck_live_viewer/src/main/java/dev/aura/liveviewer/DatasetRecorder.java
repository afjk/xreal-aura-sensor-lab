package dev.aura.liveviewer;

import static dev.aura.liveviewer.DashboardSensors.object;

import android.app.Activity;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.camera2.CameraManager;
import android.os.*;
import android.util.Size;

import org.json.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** One producer for both local disk and the USB stream. Only its writer thread does I/O. */
final class DatasetRecorder {
    final Activity app;
    final CaptureCameras cameras;
    final Runnable changed;
    final JSONObject catalog;
    private final File root;
    java.util.function.Consumer<Runnable> drainFrames = Runnable::run;
    volatile Run run;
    private volatile JSONObject last = object("active", false);

    DatasetRecorder(Activity app, Runnable changed) {
        this.app = app;
        this.changed = changed;
        cameras = new CaptureCameras(app.getSystemService(CameraManager.class));
        try (var input = app.getAssets().open("sensor_catalog.json")) {
            catalog = new JSONObject(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            throw new IllegalStateException(e);
        }
        root = new File(app.getExternalFilesDir(null), "datasets");
    }

    JSONObject options() {
        return object("modes", cameras.modes, "root", root.getAbsolutePath());
    }

    JSONObject status() {
        var r = run;
        return r == null ? last : r.status;
    }

    boolean active() {
        return run != null;
    }

    boolean preview() {
        var r = run;
        return r == null || r.preview;
    }

    static JSONObject clock() {
        long before = SystemClock.elapsedRealtimeNanos();
        long utc = System.currentTimeMillis();
        return object(
                "device_before_ns",
                "" + before,
                "unix_ms",
                utc,
                "device_after_ns",
                "" + SystemClock.elapsedRealtimeNanos(),
                "clock",
                "android_elapsed_realtime");
    }

    synchronized Run prepare(JSONObject settings, boolean local) throws Exception {
        if (run != null) throw new IllegalStateException("Another dataset is recording");
        String id =
                local
                        ? UUID.randomUUID().toString()
                        : UUID.fromString(settings.getString("session_id")).toString();
        Run next = new Run(id, settings, local);
        run = next;
        return next;
    }

    void local(JSONObject settings) throws Exception {
        File storage=app.getExternalFilesDir(null);
        if(storage==null || storage.getUsableSpace()<64L*1024*1024)throw new IOException("Puck storage reserve reached");
        String sub = settings.optString("destination", "");
        if (!sub.matches("[\\p{L}\\p{N}_. -]{0,80}") || sub.equals(".") || sub.equals(".."))
            throw new IOException("Choose a folder name under datasets");
        Run r = prepare(settings, true);
        new Thread(
                        () -> {
                            try {
                                r.write(
                                        new CaptureSink.Local(
                                                new File(new File(root, sub), r.folder)));
                            } catch (Exception e) {
                                r.finish(e.toString());
                            }
                        },
                        "Puck dataset writer")
                .start();
    }

    void stop(String id, String reason) {
        var r = run;
        if (r == null || id != null && !r.id.equals(id)) return;
        if (reason != null) {
            r.stop(reason);
            return;
        }
        synchronized (r) {
            if (r.closing || !r.accepting) return;
            r.closing = true;
        }
        drainFrames.accept(() -> r.stop(null));
    }

    void sensor(String line) {
        var r = run;
        if (r != null) r.sensor(line);
    }

    void event(JSONObject row) {
        var r = run;
        if (r != null) r.sensor(row.toString());
    }

    void seed(SensorFeed feed) {
        var r = run;
        if (r != null && feed != null)
            for (String line : feed.snapshot().definitions()) r.sensor("{\"snapshot\":true,"+line.substring(1));
    }

    static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    final class Run {
        final String id, folder;
        final JSONObject settings;
        final boolean preview, local;
        final int quality;
        final Map<String, Stream> streams = new LinkedHashMap<>();
        final Set<String> excluded = new HashSet<>();
        final ArrayBlockingQueue<Object> queue = new ArrayBlockingQueue<>(8192);
        final Semaphore frameSlots = new Semaphore(8);
        final AtomicLong lostSensors = new AtomicLong(), high = new AtomicLong();
        final long startNs = SystemClock.elapsedRealtimeNanos(),
                startUtc = System.currentTimeMillis();
        final Map<String, Long> counts = new HashMap<>();
        final ByteArrayOutputStream sensorBuffer = new ByteArrayOutputStream(65536);
        volatile boolean accepting = true, closing;
        volatile String error;
        volatile JSONObject status;
        long bytes, writingNs, contentBytes;
        JSONObject firstPower, lastPower;
        String tracking = "unknown", xrSession = "";
        final List<String> warnings = new ArrayList<>();

        Run(String id, JSONObject settings, boolean local) throws JSONException {
            this.settings = settings;
            this.id = id;
            this.local = local;
            preview = settings.optBoolean("preview", true) && !settings.optBoolean("lightweight");
            quality = settings.optInt("jpeg_quality", 74);
            if (quality < 1 || quality > 100)
                throw new IllegalArgumentException("JPEG quality must be 1–100");
            for (String kind : List.of("rgb", "depth")) {
                String size =
                        settings.optString(
                                kind + "_size", kind.equals("rgb") ? "1920x1080" : "160x160");
                int fps = settings.optInt(kind + "_fps", 0);
                if (settings.optBoolean(kind, true)) {
                    if (!cameras.supports(kind, size, fps))
                        throw new IllegalArgumentException(
                                "Unsupported " + kind + " " + size + " @ " + fps);
                    streams.put(kind, new Stream(kind, Size.parseSize(size), fps));
                }
            }
            var off = settings.optJSONArray("excluded_sensors");
            if (off != null) for (int i = 0; i < off.length(); i++) excluded.add(off.getString(i));
            var fmt = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US);
            fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
            folder = "capture_" + fmt.format(new Date(startUtc)) + "_" + id;
            status = object("active", true, "session_id", id, "path", folder, "state", "starting");
        }

        final class Stream {
            final String kind;
            final Size size;
            final int fps;
            final AtomicLong input = new AtomicLong(),
                    skipped = new AtomicLong(),
                    dropped = new AtomicLong(),
                    results = new AtomicLong(),
                    failures = new AtomicLong();
            long nextNs, written;
            volatile long selected;
            final LinkedHashSet<Long> waitingForImage = new LinkedHashSet<>(),
                    waitingForResult = new LinkedHashSet<>();
            long firstImage = Long.MAX_VALUE, lastImage = Long.MIN_VALUE, evictedMissing;
            volatile JSONObject captureCalibration;

            synchronized void observe(long ts, boolean image) {
                if (image) {
                    firstImage = Math.min(firstImage, ts);
                    lastImage = Math.max(lastImage, ts);
                }
                var waiting = image ? waitingForResult : waitingForImage;
                var other = image ? waitingForImage : waitingForResult;
                if (other.remove(ts)) return;
                waiting.add(ts);
                if (waiting.size() > 128) {
                    long old = waiting.iterator().next();
                    waiting.remove(old);
                    if (!image && old >= firstImage && old <= lastImage) evictedMissing++;
                }
            }

            synchronized long missedImages() {
                long missing = evictedMissing;
                for (long ts : waitingForImage) if (ts >= firstImage && ts <= lastImage) missing++;
                return missing;
            }

            Stream(String kind, Size size, int fps) {
                this.kind = kind;
                this.size = size;
                this.fps = fps;
            }

            // Called on the serial camera handler. Decimation is separate from queue drops.
            boolean select(long timestamp) {
                if (closing) return false;
                observe(timestamp, true);
                input.incrementAndGet();
                long period = fps == 0 ? 0 : 1_000_000_000L / fps;
                if (period > 0
                        && nextNs > timestamp + 1_000_000
                        && nextNs - timestamp < 2 * period) {
                    skipped.incrementAndGet();
                    return false;
                }
                nextNs =
                        (nextNs > 0 && Math.abs(timestamp - nextNs) < period ? nextNs : timestamp)
                                + period;
                selected++;
                return true;
            }
        }

        synchronized void stop(String reason) {
            if (accepting) {
                error = reason;
                accepting = false;
            }
        }

        void sensor(String line) {
            sensor(line, null);
        }

        synchronized void sensor(String line, String sensorId) {
            if (!accepting) return;
            var entry = new SensorLine(line, SystemClock.elapsedRealtimeNanos(), sensorId);
            if (!queue.offer(entry)) lostSensors.incrementAndGet();
            high.accumulateAndGet(queue.size(), Math::max);
        }

        synchronized void frame(
                Stream s,
                long number,
                long ts,
                long received,
                Long cameraNumber,
                Long exposure,
                Object crop,
                byte[] data) {
            if (!accepting) return;
            boolean slot = frameSlots.tryAcquire();
            if (!slot
                    || !queue.offer(
                            new ImageRow(
                                    s, number, ts, received, cameraNumber, exposure, crop, data))) {
                if (slot) frameSlots.release();
                s.dropped.incrementAndGet();
            }
            high.accumulateAndGet(queue.size(), Math::max);
        }

        record SensorLine(String line, long received, String sensor) {}

        record ImageRow(
                Stream stream,
                long number,
                long ts,
                long received,
                Long cameraNumber,
                Long exposure,
                Object crop,
                byte[] data) {}

        void writeTo(CaptureSink sink, String name, byte[] data) throws IOException {
            long before = System.nanoTime();
            sink.write(name, data);
            writingNs += System.nanoTime() - before;
            bytes += data.length;
            if (!name.endsWith(".json")) contentBytes += data.length;
        }

        void sensorLine(JSONObject row) throws IOException, JSONException {
            row.put("schema", "aura.sensor.v1");
            sensorBuffer.write(utf8(row + "\n"));
        }

        void writeSensor(SensorLine line) throws JSONException, IOException {
            if (line.sensor != null) {
                if (!settings.optBoolean("imu", true) || excluded.contains(line.sensor)) return;
                counts.merge(line.sensor, 1L, Long::sum);
                sensorBuffer.write(
                        utf8(
                                "{\"schema\":\"aura.sensor.v1\",\"recorder_received_elapsed_ns\":\""
                                        + line.received
                                        + "\","
                                        + line.line.substring(1)
                                        + "\n"));
                return;
            }
            var row = new JSONObject(line.line);
            String kind = row.optString("kind"), sensor = row.optString("sensor", "");
            if (kind.equals("sensor")) DashboardSensors.describe(row, catalog);
            if (excluded.contains(sensor)
                    || !settings.optBoolean("imu", true) && !sensor.isEmpty()
                    || !settings.optBoolean("gps", true) && kind.startsWith("gps_")
                    || !settings.optBoolean("head", true) && kind.startsWith("head_")) return;
            if (kind.equals("camera_status")) {
                String message = row.optString("stream") + " " + row.optString("state");
                if (!warnings.contains(message) && warnings.size() < 32) warnings.add(message);
            }
            if (kind.equals("head_pose") || kind.equals("head_status")) {
                String state = row.optString("state"),
                        session = row.optString("session_id", xrSession);
                if (!state.equals(tracking) || !session.equals(xrSession)) {
                    sensorLine(
                            object(
                                    "kind",
                                    "tracking_transition",
                                    "previous",
                                    tracking,
                                    "state",
                                    state,
                                    "previous_session_id",
                                    xrSession,
                                    "session_id",
                                    session,
                                    "device_time_ns",
                                    row.opt("device_time_ns"),
                                    "clock",
                                    row.opt("clock")));
                }
                tracking = state;
                xrSession = session;
            }
            if (kind.equals("sample") || sensor.isEmpty())
                counts.merge(sensor.isEmpty() ? kind : sensor, 1L, Long::sum);
            row.put("recorder_received_elapsed_ns", "" + line.received);
            sensorLine(row);
        }

        void writeImage(CaptureSink sink, ImageRow f) throws IOException, JSONException {
            Stream s = f.stream;
            String kind = s.kind;
            boolean rgb = kind.equals("rgb");
            String name =
                    String.format(Locale.US, "%s/%08d.%s", kind, f.number, rgb ? "jpg" : "bin");
            writeTo(sink, name, f.data);
            var crc = new java.util.zip.CRC32();
            crc.update(f.data);
            var row =
                    object(
                            "crc32",
                            String.format(Locale.ROOT, "%08x", crc.getValue()),
                            "frame_number",
                            f.number,
                            "camera_id",
                            rgb ? CaptureCameras.RGB : CaptureCameras.DEPTH,
                            "stream",
                            kind,
                            "path",
                            name,
                            "width",
                            s.size.getWidth(),
                            "height",
                            s.size.getHeight(),
                            "format",
                            rgb ? "jpeg" : "depth16le",
                            "capture_ns",
                            "" + f.ts,
                            "received_elapsed_ns",
                            "" + f.received,
                            "clock",
                            cameras.calibration.getJSONObject(kind).optString("clock", "unknown"),
                            "camera_frame_number",
                            f.cameraNumber,
                            "exposure_ns",
                            f.exposure == null ? null : "" + f.exposure,
                            "crop_region",
                            f.crop,
                            "dropped_before",
                            f.number - s.written - 1,
                            "bytes",
                            f.data.length);
            writeTo(sink, "frames.jsonl", utf8(row + "\n"));
            s.written = f.number;
            counts.merge(kind + "_frames", 1L, Long::sum);
        }

        JSONObject power() {
            var b = app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            var pm = app.getSystemService(PowerManager.class);
            return object(
                    "battery_level",
                    b == null || !b.hasExtra("level") ? null : b.getIntExtra("level", -1),
                    "battery_scale",
                    b == null || !b.hasExtra("scale") ? null : b.getIntExtra("scale", -1),
                    "temperature_c",
                    b == null || !b.hasExtra("temperature")
                            ? null
                            : b.getIntExtra("temperature", 0) / 10.0,
                    "process_cpu_ms",
                    android.os.Process.getElapsedCpuTime(),
                    "native_heap_bytes",
                    Debug.getNativeHeapAllocatedSize(),
                    "thermal_status",
                    pm.getCurrentThermalStatus(),
                    "device_time_ns",
                    "" + SystemClock.elapsedRealtimeNanos(),
                    "clock",
                    "android_elapsed_realtime");
        }

        JSONObject stats(CaptureSink sink) throws JSONException {
            double seconds = (SystemClock.elapsedRealtimeNanos() - startNs) * 1e-9;
            var per = new JSONObject();
            for (var s : streams.values()) {
                long n = counts.getOrDefault(s.kind + "_frames", 0L),
                        lost =
                                accepting
                                        ? s.dropped.get()
                                        : Math.max(s.dropped.get(), s.selected - n);
                per.put(
                        s.kind,
                        object(
                                "written",
                                n,
                                "fps",
                                n / Math.max(.001, seconds),
                                "queue_dropped",
                                s.dropped.get(),
                                "selected_not_saved",
                                lost,
                                "selected",
                                s.selected,
                                "dropped_fraction",
                                n + lost == 0 ? null : (double) lost / (n + lost),
                                "rate_skipped",
                                s.skipped.get(),
                                "images_received",
                                s.input.get(),
                                "capture_results",
                                s.results.get(),
                                "unmatched_capture_results_between_images",
                                s.missedImages(),
                                "capture_failures",
                                s.failures.get()));
            }
            return object(
                    "active",
                    true,
                    "preview",
                    preview,
                    "stopping",
                    closing || !accepting,
                    "session_id",
                    id,
                    "path",
                    sink instanceof CaptureSink.Local file ? file.folder.getAbsolutePath() : folder,
                    "duration_s",
                    seconds,
                    "payload_bytes_written",
                    bytes,
                    "write_bytes_per_s",
                    bytes / Math.max(.001, seconds),
                    "sink_busy_s",
                    writingNs * 1e-9,
                    "free_bytes",
                    sink.free() < 0 ? null : sink.free(),
                    "queue_peak",
                    high.get(),
                    "queue_capacity",
                    8192,
                    "sensor_drops",
                    lostSensors.get(),
                    "counts",
                    new JSONObject(counts),
                    "streams",
                    per,
                    "tracking",
                    tracking,
                    "battery_start",
                    firstPower,
                    "battery_latest",
                    lastPower,
                    "error",
                    error,
                    "frame_queue_capacity",
                    8,
                    "warnings",
                    new JSONArray(warnings));
        }

        void flush(CaptureSink sink) throws IOException {
            if (sensorBuffer.size() > 0) {
                writeTo(sink, "sensors.jsonl", sensorBuffer.toByteArray());
                sensorBuffer.reset();
            }
        }

        void finish(String reason) {
            stop(reason);
            synchronized (DatasetRecorder.this) {
                if (run != this) return;
                last = status;
                try {
                    last =
                            new JSONObject(status.toString())
                                    .put("active", false)
                                    .put("error", CaptureCameras.orNull(reason));
                } catch (JSONException ignored) {
                }
                run = null;
            }
            app.runOnUiThread(changed);
        }

        void write(CaptureSink sink) {
            String reason = null;
            JSONObject meta = null;
            try (sink) {
                meta =
                        object(
                                "format",
                                "aura.dataset.v1",
                                "session_id",
                                id,
                                "mode",
                                local ? "Puck" : "PC",
                                "complete",
                                false,
                                "sensor_period",
                                "SENSOR_DELAY_FASTEST; rates vary by channel",
                                "started_unix_ms",
                                startUtc,
                                "ended_unix_ms",
                                null,
                                "start_elapsed_ns",
                                "" + startNs,
                                "settings",
                                settings,
                                "device",
                                object(
                                        "model",
                                        Build.MODEL,
                                        "manufacturer",
                                        Build.MANUFACTURER,
                                        "os",
                                        Build.VERSION.RELEASE,
                                        "sdk",
                                        Build.VERSION.SDK_INT,
                                        "firmware",
                                        Build.FINGERPRINT,
                                        "app_version",
                                        app.getPackageManager()
                                                .getPackageInfo(app.getPackageName(), 0)
                                                .versionName),
                                "coordinates",
                                object(
                                        "pose",
                                        "android_xr_local; right-handed, +X right, +Y up, -Z"
                                                + " forward",
                                        "rotation",
                                        "xyzw",
                                        "position",
                                        "m",
                                        "gps",
                                        "WGS84 degrees; altitude ellipsoidal metres",
                                        "depth",
                                        "millimetres, upper three confidence bits"),
                                "time",
                                object(
                                        "camera",
                                        "Image.getTimestamp; per-camera clock in calibration",
                                        "receive",
                                        "elapsedRealtimeNanos",
                                        "head",
                                        "read time; estimate target time unavailable",
                                        "gps",
                                        "Location.getElapsedRealtimeNanos and UTC fix_unix_ms",
                                        "utc_resolution_ms",
                                        1),
                                "conditions",
                                settings.optString("conditions", ""));
                writeTo(sink, "metadata.json", utf8(meta.toString()));
                var cal = new JSONObject(cameras.calibration.toString());
                for (var stream : streams.values())
                    cal.getJSONObject(stream.kind).put("recorded_size", stream.size.toString());
                byte[] calData = utf8(cal.toString());
                writeTo(sink, "calibration.json", calData);
                writeTo(sink, "frames.jsonl", new byte[0]);
                writeTo(sink, "sensors.jsonl", new byte[0]);
                app.runOnUiThread(changed);
                long checkpoint = 0, flushAt = 0;
                while (accepting || !queue.isEmpty()) {
                    Object item = queue.poll(100, TimeUnit.MILLISECONDS);
                    if (item instanceof SensorLine line) writeSensor(line);
                    if (item instanceof ImageRow frame) {
                        try {
                            writeImage(sink, frame);
                        } finally {
                            frameSlots.release();
                        }
                    }
                    long now = SystemClock.elapsedRealtime();
                    if (now >= checkpoint) {
                        if (sink.free() >= 0 && sink.free() < 64L * 1024 * 1024)
                            stop("Storage reserve reached");
                        lastPower = power();
                        if (firstPower == null) firstPower = lastPower;
                        sensorLine(
                                new JSONObject(lastPower.toString()).put("kind", "device_status"));
                        sensorLine(clock().put("kind", "clock_pair"));
                        status = stats(sink);
                        writeTo(sink, "statistics.json", utf8(status.toString()));
                        checkpoint = now + 1000;
                    }
                    if (sensorBuffer.size() >= 65536 || now >= flushAt) {
                        flush(sink);
                        flushAt = now + 250;
                    }
                }
                if (lostSensors.get() > 0)
                    sensorLine(
                            object(
                                    "kind",
                                    "gap",
                                    "reason",
                                    "dataset_queue_full",
                                    "dropped",
                                    lostSensors.get()));
                flush(sink);
                for (var s : streams.values())
                    if (s.written == 0) warnings.add(s.kind + " received no saved frames");
                byte[] metadata =
                        utf8(
                                meta.put("complete", error == null)
                                        .put("error", CaptureCameras.orNull(error))
                                        .put("ended_unix_ms", System.currentTimeMillis())
                                        .put(
                                                "end_elapsed_ns",
                                                "" + SystemClock.elapsedRealtimeNanos())
                                        .toString());
                for (var stream : streams.values()) {
                    if (stream.captureCalibration != null)
                        cal.getJSONObject(stream.kind)
                                .put("last_capture_parameters", stream.captureCalibration);
                }
                calData = utf8(cal.toString());
                writeTo(sink, "calibration.json", calData);
                status = stats(sink).put("active", false).put("stopping", false);
                long base = contentBytes + calData.length + metadata.length;
                status.put("total_bytes", base);
                for (int i = 0; i < 3; i++)
                    status.put("total_bytes", base + utf8(status.toString()).length);
                writeTo(sink, "statistics.json", utf8(status.toString()));
                writeTo(sink, "metadata.json", metadata);
                reason = error;
            } catch (Exception e) {
                reason = e.toString();
            } finally {
                finish(reason);
            }
        }
    }
}
