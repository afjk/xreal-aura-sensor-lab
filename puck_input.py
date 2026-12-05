"""Read the Compute Puck's identified physical controls through Android getevent."""

from __future__ import annotations

import re
import subprocess
import threading


PAD = "IQS9150"
PHYSICAL = {PAD, "gpio-keys", "pmic_resin", "pmic_pwrkey", "gf-keys"}
BUTTONS = {
    "KEY_POWER", "KEY_VOLUMEUP", "KEY_VOLUMEDOWN", "KEY_BACK", "KEY_OK", "KEY_KPMINUS",
    "KEY_UP", "KEY_LEFT", "KEY_RIGHT", "KEY_DOWN", "KEY_MENU", "KEY_HOMEPAGE",
    "KEY_CAMERA", "KEY_CHAT", "KEY_SEARCH", "BTN_LEFT", "BTN_RIGHT", "BTN_MIDDLE",
}
ROW = re.compile(r"\[\s*(\d+)\.(\d+)\]\s+(?:/dev/input/event\d+:\s+)?(EV_\w+)\s+(\w+)\s+(\w+)")
DEVICE = re.compile(r"/dev/input/event\d+\Z")


def discover(listing):
    found = []
    for block in re.split(r"(?m)^add device \d+: ", listing)[1:]:
        path = block.splitlines()[0].strip()
        name = re.search(r'(?m)^\s*name:\s*"([^"]+)"', block)
        if not name or name[1] not in PHYSICAL or not DEVICE.fullmatch(path):
            continue
        ranges = {}
        for axis in ("X", "Y"):
            match = re.search(rf"ABS_MT_POSITION_{axis}\s*:.*min (-?\d+), max (-?\d+)", block)
            if match:
                ranges[axis.lower()] = [int(match[1]), int(match[2])]
        supported = sorted(set(re.findall(r"\b(?:KEY|BTN)_\w+\b", block)) & BUTTONS)
        found.append(dict(device=name[1], path=path, axes=ranges, buttons=supported))
    return found


def parse_event(line):
    match = ROW.match(line.strip())
    if not match:
        return None
    seconds, fraction, event_type, code, raw = match.groups()
    if raw in ("UP", "DOWN", "REPEAT"):
        value = {"UP": 0, "DOWN": 1, "REPEAT": 2}[raw]
    else:
        try:
            value = int(raw, 16)
        except ValueError:
            return None
        if value >= 2**31:
            value -= 2**32
    timestamp = int(seconds) * 10**9 + int(fraction[:9].ljust(9, "0"))
    return str(timestamp), event_type, code, value, raw


class Contacts:
    def __init__(self):
        self.slot = 0
        self.slots = {}
        self.changed = False

    def update(self, event_type, code, value):
        if event_type == "EV_SYN" and code == "SYN_DROPPED":
            self.slots.clear()
            self.slot = 0
            self.changed = True
        if event_type == "EV_SYN" and code == "SYN_REPORT" and self.changed:
            self.changed = False
            return [dict(slot=slot, **point) for slot, point in sorted(self.slots.items())
                    if point.get("tracking_id", -1) >= 0 and "x" in point and "y" in point]
        if event_type != "EV_ABS":
            return None
        if code == "ABS_MT_SLOT":
            self.slot = value
        elif code == "ABS_MT_TRACKING_ID":
            self.slots.setdefault(self.slot, {})["tracking_id"] = value
            self.changed = True
        elif code in ("ABS_MT_POSITION_X", "ABS_MT_POSITION_Y", "ABS_MT_PRESSURE", "ABS_MT_TOUCH_MAJOR"):
            field = {"ABS_MT_POSITION_X": "x", "ABS_MT_POSITION_Y": "y",
                     "ABS_MT_PRESSURE": "pressure", "ABS_MT_TOUCH_MAJOR": "touch_major"}[code]
            self.slots.setdefault(self.slot, {})[field] = value
            self.changed = True
        return None


class InputBridge:
    def __init__(self, puck, hub, halt):
        self.puck, self.hub, self.halt = puck, hub, halt
        self.processes = set()
        self.lock = threading.Lock()

    def run(self):
        while not self.halt.is_set():
            try:
                devices = discover(self.puck.call("shell", "getevent", "-lp"))
            except (OSError, subprocess.SubprocessError):
                self.halt.wait(2)
                continue
            self.hub.add(dict(kind="input_inventory", source="puck", transport="adb_evdev", devices=devices))
            workers = [threading.Thread(target=self.read, args=(entry,), daemon=True) for entry in devices]
            for worker in workers:
                worker.start()
            while any(worker.is_alive() for worker in workers) and not self.halt.wait(.25):
                pass
            self.close()
            for worker in workers:
                worker.join(timeout=.5)
            self.halt.wait(2)

    def read(self, entry):
        if self.halt.is_set():
            return
        device, path = entry["device"], entry["path"]
        try:
            with subprocess.Popen([self.puck.adb, "-s", self.puck.serial, "shell", "getevent", "-lt", path],
                                  stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                  text=True, encoding="utf-8", errors="replace") as process:
                with self.lock:
                    self.processes.add(process)
                    if self.halt.is_set():
                        process.terminate()
                try:
                    self._read_lines(process.stdout, device)
                finally:
                    if process.poll() is None:
                        process.terminate()
                    with self.lock:
                        self.processes.discard(process)
        except OSError:
            pass

    def _read_lines(self, lines, device):
        pad = Contacts()
        gate = None
        for line in lines:
            if self.halt.is_set():
                break
            epoch, permitted = self.hub.input_access()
            if epoch != gate:
                pad = Contacts()
                gate = epoch
            if not permitted:
                continue
            event = parse_event(line)
            if not event:
                continue
            timestamp, event_type, code, value, raw = event
            common = dict(source="puck", device=device, transport="adb_evdev",
                          device_time_ns=timestamp, clock="linux_monotonic")
            if event_type == "EV_KEY" and code in BUTTONS:
                self.hub.add(dict(common, kind="button", code=code, value=value, raw_value=raw))
            if device == PAD and (event_type in ("EV_ABS", "EV_SYN") or code.startswith("BTN_")):
                self.hub.add(dict(common, kind="input_raw", event_type=event_type,
                                  code=code, value=value, raw_value=raw))
                points = pad.update(event_type, code, value)
                if points is not None:
                    self.hub.add(dict(common, kind="touch", space="touchpad_counts", contacts=points))

    def close(self):
        with self.lock:
            for process in self.processes:
                if process.poll() is None:
                    process.terminate()
