#!/usr/bin/env python3
"""AURA Sensor Lab, a local NDJSON logger and browser viewer (Python standard library)."""

from __future__ import annotations

import argparse
from collections import deque
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import http.client
import json
import math
import os
from pathlib import Path
import secrets
import subprocess
import sys
import threading
import time
from urllib.parse import parse_qs, urlsplit
import webbrowser

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from transport import (APP_HOME, DIRECT_HOSTS, Puck, adb_path, apk_path, choose_puck,
                       direct_hosts, run_direct, start_thread)
from dataset_pc import PcRecorder
from attitude import Attitude
from descriptions import ANDROID_FIELDS, VENDOR_FIELDS, describe
from puck_input import InputBridge
from puck_setup import ConnectionSetup


SCHEMA = "aura.sensor.v1"


def encode(event):
    return json.dumps(event, ensure_ascii=False, separators=(",", ":"), allow_nan=False) + "\n"


def enrich(event):
    if event.get("kind") != "sensor":
        return
    describe(event)
    if "fields" in event:
        return
    fields, unit = VENDOR_FIELDS.get(event.get("type"), ANDROID_FIELDS.get(event.get("type_id"), (None, None)))
    if fields:
        event.update(fields=fields, units=[unit] * len(fields))


class Channel:
    def __init__(self, sensor):
        self.definition = {"sensor": sensor, "name": sensor}
        self.values = []
        self.history = deque(maxlen=240)
        self.count = 0
        self.rate = 0
        self.rate_count = 0
        self.rate_start = None
        self.last = None
        self.latest = None
        self.clock = None
        self.device_origin = 0
        self.plot_origin = 0
        self.device_last = None

    def add(self, event, now):
        self.count += 1
        self.last = now
        self.values = event["values"]
        self.latest = event
        raw_time = event.get("device_time_ns")
        clock = event.get("clock") if raw_time is not None else "host_monotonic"
        timestamp = int(raw_time if raw_time is not None else event["host_monotonic_ns"])
        if clock != self.clock or self.device_last is None or timestamp < self.device_last:
            self.clock = clock
            self.device_origin, self.plot_origin = timestamp, now
            self.rate_start, self.rate_count, self.rate = timestamp, 0, 0
            self.history.clear()
        self.device_last = timestamp
        if self.rate_start is None:
            self.rate_start = timestamp
        elif timestamp - self.rate_start >= 1_000_000_000:
            self.rate = self.rate_count * 1_000_000_000 / (timestamp - self.rate_start)
            self.rate_count = 0
            self.rate_start = timestamp
        self.rate_count += 1
        plot_time = self.plot_origin + (timestamp - self.device_origin) * 1e-9
        if not self.history or plot_time - self.history[-1][0] >= .025:
            self.history.append((plot_time, self.values))

    def summary(self, now):
        return dict(self.definition, values=self.values, count=self.count,
                    hz=round(self.rate, 1) if self.last is not None and now - self.last < 2 else 0,
                    age_s=round(now - self.last, 2) if self.last is not None else None)


class Hub:
    def __init__(self, mode, halt, stdout=False, keep_recent=True):
        self.mode, self.halt = mode, halt
        self.started = time.monotonic()
        self.header = dict(kind="session", schema=SCHEMA, mode=mode, host_unix_ns=str(time.time_ns()))
        self.changed = threading.Condition()
        self.ring = deque(maxlen=16384 if keep_recent else 0)
        self.channels = {}
        self.index = 0
        self.file = None
        self.path = None
        self.sink = sys.stdout if stdout else None
        self.detail = "接続中"
        self.error = None
        self.last_flush = self.started
        self.last_sample = None
        self.attitude = Attitude()
        self.live = {}
        self.hand_seen = {}
        self.button_history = deque(maxlen=16)
        self.pressed = set()
        self.input_generation = 0
        if self.sink:
            self.sink.write(encode(self.header))

    def connection(self, mode, text):
        with self.changed:
            self.detail = text
        self.add(dict(kind="transport", source=mode, state="connected", detail=text))

    def add(self, event):
        now = time.monotonic()
        enrich(event)
        with self.changed:
            if self.halt.is_set():
                return
            self.index += 1
            event.update(schema=SCHEMA, index=self.index, host_unix_ns=str(time.time_ns()),
                         host_monotonic_ns=str(time.monotonic_ns()))
            sensor = event.get("sensor")
            kind = event.get("kind")
            self.attitude.observe(event, now)
            if kind in ("gps_status", "gps_fix", "gps_satellites", "battery_status", "input_inventory", "touch",
                        "input_gate", "hand_status", "hand_frame", "head_status", "head_pose"):
                if kind == "input_gate" and event.get("active") != self.live.get(kind, {}).get("active"):
                    self.input_generation += 1
                    self.live.pop("touch", None)
                    self.pressed.clear()
                self.live[kind] = event
                if kind == "hand_frame":
                    for side in ("left", "right"):
                        hand = event.get(side, {})
                        joints = hand.get("joints")
                        if hand.get("state") == "tracking" and joints:
                            self.hand_seen[side] = dict(joints=len(joints), host_unix_ns=event["host_unix_ns"])
            elif kind == "button":
                code = event["code"]
                key = (event["device"], code)
                if event["value"]:
                    self.pressed.add(key)
                else:
                    self.pressed.discard(key)
                if event["value"] != 2:
                    self.button_history.append(event)
            if sensor:
                channel = self.channels.setdefault(sensor, Channel(sensor))
                if kind == "sensor":
                    channel.definition = event
                elif kind == "sample":
                    channel.add(event, now)
                    self.last_sample = now
                elif kind == "sensor_removed":
                    channel.definition = dict(channel.definition, removed=True)
            try:
                line = encode(event)
                if self.sink:
                    self.sink.write(line)
                if self.file:
                    self.file.write(line)
                if now - self.last_flush >= .3:
                    if self.sink:
                        self.sink.flush()
                    if self.file:
                        self.file.flush()
                    self.last_flush = now
            except BrokenPipeError:
                self.sink = None
                self.halt.set()
                return
            except OSError as error:
                self.error = f"記録エラー: {error}"
                if self.file:
                    try:
                        self.file.close()
                    except OSError:
                        pass
                    self.file = None
            else:
                self.ring.append((self.index, line))
            self.changed.notify_all()

    def start_log(self, path):
        with self.changed:
            if self.file:
                raise ValueError("記録はすでに開始しています。")
            path = Path(path).resolve()
            path.parent.mkdir(parents=True, exist_ok=True)
            output = path.open("x", encoding="utf-8", newline="\n")
            try:
                output.write(encode(dict(self.header, recording_started_ns=str(time.time_ns()))))
                for channel in self.channels.values():
                    output.write(encode(dict(channel.definition, kind="sensor", snapshot=True)))
                for event in self.live.values():
                    output.write(encode(dict(event, snapshot=True)))
                output.flush()
            except OSError:
                output.close()
                raise
            self.file, self.path = output, path
            self.error = None
            return str(path)

    def stop_log(self):
        with self.changed:
            if self.file:
                try:
                    self.file.close()
                finally:
                    self.file = None
            return str(self.path) if self.path else None

    def status(self):
        now = time.monotonic()
        with self.changed:
            return dict(mode=self.mode, detail=self.detail, events=self.index,
                        recording=self.file is not None, path=str(self.path) if self.path else None,
                        sample_age_s=round(now - self.last_sample, 2) if self.last_sample is not None else None,
                        battery=self.live.get("battery_status"),
                        error=self.error, sensors=[channel.summary(now) for channel in self.channels.values()])

    def input_access(self):
        with self.changed:
            return self.input_generation, self.live.get("input_gate", {}).get("active", False)

    def telemetry(self):
        with self.changed:
            return dict(pose=self.attitude.status(time.monotonic()),
                        gps={name: self.live.get("gps_" + name) for name in ("fix", "status", "satellites")},
                        hands=dict(status=self.live.get("hand_status"), frame=self.live.get("hand_frame"),
                                   last_seen=self.hand_seen.copy()),
                        head=dict(status=self.live.get("head_status"), frame=self.live.get("head_pose")),
                        inputs=dict(active=self.live.get("input_gate", {}).get("active", False),
                                    inventory=self.live.get("input_inventory"), touch=self.live.get("touch"),
                                    buttons=list(self.button_history), pressed=sorted({key for _, key in self.pressed})))

    def series(self, sensor):
        with self.changed:
            channel = self.channels.get(sensor)
            return [] if channel is None else [(round(now - self.started, 4), values) for now, values in channel.history]

    def latest(self, sensor):
        with self.changed:
            channel = self.channels.get(sensor)
            return None if channel is None else channel.latest

    def definitions(self):
        with self.changed:
            sensors = [dict(channel.definition, kind="sensor", snapshot=True) for channel in self.channels.values()]
            return self.index, sensors + [dict(event, snapshot=True) for event in self.live.values()]

    def raw_lines(self, after):
        with self.changed:
            self.changed.wait_for(lambda: self.index >= after + 48 or self.halt.is_set(), timeout=.25)
            if self.halt.is_set():
                return after, ""
            if not self.ring or self.index == after:
                return after, "\n"
            lines = []
            first = self.ring[0][0]
            if first > after + 1:
                lines.append(encode(dict(kind="gap", schema=SCHEMA, reason="host_buffer_overrun",
                                         dropped=first - after - 1)))
            lines.extend(line for index, line in self.ring if index > after)
            return self.ring[-1][0], "".join(lines)


class Server(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, port, captures, depth_log):
        self.hub = self.puck = self.setup = self.dataset = None
        self.depth_log = depth_log
        self.captures = captures
        self.key = secrets.token_hex(16)
        self.html = (HERE / "index.html").read_bytes()
        self.attitude_js = (HERE / "attitude.js").read_bytes()
        super().__init__(("127.0.0.1", port), Request)

    def attach(self, hub, puck, cameras, gps, inputs, hands, head):
        self.puck, self.cameras = puck, cameras
        self.gps, self.inputs, self.hands, self.head = gps, inputs, hands, head
        self.hub = hub
        self.dataset = PcRecorder(puck,self.captures) if puck else None


class Request(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def send(self, code, data=b"", content_type="application/json", headers=()):
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "DENY")
        for name, value in headers:
            self.send_header(name, value)
        self.end_headers()
        if data:
            self.wfile.write(data)

    def send_json(self, code, data):
        self.send(code, encode(data).encode("utf-8"))

    def allowed(self):
        key = self.headers.get("X-Viewer-Key", "")
        return secrets.compare_digest(key.encode("utf-8"), self.server.key.encode("ascii"))

    def do_GET(self):
        target = urlsplit(self.path)
        hub = self.server.hub
        try:
            if target.path == "/":
                if hub is None and self.server.setup:
                    self.send(302, headers=(("Location", "/setup"),))
                else:
                    self.send(200, self.server.html, "text/html; charset=utf-8")
            elif target.path == "/setup" and self.server.setup:
                self.send(200, self.server.setup_html, "text/html; charset=utf-8")
            elif target.path == "/attitude.js":
                self.send(200, self.server.attitude_js, "application/javascript; charset=utf-8")
            elif target.path in ("/gps.js", "/recording.js", "/leaflet/leaflet.js", "/leaflet/leaflet.css"):
                asset = HERE / "web" / target.path.lstrip("/")
                mime = "text/css" if asset.suffix == ".css" else "application/javascript"
                self.send(200, asset.read_bytes(), mime + "; charset=utf-8")
            elif not self.allowed():
                self.send(403)
            elif target.path == "/api/setup" and self.server.setup:
                self.send_json(200, self.server.setup.snapshot())
            elif hub is None:
                self.send(404)
            elif target.path == "/api/status":
                self.send_json(200, dict(hub.status(), cameras=self.server.cameras, depth_log=self.server.depth_log,
                                         gps=self.server.gps, inputs=self.server.inputs, hands=self.server.hands,
                                         head=self.server.head))
            elif target.path in ("/api/dataset/status","/api/dataset/options") and self.server.dataset:
                try:
                    data = self.server.dataset.status() if target.path.endswith("status") else self.server.dataset.remote("/dataset/options")
                    if target.path.endswith("options"):
                        data["root"]=str(self.server.captures)
                        data["cameras_enabled"]=self.server.cameras
                    self.send_json(200,data)
                except (OSError, ValueError, http.client.HTTPException) as error:
                    self.send_json(503,{"error":str(error)})
            elif target.path == "/api/telemetry":
                self.send_json(200, hub.telemetry())
            elif target.path == "/api/series":
                sensor = parse_qs(target.query).get("sensor", [""])[0]
                self.send_json(200, hub.series(sensor))
            elif target.path == "/api/latest":
                sensor = parse_qs(target.query).get("sensor", [""])[0]
                self.send_json(200, hub.latest(sensor))
            elif target.path == "/api/raw":
                self.raw()
            elif target.path in ("/api/camera/status", "/api/camera/rgb", "/api/camera/depth"):
                self.camera(target.path, parse_qs(target.query))
            else:
                self.send(404)
        except (ConnectionError, OSError):
            pass

    def do_POST(self):
        hub = self.server.hub
        if not self.allowed():
            self.send(403)
            return
        try:
            if self.server.setup and self.path in ("/api/setup/glasses", "/api/setup/puck",
                                                   "/api/setup/prepare", "/api/setup/install", "/api/setup/viewer"):
                self.server.setup.submit(self.path.rsplit("/", 1)[1])
                self.send(202)
            elif hub is None:
                self.send(404)
            elif urlsplit(self.path).path in ("/api/dataset/start","/api/dataset/stop") and self.server.dataset:
                try:
                    if urlsplit(self.path).path.endswith("start"):
                        settings=json.loads(parse_qs(urlsplit(self.path).query)["settings"][0])
                        if not isinstance(settings,dict):
                            raise ValueError("Invalid dataset settings")
                        if not self.server.cameras and (settings.get("rgb",True) or settings.get("depth",True)):
                            raise ValueError("Cameras are disabled for this PC session")
                        state=self.server.dataset.start(settings)
                    else:
                        state=self.server.dataset.stop(parse_qs(urlsplit(self.path).query).get("id",[None])[0])
                    self.send_json(200,state)
                except (OSError, KeyError, ValueError, http.client.HTTPException) as error:
                    self.send_json(400,{"error":str(error)})
            elif self.path == "/api/record/start":
                stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S.%fZ")
                path = self.server.captures / f"aura-{hub.mode}-{stamp}.jsonl"
                self.send_json(200, {"path": hub.start_log(path)})
            elif self.path == "/api/record/stop":
                self.send_json(200, {"path": hub.stop_log()})
            elif self.path == "/api/xr/focus" and self.server.puck and (self.server.head or self.server.hands):
                self.server.puck.focus()
                self.send(204)
            elif self.path == "/api/camera/restart-depth" and self.server.puck and self.server.cameras:
                conn, response = self.server.puck.request("/restart-depth", method="POST")
                try:
                    self.send(response.status)
                finally:
                    conn.close()
            else:
                self.send(404)
        except (ValueError, OSError, http.client.HTTPException, subprocess.SubprocessError) as error:
            self.send_json(409, {"error": str(error)})

    def raw(self):
        hub = self.server.hub
        self.send_response(200)
        self.send_header("Content-Type", "application/x-ndjson; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self.end_headers()
        self.connection.settimeout(3)
        after, definitions = hub.definitions()
        for item in [hub.header, *definitions]:
            self.wfile.write(encode(item).encode("utf-8"))
        try:
            while not hub.halt.is_set():
                after, payload = hub.raw_lines(after)
                self.wfile.write(payload.encode("utf-8"))
                self.wfile.flush()
        finally:
            self.close_connection = True

    def camera(self, path, query):
        puck = self.server.puck
        if puck is None or not self.server.cameras:
            self.send(404)
            return
        port = str(puck.port)
        previous = query.get("after", ["0"])[0]
        if query.get("bridge", [None])[0] != port or not previous.isdecimal() or len(previous) > 16:
            previous = "0"
        try:
            upstream, response = puck.request("/" + path.rsplit("/", 1)[1], {"X-Frame-After": previous})
            try:
                data = response.read()
                headers = [("X-Bridge", port)]
                sequence = response.getheader("X-Frame-Sequence")
                if sequence:
                    headers.append(("X-Frame-Sequence", sequence))
                self.send(response.status, data, response.getheader("Content-Type", "application/json"), headers)
            finally:
                upstream.close()
        except (OSError, http.client.HTTPException):
            self.send(503)


def arguments():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=("auto", "glasses", "puck"), default="auto")
    parser.add_argument("--host", help="グラスのUSB Ethernet IP")
    parser.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL"), help="ADB端末のシリアル")
    parser.add_argument("--apk", help="Puck用APKへのパス")
    parser.add_argument("--setup-puck", action="store_true", help="Puckの接続とAPKを準備する画面を開く")
    parser.add_argument("--stdout", action="store_true", help="ブラウザを起動せず標準出力にJSONL")
    parser.add_argument("--log", type=Path, help="起動時にJSONLへ記録（新規ファイル）")
    parser.add_argument("--captures", type=Path, default=APP_HOME / "captures", help="ビューアからの記録先")
    parser.add_argument("--depth", action="store_true", help="深度の元のDEPTH16をBase64でログに含める")
    parser.add_argument("--no-camera", action="store_true", help="PuckでRGB・深度カメラを開かない")
    parser.add_argument("--no-gps", action="store_true", help="Puckの位置と衛星情報を取得しない")
    parser.add_argument("--no-input", action="store_true", help="Puckのタッチパッドとボタンを取得しない")
    parser.add_argument("--no-hands", action="store_true", help="Puck経由の手のトラッキングを取得しない")
    parser.add_argument("--no-6dof", action="store_true", help="Puck経由のグラスの6DoF姿勢を取得しない")
    parser.add_argument("--port", type=int, default=0, help="ローカルビューアのポート（既定は空きポート）")
    parser.add_argument("--no-open", action="store_true", help="ブラウザを自動で開かない")
    parser.add_argument("--duration", type=float, help="指定した秒数で終了する")
    args = parser.parse_args()
    if args.depth and args.no_camera:
        parser.error("--depth と --no-camera は同時に指定できません。")
    if args.depth and (args.mode == "glasses" or args.host):
        parser.error("--depth はPuck接続で使用してください。")
    if args.setup_puck and (args.stdout or args.mode == "glasses" or args.host):
        parser.error("--setup-puck は --stdout、--mode glasses、--host と同時に使えません。")
    if args.duration is not None and (not math.isfinite(args.duration) or args.duration <= 0):
        parser.error("--duration は正の秒数を指定してください。")
    return args


class SetupRequired(RuntimeError):
    pass


def can_open_setup(args):
    return not args.stdout and args.duration is None and args.log is None


def resolve_connection(args, mode, hosts):
    if mode != "puck":
        host = direct_hosts(hosts)
        if host:
            return "glasses", host, None, None
        if mode == "glasses":
            raise SetupRequired("グラスのUSB Ethernetを待っています。USB-C接続とIP設定を確認してください。")
    interactive = can_open_setup(args)
    adb = adb_path(download=mode == "puck" and not interactive)
    try:
        serial = choose_puck(adb, args.serial)
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        if interactive:
            raise SetupRequired(str(error)) from error
        raise
    if serial:
        return "puck", None, adb, serial
    if mode == "puck":
        raise SetupRequired("Puckを認識できません。USBデバッグを有効にして、Puck上でMac/PCを許可してください。")
    if not adb and not interactive:
        adb = adb_path(download=True)
        serial = choose_puck(adb, args.serial)
        if serial:
            return "puck", None, adb, serial
    raise SetupRequired("接続を検出できません。Puckは --mode puck、グラス直挿しは --mode glasses を指定できます。")


def main():
    if sys.argv[1:2] == ["dataset"]:
        from dataset_tool import main as dataset_main
        try:
            return dataset_main(sys.argv[2:])
        except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
            print(f"Dataset: {error}",file=sys.stderr)
            return 1
    args = arguments()
    if args.stdout and hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", newline="\n")
    halt = threading.Event()
    puck = None
    input_bridge = None
    hub = None
    server = None
    threads = []

    def start_capture(mode, host, adb, serial):
        nonlocal hub, puck, input_bridge
        if args.depth and mode != "puck":
            raise RuntimeError("深度はPuck USB接続で利用できます。")
        cameras = mode == "puck" and not args.no_camera and (not args.stdout or args.depth)
        gps = mode == "puck" and not args.no_gps
        inputs = mode == "puck" and not args.no_input
        hands = mode == "puck" and not args.no_hands
        head = mode == "puck" and not args.no_6dof
        next_hub = Hub(mode, halt, stdout=args.stdout, keep_recent=not args.stdout)
        next_puck = None
        try:
            if mode == "puck":
                next_puck = Puck(adb, serial, apk_path(args.apk), cameras, gps, hands, head, next_hub, halt)
                next_puck.open()
            if halt.is_set():
                raise RuntimeError("起動がキャンセルされました。")
            if args.log:
                next_hub.start_log(args.log)
        except Exception:
            if next_puck is not None:
                next_puck.close()
            raise
        hub, puck = next_hub, next_puck
        if puck is not None:
            threads.append(start_thread("Puck sensors", puck.receive))
            if args.depth:
                threads.append(start_thread("Puck depth", puck.depth_to_log))
            if inputs:
                input_bridge = InputBridge(puck, hub, halt)
                threads.append(start_thread("Puck physical controls", input_bridge.run))
        else:
            threads.extend(run_direct(host, hub, halt))
        if server is not None:
            server.attach(hub, puck, cameras, gps, inputs, hands, head)

    try:
        if not args.stdout:
            server = Server(args.port, args.captures, args.depth)
        setup = args.setup_puck
        mode = args.mode
        if args.depth or setup:
            mode = "puck"
        elif args.host and mode == "auto":
            mode = "glasses"
        hosts = (args.host,) if args.host else DIRECT_HOSTS
        setup_error = None
        if not setup:
            try:
                connection = resolve_connection(args, mode, hosts)
            except SetupRequired:
                if not can_open_setup(args):
                    raise
                setup = True
            else:
                try:
                    start_capture(*connection)
                except (RuntimeError, OSError, subprocess.SubprocessError) as error:
                    if connection[0] != "puck" or not can_open_setup(args):
                        raise
                    setup, mode, setup_error = True, "puck", str(error)
        if setup:
            server.setup_html = (HERE / "setup.html").read_bytes()
            server.setup = ConnectionSetup(mode, hosts, args.serial, args.apk, halt, start_capture,
                                           allow_glasses=not args.depth, allow_puck=mode != "glasses")
            server.setup.update(error=setup_error)
            threads.append(start_thread("Connection setup", server.setup.run))
        if args.duration:
            deadline = time.monotonic() + args.duration
        if server is not None:
            threads.append(start_thread("Sensor Lab browser", server.serve_forever))
            page = "/setup" if setup else "/"
            url = f"http://127.0.0.1:{server.server_port}{page}#{server.key}"
            print(url, flush=True)
            if not args.no_open:
                if sys.platform == "darwin":
                    opened = subprocess.run(["/usr/bin/open", url], capture_output=True, check=False)
                    if opened.returncode != 0:
                        subprocess.run(["/usr/bin/open", "-a", "Safari", url], capture_output=True, check=False)
                else:
                    webbrowser.open(url)
        while not halt.wait(.1):
            if args.duration and time.monotonic() >= deadline:
                break
    except KeyboardInterrupt:
        pass
    except (RuntimeError, ValueError, OSError, subprocess.SubprocessError) as error:
        detail = getattr(error, "stderr", "") or ""
        print(f"Sensor Lab: {error}\n{detail.strip()}".rstrip(), file=sys.stderr)
        return 1
    finally:
        halt.set()
        if server is not None and any(thread.name == "Sensor Lab browser" for thread in threads):
            server.shutdown()
        if server is not None:
            if server.dataset and server.dataset.status()["active"]:
                try:
                    server.dataset.stop()
                except (OSError, http.client.HTTPException):
                    pass
            server.server_close()
        if input_bridge is not None:
            input_bridge.close()
        for thread in threads:
            thread.join(timeout=3.5)
        if puck is not None:
            puck.close()
        if hub is not None:
            hub.stop_log()
            if hub.sink is not None:
                try:
                    hub.sink.flush()
                except BrokenPipeError:
                    pass
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
