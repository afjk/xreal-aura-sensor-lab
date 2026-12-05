"""Prepare the bundled Android viewer over ADB."""

import hashlib
from queue import Empty, Queue
import subprocess
import threading
import time

from transport import adb_devices, adb_path, apk_path, choose_puck, install_puck_apk, puck_apk_state


class PuckSetup:
    def __init__(self, requested_serial, apk_override, halt, start_viewer):
        self.requested_serial = requested_serial
        self.apk_override = apk_override
        self.halt = halt
        self.start_viewer = start_viewer
        self.lock = threading.Lock()
        self.actions = Queue()
        self.state = dict(adb=None, device="waiting", apk="unknown", operation=None, error=None,
                          probe_error=None, installed=False, viewing=False)
        self.checked = None

    def snapshot(self):
        with self.lock:
            return self.state.copy()

    def update(self, **changes):
        with self.lock:
            self.state.update(changes)

    def submit(self, action):
        with self.lock:
            if self.state["operation"] or self.state["viewing"]:
                raise ValueError("処理中です。完了を待ってください。")
            self.state.update(operation=action, error=None)
            self.actions.put(action)

    def probe(self, refresh_apk=False):
        adb = adb_path()
        device, serial, installed = "waiting", None, "unknown"
        if adb:
            rows = adb_devices(adb)
            selected_rows = [row for row in rows if not self.requested_serial or row[0] == self.requested_serial]
            candidates = [row for row in selected_rows if row[1] == "device" and "device:axrpuck" in row]
            if len(candidates) > 1:
                device = "multiple"
            else:
                serial = choose_puck(adb, self.requested_serial, rows)
                if serial:
                    device = "ready"
                elif any(row[1] == "unauthorized" for row in selected_rows):
                    device = "unauthorized"
                elif any(row[1] == "offline" for row in selected_rows):
                    device = "offline"
        self.update(adb=bool(adb), device=device)
        if serial:
            apk = apk_path(self.apk_override)
            now = time.monotonic()
            target = (serial, apk, apk.stat().st_mtime_ns)
            if refresh_apk or not self.checked or self.checked[0] != target or now - self.checked[1] > 10:
                if not self.checked or self.checked[0] != target:
                    self.update(installed=False)
                digest = hashlib.sha256(apk.read_bytes()).hexdigest()
                installed = puck_apk_state(adb, serial, digest)
                self.checked = target, now, digest, installed
            else:
                installed = self.checked[3]
        else:
            self.checked = None
            self.update(installed=False)
        self.update(apk=installed, probe_error=None)
        return adb, serial

    def perform(self, action):
        if action == "prepare":
            adb_path(download=True)
            self.probe(refresh_apk=True)
            return
        adb, serial = self.probe(refresh_apk=True)
        if not serial:
            raise RuntimeError("AURA Compute PuckをUSB接続し、Puck上でUSBデバッグを許可してください。")
        (_, apk, _), _, digest, state = self.checked
        if action == "install":
            changed = install_puck_apk(adb, serial, apk, digest)
            self.probe(refresh_apk=True)
            self.update(installed=changed)
        elif action == "viewer":
            if state != "current":
                raise RuntimeError("ライブビューアを起動する前に、Puck用APKをインストールしてください。")
            self.start_viewer(adb, serial)
            self.update(viewing=True)

    def run(self):
        while not self.halt.is_set():
            try:
                action = self.actions.get(timeout=1.2)
            except Empty:
                if self.snapshot()["viewing"]:
                    return
                try:
                    self.probe()
                except (RuntimeError, OSError, subprocess.SubprocessError) as error:
                    self.update(probe_error=str(error), apk="unknown")
                continue
            try:
                self.perform(action)
            except (RuntimeError, ValueError, OSError, subprocess.SubprocessError) as error:
                self.update(error=str(error))
            finally:
                self.update(operation=None)
