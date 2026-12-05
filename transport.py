"""USB Ethernet and Android Debug Bridge transports for Sensor Lab."""

from __future__ import annotations

import base64
import hashlib
import http.client
import json
import math
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
from urllib.request import urlopen
import zipfile


HERE = Path(__file__).resolve().parent
APP_HOME = Path(sys.executable).resolve().parent if getattr(sys, "frozen", False) else HERE
from aura_imu import parse_body


DIRECT_HOSTS = ("169.254.2.1", "169.254.1.1")
USB_STREAMS = {
    52998: (b"\x28\x36", 128, "imu_main", "Main IMU", 1000),
    52992: (b"\x28\x36", 128, "imu_aux", "Second IMU", 1000),
    52994: (b"\x28\x36", 128, "magnetometer", "Magnetometer", 400),
    52996: (b"\x27\x31", 32, "timing", "Timing counter", 120),
    52991: (b"\x28\x41", 64, "status", "Status words", 16),
}
APK_NAME = "AuraLiveViewer.apk"
DEV_APK_NAME = "AuraLiveViewer-debug.apk"
APP_ID = "dev.aura.liveviewer"
DEVICE_PORT = 18766
ADB_ROOT = APP_HOME / ".tools"


def regular_float(value):
    return value if math.isfinite(value) else None


def direct_hosts(hosts):
    for host in hosts:
        try:
            with socket.create_connection((host, 52998), timeout=0.65):
                return host
        except OSError:
            continue
    return None


def usb_packets(sock, magic, length, halt):
    prefix = magic + struct.pack(">I", length)
    buffer = bytearray()
    while not halt.is_set():
        chunk = sock.recv(65536)
        if not chunk:
            raise ConnectionError("AURA closed the USB stream")
        buffer.extend(chunk)
        cursor = 0
        while len(buffer) - cursor >= len(prefix):
            at = buffer.find(prefix, cursor)
            if at < 0:
                cursor = len(buffer) - len(prefix) + 1
                break
            end = at + len(prefix) + length
            if end > len(buffer):
                cursor = at
                break
            yield bytes(buffer[at + len(prefix):end])
            cursor = end
        del buffer[:cursor]


def describe_usb(port):
    _, _, channel, name, rate = USB_STREAMS[port]
    if port in (52998, 52992):
        fields = ["gx", "gy", "gz", "ax", "ay", "az", "temperature"]
        units = ["rad/s"] * 3 + ["m/s²"] * 3 + ["°C"]
    elif port == 52994:
        fields, units = ["mx", "my", "mz"], [None] * 3
    elif port == 52996:
        fields, units = ["counter"], [None]
    else:
        fields, units = [f"word_{offset}" for offset in range(24, 64, 4)], [None] * 10
    return dict(kind="sensor", sensor=f"glasses/usb/{channel}", source="glasses", name=name,
                fields=fields, units=units, nominal_hz=rate, port=port, transport="usb_ethernet")


def usb_event(port, packet):
    magic, _, channel, _, _ = USB_STREAMS[port]
    record = dict(kind="sample", sensor=f"glasses/usb/{channel}", source="glasses",
                  transport="usb_ethernet", clock="aura_device", port=port,
                  raw_hex=(magic + struct.pack(">I", len(packet)) + packet).hex())
    if port in (52998, 52992, 52994):
        sample = parse_body(packet)
        values = sample.mag if port == 52994 else (*sample.gyro, *sample.accel, sample.temperature)
        record.update(device_time_ns=str(sample.t_ns), frame_id=sample.frame_id,
                      report_type=sample.report_type, imu_id=sample.imu_id,
                      values=[regular_float(value) for value in values])
    else:
        timestamp, frame_id = struct.unpack_from("<QI", packet, 8)
        values = [frame_id] if port == 52996 else list(struct.unpack_from("<10I", packet, 24))
        # Status starts with an all-ones header before the first actual status packet.
        record.update(device_time_ns=str(timestamp) if 0 < timestamp < 2**63 else None,
                      frame_id=frame_id, values=values)
    return record


def run_direct(hosts, hub, halt):
    host = direct_hosts(hosts)
    if host is None:
        raise RuntimeError("AURA USB Ethernet が見つかりません。接続とIP設定を確認してください。")
    hub.connection("glasses", f"USB Ethernet {host}")

    def receive(port):
        magic, size, _, _, _ = USB_STREAMS[port]
        hub.add(describe_usb(port))
        while not halt.is_set():
            try:
                with socket.create_connection((host, port), timeout=1.8) as sock:
                    for packet in usb_packets(sock, magic, size, halt):
                        hub.add(usb_event(port, packet))
            except OSError as error:
                if not halt.is_set():
                    hub.add(dict(kind="transport", source="glasses", port=port, state="retrying",
                                 detail=str(error)))
                    halt.wait(1.4)

    return [start_thread(f"USB {port}", receive, port) for port in USB_STREAMS]


def start_thread(name, target, *args):
    thread = threading.Thread(name=name, target=target, args=args, daemon=True)
    thread.start()
    return thread


def adb_path(download=False):
    name = "adb.exe" if os.name == "nt" else "adb"
    found = shutil.which(name)
    if found:
        return found
    for candidate in (APP_HOME / "platform-tools" / name, ADB_ROOT / "platform-tools" / name):
        if candidate.is_file():
            return str(candidate)
    if not download:
        return None
    system = "windows" if os.name == "nt" else "darwin" if sys.platform == "darwin" else None
    if not system:
        raise RuntimeError("ADBをPATHに追加してください。")
    ADB_ROOT.mkdir(exist_ok=True)
    print("Google公式のADBを初回ダウンロードしています。", file=sys.stderr)
    url = f"https://dl.google.com/android/repository/platform-tools-latest-{system}.zip"
    with tempfile.TemporaryDirectory(dir=ADB_ROOT) as temp:
        staging = Path(temp)
        download_file = staging / "tools.zip"
        if system == "darwin":
            subprocess.run(["/usr/bin/curl", "-fLsS", "--max-time", "60", url, "-o", str(download_file)],
                           capture_output=True, text=True, timeout=65, check=True)
        else:
            with urlopen(url, timeout=40) as response, download_file.open("wb") as output:
                shutil.copyfileobj(response, output)
        with zipfile.ZipFile(download_file) as archive:
            # Only use the top-level ADB executable and its Windows DLLs.
            needed = [name] + (["AdbWinApi.dll", "AdbWinUsbApi.dll"] if system == "windows" else [])
            tools = staging / "platform-tools"
            tools.mkdir()
            for filename in needed:
                (tools / filename).write_bytes(archive.read(f"platform-tools/{filename}"))
            if os.name != "nt":
                (tools / name).chmod(0o755)
            try:
                tools.rename(ADB_ROOT / "platform-tools")
            except OSError:
                if not (ADB_ROOT / "platform-tools" / name).is_file():
                    raise
    return str(ADB_ROOT / "platform-tools" / name)


def adb_call(executable, *args, serial=None, timeout=12, check=True):
    command = [executable, *(["-s", serial] if serial else []), *args]
    return subprocess.run(command, capture_output=True, text=True, encoding="utf-8", errors="replace",
                          timeout=timeout, check=check).stdout.strip()


def adb_devices(executable):
    lines = adb_call(executable, "devices", "-l").splitlines()
    return [row for line in lines if len(row := line.split()) >= 2 and not line.startswith("List of devices")]


def choose_puck(executable, requested=None, rows=None):
    if not executable:
        return None
    if rows is None:
        rows = adb_devices(executable)
    if requested:
        for row in rows:
            if row[0] == requested and row[1] == "device":
                device = adb_call(executable, "shell", "getprop", "ro.product.device", serial=requested)
                if device != "axrpuck":
                    raise RuntimeError("指定されたADB端末はAURA Compute Puckではありません。")
                return requested
        return None
    pucks = [row[0] for row in rows if row[1] == "device" and "device:axrpuck" in row]
    if len(pucks) > 1:
        raise RuntimeError("Puckが複数あります。--serial で指定してください。")
    return pucks[0] if pucks else None


def apk_path(override=None):
    candidates = [Path(override)] if override else [
        APP_HOME / APK_NAME,
        APP_HOME / DEV_APK_NAME,
        HERE / "puck_live_viewer" / "build" / "outputs" / "apk" / "debug" / DEV_APK_NAME,
    ]
    for candidate in candidates:
        if candidate.is_file():
            return candidate.resolve()
    raise RuntimeError("Puck用APKがありません。配布ZIPを使うか、READMEの手順でビルドしてください。")


def puck_apk_state(adb, serial, digest):
    listing = adb_call(adb, "shell", "pm", "path", APP_ID, serial=serial, check=False)
    entry = next((line[8:] for line in listing.splitlines() if line.startswith("package:")), "")
    if not entry:
        return "missing"
    if not re.fullmatch(r"/data/app/[a-zA-Z0-9_.~/=+\-]+/base\.apk", entry):
        raise RuntimeError("Puck上のアプリのパスを確認できません。")
    result = adb_call(adb, "shell", "sha256sum", entry, serial=serial, check=False)
    return "current" if result.startswith(digest + " ") else "outdated"


def install_puck_apk(adb, serial, apk, digest=None):
    digest = digest or hashlib.sha256(apk.read_bytes()).hexdigest()
    if puck_apk_state(adb, serial, digest) == "current":
        return False
    try:
        adb_call(adb, "install", "--no-streaming", "-r", str(apk), serial=serial, timeout=75)
    except subprocess.SubprocessError as error:
        # PackageManager may have committed the install before ADB lost the reply.
        if puck_apk_state(adb, serial, digest) == "current":
            return True
        detail = (getattr(error, "stderr", None) or getattr(error, "stdout", None) or "")
        if not isinstance(detail, str):
            detail = detail.decode("utf-8", errors="replace")
        if "INSTALL_FAILED_UPDATE_INCOMPATIBLE" in detail:
            raise RuntimeError("PuckのAURA Live Viewerは署名が異なるため更新できません。") from error
        raise RuntimeError("APKをインストールできません。PuckのUSB接続と空き容量を確認してください。"
                           + ("\n" + detail.strip() if detail.strip() else "")) from error
    if puck_apk_state(adb, serial, digest) != "current":
        raise RuntimeError("インストール後のAPKを確認できませんでした。")
    return True


class Puck:
    def __init__(self, adb, serial, apk, cameras, gps, hands, head, hub, halt):
        self.adb, self.serial, self.apk = adb, serial, apk
        self.cameras, self.hub, self.halt = cameras, hub, halt
        self.gps = gps
        self.hands = hands
        self.head = head
        self.key = secrets.token_hex(16)
        self.port = None

    def call(self, *args, **kwargs):
        return adb_call(self.adb, *args, serial=self.serial, **kwargs)

    def open(self):
        install_puck_apk(self.adb, self.serial, self.apk)
        if self.cameras:
            self.call("shell", "pm", "grant", APP_ID, "android.permission.CAMERA")
        if self.gps:
            self.call("shell", "pm", "grant", APP_ID, "android.permission.ACCESS_COARSE_LOCATION")
            self.call("shell", "pm", "grant", APP_ID, "android.permission.ACCESS_FINE_LOCATION")
        if self.hands:
            self.call("shell", "pm", "grant", APP_ID, "android.permission.HAND_TRACKING")
        if self.head:
            self.call("shell", "pm", "grant", APP_ID, "android.permission.HEAD_TRACKING")
        try:
            self.connect()
        except Exception:
            self.close()
            raise

    def connect(self):
        if self.port is not None:
            self.call("forward", "--remove", f"tcp:{self.port}", check=False)
        self.port = int(self.call("forward", "--no-rebind", "tcp:0", f"tcp:{DEVICE_PORT}"))
        self.call("shell", "am", "force-stop", APP_ID)
        self.focus()
        self.hub.connection("puck", "USB · ADB")

    def focus(self):
        # Reuse the existing activity and sensor stream when returning from XR Home.
        message = "Puckでビューアを開けませんでした。USB接続とロック状態を確認してください。"
        try:
            result = self.call("shell", "am", "start", "-W", "-f", "0x20020000", "-n", f"{APP_ID}/.ViewerActivity",
                               "--es", "key", self.key, "--ez", "sensors", "true", "--ez", "cameras", str(self.cameras).lower(),
                               "--ez", "gps", str(self.gps).lower(), "--ez", "hands", str(self.hands).lower(),
                               "--ez", "head_pose", str(self.head).lower())
        except subprocess.SubprocessError as error:
            raise OSError(message) from error
        if "Status: ok" not in result:
            raise OSError(message)

    def request(self, path, headers=None, method="GET"):
        port = self.port
        if port is None:
            raise ConnectionError("Puck is not connected")
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
        try:
            conn.request(method, path, headers={"X-Viewer-Key": self.key, **(headers or {})})
            return conn, conn.getresponse()
        except Exception:
            conn.close()
            raise

    def receive(self):
        attempts = 0
        last = None
        while not self.halt.is_set():
            try:
                headers = {} if last is None else {"X-Sensor-After": str(last)}
                conn, response = self.request("/sensors", headers)
                try:
                    if response.status != 200:
                        raise ConnectionError(f"Puck returned HTTP {response.status}")
                    attempts = 0
                    while not self.halt.is_set():
                        line = response.readline(65536)
                        if not line:
                            raise ConnectionError("Puck sensor connection closed")
                        if line == b"\n":
                            continue
                        event = json.loads(line)
                        last = event.get("transport_seq", last)
                        self.hub.add(dict(event, transport="adb"))
                finally:
                    conn.close()
            except (OSError, http.client.HTTPException, ValueError) as error:
                if self.halt.is_set():
                    break
                self.hub.add(dict(kind="transport", source="puck", state="retrying", detail=str(error)))
                attempts += 1
                if attempts >= 4:
                    try:
                        self.connect()
                        last = None
                        attempts = 0
                    except (OSError, subprocess.SubprocessError, ValueError):
                        pass
                self.halt.wait(1)

    def depth_to_log(self):
        source_port = None
        after = 0
        while not self.halt.is_set():
            if source_port != self.port:
                source_port, after = self.port, 0
            try:
                conn, response = self.request("/depth-raw", {"X-Frame-After": str(after)})
                try:
                    if response.status == 204:
                        continue
                    if response.status != 200:
                        raise ConnectionError(f"Depth returned HTTP {response.status}")
                    frame = response.read()
                    sequence = int(response.getheader("X-Frame-Sequence"))
                    width, height = (int(response.getheader(f"X-{axis}")) for axis in ("Width", "Height"))
                    if len(frame) != width * height * 2:
                        raise ValueError("Invalid DEPTH16 frame length")
                    dropped = max(0, sequence - after - 1) if after else 0
                    after = sequence
                    self.hub.add(dict(kind="depth_frame", source="glasses", transport="adb",
                                      camera_id="11", frame_id=sequence, skipped_frames=dropped,
                                      device_time_ns=response.getheader("X-Device-Time-Ns"),
                                      clock="android_camera_timestamp", width=width, height=height,
                                      format="depth16le", encoding="base64",
                                      data=base64.b64encode(frame).decode("ascii")))
                finally:
                    conn.close()
            except (OSError, http.client.HTTPException, TypeError, ValueError):
                self.halt.wait(.5)

    def close(self):
        if self.port is None:
            return
        try:
            conn, response = self.request("/stop", method="POST")
            conn.close()
        except (OSError, http.client.HTTPException):
            pass
        try:
            self.call("forward", "--remove", f"tcp:{self.port}", check=False, timeout=5)
        except (OSError, subprocess.SubprocessError):
            pass
        self.port = None
