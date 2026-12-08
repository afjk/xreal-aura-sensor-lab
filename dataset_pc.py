"""Receive immutable image files and append-only journals over the existing USB viewer."""

from __future__ import annotations

import http.client
import json
import os
from pathlib import Path
import platform
import re
import shutil
import struct
import threading
import time
from datetime import datetime, timezone
from uuid import uuid4
from urllib.parse import quote

FILES = {
    "metadata.json",
    "calibration.json",
    "statistics.json",
    "sensors.jsonl",
    "frames.jsonl",
}
RESERVE = 64 * 1024 * 1024


def json_bytes(value):
    return json.dumps(value, ensure_ascii=False, allow_nan=False).encode("utf-8")


def atomic_json(path, value):
    temp = path.with_suffix(".tmp")
    temp.write_bytes(json_bytes(value))
    os.replace(temp, path)


def read_record(stream):
    def exact(n):
        data = stream.read(n)
        if len(data) != n:
            raise EOFError("USB stream ended inside a dataset record")
        return data

    header = stream.read(4)
    if not header:
        return None
    if len(header) != 4:
        raise EOFError("Truncated record header")
    (n,) = struct.unpack(">I", header)
    if not 0 < n <= 80:
        raise ValueError("Invalid dataset filename length")
    name = exact(n).decode("ascii")
    if name not in FILES and not re.fullmatch(
        r"(?:rgb/[0-9]{8,}\.jpg|depth/[0-9]{8,}\.bin)", name
    ):
        raise ValueError("Unexpected dataset filename")
    (length,) = struct.unpack(">I", exact(4))
    if length > 48 * 1024 * 1024:
        raise ValueError("Dataset record too large")
    return name, exact(length)


class PcRecorder:
    def __init__(self, puck, root):
        self.puck, self.root = puck, Path(root)
        self.lock = threading.RLock()
        self.worker = None
        self.state = {}
        self.session = None

    def remote(self, path, method="GET"):
        conn, response = self.puck.request(path, method=method)
        try:
            data = response.read()
            if response.status != 200:
                raise OSError(
                    data.decode(errors="replace") or f"Puck HTTP {response.status}"
                )
            return json.loads(data)
        finally:
            conn.close()

    def status(self):
        with self.lock:
            return dict(
                self.state, active=self.worker is not None and self.worker.is_alive()
            )

    def start(self, options):
        with self.lock:
            if self.status()["active"]:
                raise ValueError("Dataset capture already running")
            settings = dict(options)
            dest = settings.pop("destination", "") or str(self.root)
            parent = Path(dest).expanduser().resolve()
            parent.mkdir(parents=True, exist_ok=True)
            if shutil.disk_usage(parent).free < RESERVE:
                raise OSError("Not enough free space to start capture")
            session = str(uuid4())
            name = (
                "capture_"
                + datetime.now(timezone.utc).strftime("%Y%m%d_%H%M%S_")
                + session
            )
            path = parent / name
            settings["session_id"] = session
            query = quote(json.dumps(settings, separators=(",", ":")), safe="")
            conn, response = self.puck.request(
                "/dataset/stream?settings=" + query, method="POST"
            )
            if response.status != 200:
                try:
                    raise ValueError(
                        response.read().decode(errors="replace")
                        or "Puck recorder unavailable"
                    )
                finally:
                    conn.close()
            self.session = session
            self.state = dict(path=str(path), session_id=session)
            self.worker = threading.Thread(
                target=self._receive,
                args=(conn, response, path, session),
                daemon=True,
                name="Dataset disk writer",
            )
            self.worker.start()
            return self.status()

    def stop(self, expected_id=None):
        with self.lock:
            worker, session = self.worker, self.session
            if expected_id is not None and expected_id != session:
                return self.status()
        if worker and worker.is_alive():
            self.remote("/dataset/stop?id=" + session, "POST")
            worker.join(10)
        return self.status()

    def _receive(self, conn, response, path, session):
        meta = dict(
            format="aura.dataset.v1", session_id=session, mode="PC", complete=False
        )
        stats = {}
        files = {}
        completed = False
        created = False
        image_bytes = 0
        last_image = None
        disk_busy_s = 0.0
        started = time.monotonic()
        try:
            path.mkdir()
            created = True
            for name in ("rgb", "depth"):
                (path / name).mkdir()
            atomic_json(path / "metadata.json", meta)
            for name in ("frames.jsonl", "sensors.jsonl"):
                files[name] = (path / name).open("xb")
            probe_at = storage_at = 0
            wire_bytes = 0
            while True:
                record = read_record(response)
                if record is None:
                    if not completed:
                        raise EOFError("USB connection closed before final metadata")
                    break
                name, body = record
                arrival_ns = time.monotonic_ns()
                arrival_utc_ns = time.time_ns()
                wire_bytes += len(name) + 8 + len(body)
                now = time.monotonic()
                if now >= storage_at:
                    free = shutil.disk_usage(path).free
                    if free < RESERVE:
                        raise OSError("PC storage reserve reached")
                    storage_at = now + 1
                disk_start = time.perf_counter()
                if name in files:
                    if name == "frames.jsonl" and body:
                        rows = []
                        for line in body.splitlines():
                            row = json.loads(line)
                            if last_image is None or row["path"] != last_image[0]:
                                raise ValueError(
                                    "Frame index does not match the preceding image"
                                )
                            row["pc_received_monotonic_ns"] = str(last_image[1])
                            row["pc_received_unix_ns"] = str(last_image[2])
                            last_image = None
                            rows.append(
                                json.dumps(row, separators=(",", ":")).encode() + b"\n"
                            )
                        body = b"".join(rows)
                    files[name].write(body)
                    files[name].flush()
                elif name.endswith(".json"):
                    value = json.loads(body)
                    if name == "metadata.json":
                        if (
                            value.get("session_id") != session
                            or value.get("format") != "aura.dataset.v1"
                        ):
                            raise ValueError("Unexpected capture session or format")
                        meta = dict(value, host_os=platform.platform())
                        completed = meta.get("ended_unix_ms") is not None
                        if completed:
                            for f in files.values():
                                f.flush()
                                os.fsync(f.fileno())
                            base = (
                                image_bytes
                                + sum(f.tell() for f in files.values())
                                + len(json_bytes(meta))
                                + (path / "calibration.json").stat().st_size
                            )
                            stats.update(disk_busy_s=disk_busy_s, total_bytes=base)
                            for _ in range(3):
                                stats["total_bytes"] = base + len(json_bytes(stats))
                            stats["disk_bytes_per_s"] = stats["total_bytes"] / max(
                                0.001, now - started
                            )
                            for _ in range(3):
                                stats["total_bytes"] = base + len(json_bytes(stats))
                            atomic_json(path / "statistics.json", stats)
                            with self.lock:
                                self.state.update(stats, path=str(path))
                        value = meta
                    elif name == "statistics.json":
                        stats = dict(
                            value,
                            free_bytes=free,
                            usb_bytes_received=wire_bytes,
                            usb_bytes_per_s=wire_bytes / max(0.001, now - started),
                        )
                        value = stats
                        with self.lock:
                            self.state.update(stats, path=str(path))
                    atomic_json(path / name, value)
                else:
                    image = path / name
                    temp = image.with_suffix(".part")
                    with temp.open("xb") as f:
                        f.write(body)
                    if image.exists():
                        raise ValueError("Duplicate frame file")
                    os.replace(temp, image)
                    image_bytes += len(body)
                    last_image = name, arrival_ns, arrival_utc_ns
                disk_busy_s += time.perf_counter() - disk_start
                if now >= probe_at and not completed:
                    before = time.monotonic_ns()
                    sample = self.remote("/dataset/clock")
                    after = time.monotonic_ns()
                    sample.update(
                        kind="clock_pair",
                        schema="aura.sensor.v1",
                        pc_monotonic_before_ns=str(before),
                        pc_monotonic_after_ns=str(after),
                    )
                    files["sensors.jsonl"].write(json.dumps(sample).encode() + b"\n")
                    probe_at = now + 5
        except (
            OSError,
            EOFError,
            ValueError,
            TypeError,
            KeyError,
            http.client.HTTPException,
        ) as error:
            with self.lock:
                self.state["error"] = str(error)
            if created:
                try:
                    atomic_json(
                        path / "metadata.json",
                        dict(meta, complete=False, error=str(error)),
                    )
                    atomic_json(path / "statistics.json", dict(stats, error=str(error)))
                except OSError:
                    pass
        finally:
            conn.close()
            for f in files.values():
                f.close()
