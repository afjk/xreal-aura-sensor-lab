package dev.aura.liveviewer;

import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

final class FrameServer implements AutoCloseable {
    private final ServerSocket listener;
    private final ExecutorService workers = Executors.newFixedThreadPool(6);
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final DatasetRecorder recorder;
    private final String key;
    private final byte[] html;
    private final CameraFeed rgb;
    private final CameraFeed depth;
    private final SensorFeed sensors;
    private final Runnable restartDepth;
    private final Runnable stop;

    FrameServer(int port, String key, byte[] html, CameraFeed rgb, CameraFeed depth, SensorFeed sensors,
            Runnable restartDepth,
            Runnable stop,
            DatasetRecorder recorder)
            throws IOException {
        this.recorder = recorder;
        this.key = key;
        this.html = html;
        this.rgb = rgb;
        this.depth = depth;
        this.sensors = sensors;
        this.restartDepth = restartDepth;
        this.stop = stop;
        listener = new ServerSocket();
        try {
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 12);
        } catch (IOException error) {
            listener.close();
            workers.shutdownNow();
            throw error;
        }
        new Thread(this::accept, "AURA USB viewer").start();
    }

    private void accept() {
        while (!listener.isClosed()) {
            try {
                var socket = listener.accept();
                clients.add(socket);
                try {
                    workers.execute(() -> handle(socket));
                } catch (RejectedExecutionException error) {
                    clients.remove(socket);
                    socket.close();
                }
            } catch (IOException error) {
                if (!listener.isClosed()) Log.e(ViewerActivity.TAG, "USB viewer connection", error);
            }
        }
    }

    private void handle(Socket socket) {
        try (socket) {
            socket.setSoTimeout(2500);
            socket.setTcpNoDelay(true);
            var input = new BufferedInputStream(socket.getInputStream());
            String[] request = readLine(input).split(" ");
            if (request.length != 3) return;
            boolean authorized = false;
            long after = 0;
            long sensorAfter = -1;
            for (int count = 0; count < 60; count++) {
                String header = readLine(input);
                if (header.isEmpty()) break;
                int separator = header.indexOf(':');
                if (separator < 1) continue;
                String name = header.substring(0, separator).toLowerCase(Locale.ROOT);
                String value = header.substring(separator + 1).trim();
                if (name.equals("x-viewer-key")) authorized = key.equals(value);
                if (name.equals("x-frame-after")) after = Long.parseLong(value);
                if (name.equals("x-sensor-after")) sensorAfter = Long.parseLong(value);
            }

            var output = socket.getOutputStream();
            String method = request[0];
            String path = request[1];
            if (method.equals("GET") && path.equals("/")) {
                respond(output, "200 OK", "text/html; charset=utf-8", "", html);
                return;
            }
            if (!authorized) {
                respond(output, "403 Forbidden", "text/plain", "", new byte[0]);
                return;
            }
            if (method.equals("GET") && path.equals("/dataset/options")) {
                datasetJson(output, recorder.options());
            } else if (method.equals("GET") && path.equals("/dataset/clock")) {
                datasetJson(output, DatasetRecorder.clock());
            } else if (method.equals("POST") && path.startsWith("/dataset/stop?id=")) {
                recorder.stop(android.net.Uri.parse(path).getQueryParameter("id"), null);
                datasetJson(output, recorder.status());
            } else if (method.equals("POST") && path.startsWith("/dataset/stream?")) {
                DatasetRecorder.Run run;
                try {
                    var settings =
                            new JSONObject(
                                    android.net.Uri.parse(path).getQueryParameter("settings"));
                    run = recorder.prepare(settings, false);
                } catch (Exception e) {
                    respond(
                            output,
                            "400 Bad Request",
                            "text/plain",
                            "",
                            e.toString().getBytes(StandardCharsets.UTF_8));
                    return;
                }
                try {
                    output.write(
                            "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
                                    .getBytes(StandardCharsets.US_ASCII));
                    output.flush();
                    run.write(new CaptureSink.Usb(output));
                } finally {
                    run.finish("USB stream closed");
                }
            } else if (method.equals("GET") && path.equals("/sensors") && sensors != null) {
                streamSensors(output, sensorAfter);
            } else if (method.equals("GET") && path.equals("/status")) {
                var data = new JSONObject().put("rgb", rgb.status()).put("depth", depth.status());
                respond(output, "200 OK", "application/json", "",
                        data.toString().getBytes(StandardCharsets.UTF_8));
            } else if (method.equals("GET") && (path.equals("/rgb") || path.equals("/depth")
                    || path.equals("/depth-raw"))) {
                var feed = path.equals("/rgb") ? rgb : depth;
                var frame = feed.awaitFrame(after);
                boolean raw = path.equals("/depth-raw");
                if (frame == null || (raw && frame.rawDepth() == null)) {
                    respond(output, "204 No Content", "image/jpeg", "", new byte[0]);
                } else {
                    String extra = "X-Frame-Sequence: " + frame.sequence() + "\r\n"
                            + "X-Device-Time-Ns: " + frame.timestampNs() + "\r\n"
                            + "X-Width: " + feed.width + "\r\nX-Height: " + feed.height + "\r\n";
                    respond(output, "200 OK", raw ? "application/octet-stream" : "image/jpeg",
                            extra, raw ? frame.rawDepth() : frame.jpeg());
                }
            } else if (method.equals("POST") && path.equals("/restart-depth")) {
                respond(output, "204 No Content", "text/plain", "", new byte[0]);
                restartDepth.run();
            } else if (method.equals("POST") && path.equals("/stop")) {
                respond(output, "204 No Content", "text/plain", "", new byte[0]);
                stop.run();
            } else {
                respond(output, "404 Not Found", "text/plain", "", new byte[0]);
            }
        } catch (IOException | NumberFormatException ignored) {
            // Browser navigation and interrupted USB connections can close an active request.
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (JSONException error) {
            Log.w(ViewerActivity.TAG, "Could not report camera status", error);
        } finally {
            clients.remove(socket);
        }
    }

    private void streamSensors(OutputStream output, long after)
            throws IOException, InterruptedException {
        output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\n"
                + "Cache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        var snapshot = sensors.snapshot();
        var pending = new StringBuilder();
        for (String definition : snapshot.definitions()) pending.append(definition).append('\n');
        after = after < 0 || after > snapshot.last() ? snapshot.last() : after;
        while (true) {
            var batch = sensors.await(after);
            if (batch == null) return;
            if (batch.first() > after + 1) {
                pending.append("{\"kind\":\"gap\",\"reason\":\"puck_buffer_overrun\",\"dropped\":")
                        .append(batch.first() - after - 1).append("}\n");
            }
            for (String line : batch.lines()) pending.append(line).append('\n');
            if (pending.length() == 0) pending.append('\n');
            output.write(pending.toString().getBytes(StandardCharsets.UTF_8));
            output.flush();
            pending.setLength(0);
            after = batch.next() - 1;
        }
    }

    private static void datasetJson(OutputStream out, JSONObject value) throws IOException {
        respond(
                out,
                "200 OK",
                "application/json",
                "",
                value.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String readLine(BufferedInputStream input) throws IOException {
        var bytes = new ByteArrayOutputStream();
        for (int next; (next = input.read()) >= 0 && next != '\n'; ) {
            if (bytes.size() >= 65536) throw new IOException("HTTP header too long");
            if (next != '\r') bytes.write(next);
        }
        return bytes.toString(StandardCharsets.US_ASCII.name());
    }

    private static void respond(OutputStream output, String code, String type, String extra, byte[] body)
            throws IOException {
        String headers = "HTTP/1.1 " + code + "\r\nContent-Type: " + type + "\r\n"
                + "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n"
                + "Content-Security-Policy: default-src 'self'; script-src 'unsafe-inline'; "
                + "style-src 'unsafe-inline'; frame-ancestors 'none'\r\n"
                + "X-Content-Type-Options: nosniff\r\nConnection: close\r\n" + extra;
        if (!code.startsWith("204")) headers += "Content-Length: " + body.length + "\r\n";
        output.write((headers + "\r\n").getBytes(StandardCharsets.US_ASCII));
        output.write(body);
        output.flush();
    }

    @Override
    public void close() {
        try {
            listener.close();
        } catch (IOException ignored) {
        }
        workers.shutdownNow();
        for (Socket socket : clients) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }
}
