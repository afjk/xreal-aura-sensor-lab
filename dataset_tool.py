"""Offline AURA dataset inspection and USB export (Python standard library)."""

from __future__ import annotations
import argparse
from array import array
from bisect import bisect_left
from collections import Counter, defaultdict
import json
import math
from pathlib import Path
import re
import shlex
import statistics
import struct
import subprocess
import sys
from tempfile import TemporaryDirectory
import zlib

FORMAT = "aura.dataset.v1"
DEVICE_ROOT = "/sdcard/Android/data/dev.aura.liveviewer/files/datasets"
SESSION = re.compile(r"capture_\d{8}_\d{6}_[a-f0-9-]{36}")


def jpeg_size(data):
    """Read the SOF dimensions and require a complete JPEG scan envelope."""
    if not data.startswith(b"\xff\xd8") or not data.endswith(b"\xff\xd9"):
        raise ValueError("truncated JPEG")
    index = 2
    while index + 4 <= len(data) and data[index] == 255:
        while index < len(data) and data[index] == 255:
            index += 1
        marker = data[index]
        size = int.from_bytes(data[index + 1 : index + 3], "big")
        if size < 2 or index + 1 + size > len(data):
            raise ValueError("invalid JPEG marker")
        if marker in (0xC0, 0xC1, 0xC2):
            height, width = struct.unpack_from(">HH", data, index + 4)
            return width, height
        index += 1 + size
    raise ValueError("missing JPEG dimensions")


def validate(folder):
    folder = Path(folder)
    errors, warnings = [], []
    issues = Counter()

    def issue(level, code, detail):
        issues[code] += 1
        items = errors if level == "error" else warnings
        if len(items) < 80:
            items.append(f"{code}: {detail}")

    def document(name):
        try:
            with (folder / name).open(encoding="utf-8") as file:
                data = json.load(file)
            if not isinstance(data, dict):
                raise ValueError("expected JSON object")
            return data
        except (ValueError, OSError) as e:
            issue("error", "document", f"{name}: {e}")
            return {}

    def journal(name):
        try:
            with (folder / name).open("rb") as file:
                for n, line in enumerate(file, 1):
                    try:
                        row = json.loads(line)
                        if not isinstance(row, dict) or not line.endswith(b"\n"):
                            raise ValueError("incomplete JSONL record")
                        yield row
                    except (ValueError, UnicodeError) as e:
                        issue("error", "jsonl", f"{name}:{n}: {e}")
        except OSError as e:
            issue("error", "journal", str(e))

    meta, cal, stats = (
        document(n + ".json") for n in ("metadata", "calibration", "statistics")
    )
    def mapping(parent, key):
        value=parent.get(key)
        if value is None:return {}
        if not isinstance(value,dict):
            issue("error","metadata_type",key)
            return {}
        return value

    settings=mapping(meta,"settings")
    reported_streams=mapping(stats,"streams")
    if meta.get("format") != FORMAT:
        issue("error", "version", meta.get("format"))
    if meta.get("complete") is not True:
        issue("error", "incomplete", meta.get("error") or "missing clean finalization")
    if stats.get("error"):
        issue("error", "writer", stats["error"])
    if stats.get("sensor_drops", 0):
        issue("warning", "sensor_drops", stats["sensor_drops"])
    calibration = {}
    for kind in ("rgb", "depth"):
        camera = mapping(cal,kind)
        calibration[kind] = {
            k: bool(mapping(camera,k).get("valid"))
            for k in ("intrinsics", "distortion", "rotation_xyzw", "optical_center_m")
        }
        if not calibration[kind]["intrinsics"]:
            issue("warning", "missing_intrinsics", kind)
    for key in ("rgb_to_depth", "rgb_to_head", "imu_to_rgb", "imu_to_depth"):
        calibration[key] = bool(mapping(cal,key).get("valid"))

    rates = {}
    head_times = array("q")
    segments = array("q")
    sequence = 0
    session = None
    lost = 0
    tracking = False
    gps_fixes=Counter()
    clock_pairs = 0
    clock_bounds = None
    state_counts = Counter()
    for row in journal("sensors.jsonl"):
        kind = row.get("kind")
        if not isinstance(kind, str):
            issue("error", "sensor", "missing kind")
            continue
        state_counts[kind] += 1
        if row.get("snapshot") and kind.startswith("head_"):
            continue
        try:
            if kind == "clock_pair" and "pc_monotonic_before_ns" in row:
                lo = int(row["pc_monotonic_before_ns"]) - int(row["device_after_ns"])
                hi = int(row["pc_monotonic_after_ns"]) - int(row["device_before_ns"])
                if hi < lo:
                    raise ValueError("reversed clock probe")
                if clock_bounds is None or hi - lo < int(clock_bounds[1]) - int(
                    clock_bounds[0]
                ):
                    clock_bounds = [str(lo), str(hi)]
                clock_pairs += 1
            if kind in ("head_status", "head_pose"):
                if (
                    kind == "head_status"
                    and row.get("state") in ("background", "paused", "unavailable")
                    or kind == "head_pose"
                    and row.get("state") != "tracking"
                ):
                    if tracking:
                        lost += 1
                    tracking = False
                    sequence += 1
            if kind == "head_pose" and row.get("state") == "tracking":
                pose = row["pose"]
                pos = pose["position"]
                rot = pose["rotation"]
                if (
                    len(pos) != 3
                    or len(rot) != 4
                    or not all(math.isfinite(x) for x in [*pos, *rot])
                    or abs(sum(x * x for x in rot) - 1) > 0.04
                ):
                    raise ValueError("invalid pose")
                if not tracking or row.get("session_id") != session:
                    sequence += 1
                tracking = True
                session = row.get("session_id")
                if row.get("clock") == "android_elapsed_realtime":
                    t = int(row["device_time_ns"])
                    if head_times and t < head_times[-1]:
                        issue("error", "head_time", "nonmonotonic head reads")
                    else:
                        head_times.append(t)
                        segments.append(sequence)
            if kind == "gps_fix":
                gps_fixes["previous" if row.get("snapshot") or row.get("cached") else "live"]+=1
                if (
                    not -90 <= row["latitude_deg"] <= 90
                    or not -180 <= row["longitude_deg"] <= 180
                ):
                    raise ValueError("GPS out of range")
            if kind == "sample":
                key = row["sensor"]
                t = int(row["device_time_ns"])
                if not isinstance(key, str):
                    raise ValueError("invalid sensor ID")
                r = rates.setdefault(key, [0, t, t])
                if t < r[2]:
                    issue("error", "sensor_time", key)
                r[0] += 1
                r[2] = t
                if any(v is None or not math.isfinite(v) for v in row["values"]):
                    issue("warning", "nonfinite", key)
        except (KeyError, TypeError, ValueError, OverflowError) as e:
            issue("error", "sensor_value", str(e))

    frames = Counter()
    last_number = {}
    last_time = {}
    gaps = Counter()
    referenced = set()
    alignment = {
        k: dict(comparable=0, bracketed=0, nearest_ns=array("q"))
        for k in ("rgb", "depth")
    }
    for row in journal("frames.jsonl"):
        try:
            k = row["stream"]
            number = row["frame_number"]
            name = row["path"]
            if k not in alignment or type(number) != int or number < 1:
                raise ValueError("invalid frame identity")
            expected = f"{k}/{number:08d}." + ("jpg" if k == "rgb" else "bin")
            if name != expected:
                raise ValueError("unexpected frame path")
            if number <= last_number.get(k, 0):
                issue("error", "frame_order", name)
            gap = max(0, number - last_number.get(k, 0) - 1)
            if gap:
                issue("warning", "frame_gap", f"{name} skipped {gap}")
                gaps[k] += gap
            last_number[k] = number
            t = int(row["capture_ns"])
            int(row["received_elapsed_ns"])
            if k in last_time and t < last_time[k]:
                issue("error", "frame_time", name)
            last_time[k] = t
            frames[k] += 1
            file = folder / name
            if file.is_symlink() or file.parent.is_symlink():
                raise ValueError("symlink frame")
            referenced.add(name)
            if not 0 < file.stat().st_size <= 48*1024*1024:
                raise ValueError("invalid image file length")
            data = file.read_bytes()
            if len(data) != row["bytes"]:
                raise ValueError("incorrect file size")
            if "crc32" in row and f"{zlib.crc32(data):08x}" != row["crc32"]:
                raise ValueError("CRC32 mismatch")
            w, h = row["width"], row["height"]
            if not (type(w) == type(h) == int and w > 0 and h > 0):
                raise ValueError("invalid dimensions")
            if k == "rgb" and jpeg_size(data) != (w, h):
                raise ValueError("JPEG size mismatch")
            if k == "depth" and len(data) != w * h * 2:
                raise ValueError("DEPTH16 size mismatch")
            if row["clock"] == "android_elapsed_realtime" and head_times:
                a = alignment[k]
                a["comparable"] += 1
                i = bisect_left(head_times, t)
                near = head_times[max(0, i - 1) : min(len(head_times), i + 1)]
                a["nearest_ns"].append(min(abs(t - v) for v in near))
                if 0 < i < len(head_times) and segments[i] == segments[i - 1]:
                    a["bracketed"] += 1
        except (
            KeyError,
            TypeError,
            ValueError,
            OverflowError,
            OSError,
            IndexError,
            struct.error,
        ) as e:
            issue("error", "frame", f"{row.get('path')}: {e}")

    for k in alignment:
        stream = mapping(reported_streams,k)
        if settings.get(k, True) and not frames[k]:
            issue("warning", "missing_stream", k)
        if "written" in stream and frames[k] != stream["written"]:
            issue("error", "frame_count", k)
        missing=stream.get("selected_not_saved",stream.get("queue_dropped",0))
        if not isinstance(missing,int) or missing<0:
            issue("error","statistics_type",k)
        elif missing > gaps[k]:
            issue("warning", "trailing_drop", k)
        if stream.get("unmatched_capture_results_between_images"):
            issue("warning","capture_without_image",k)
        if stream.get("capture_failures", 0):
            issue("warning", "camera_failures", k)
        files = folder / k
        if not files.is_dir():
            issue("error", "directory", k)
            continue
        for f in files.iterdir():
            if f.relative_to(folder).as_posix() not in referenced:
                issue("warning", "orphan", f.name)
        distances = alignment[k].pop("nearest_ns")
        alignment[k]["median_nearest_head_read_ms"] = (
            statistics.median(distances) / 1e6 if distances else None
        )
        alignment[k]["clock"] = mapping(cal,k).get("clock")
    intervals = [
        (head_times[i] - head_times[i - 1]) / 1e6
        for i in range(1, len(head_times))
        if segments[i] == segments[i - 1]
    ]
    if settings.get("head", True) and not head_times:
        issue("warning", "tracking", "no tracked poses")
    if settings.get("gps", True) and not state_counts["gps_fix"]:
        issue("warning", "gps", "no position fix")
    total_bytes=sum(p.stat().st_size for p in folder.rglob("*") if p.is_file() and not p.is_symlink())
    if meta.get("complete") and stats.get("total_bytes") is not None and stats["total_bytes"]!=total_bytes:
        issue("warning","directory_size","capture files differ from final writer accounting")
    return dict(
        valid=not errors,
        errors=errors,
        warnings=warnings,
        issue_counts=dict(issues),
        gps_fixes=dict(gps_fixes),
        format=meta.get("format"),
        mode=meta.get("mode"),
        complete=meta.get("complete"),
        frames=dict(frames),
        frame_gaps=dict(gaps),
        sensor_sample_counts={k:r[0] for k,r in rates.items()},
        sensor_rates_hz={
            k: (n - 1) * 1e9 / (b - a) if b > a else None
            for k, (n, a, b) in rates.items()
        },
        event_counts=dict(state_counts),
        calibration=calibration,
        tracking_losses=lost,
        tracked_pose_reads=len(head_times),
        pose_read_hz=(1000/statistics.mean(intervals)) if intervals and sum(intervals)>0 else None,
        pose_interval_mean_ms=statistics.mean(intervals) if intervals else None,
        pose_interval_stdev_ms=statistics.pstdev(intervals) if intervals else None,
        alignment=alignment,
        pc_clock_probes=clock_pairs,
        best_pc_minus_device_bounds_ns=clock_bounds,
        total_bytes=total_bytes,
    )


def export(args):
    from transport import adb_path, choose_puck

    adb = adb_path(download=True)
    serial = choose_puck(adb, args.serial)
    if not serial:
        raise ValueError("Connect and authorize the Puck USB port")
    command = [str(adb), "-s", serial]
    if (
        args.folder in (".", "..")
        or "/" in args.folder
        or "\\" in args.folder
        or "\n" in args.folder
    ):
        raise ValueError("Invalid Puck subfolder")
    base = DEVICE_ROOT + ("/" + args.folder if args.folder else "")
    if not args.session:
        entries = subprocess.check_output(
            [*command, "shell", "ls", "-1", shlex.quote(base)], text=True
        )
        print("\n".join(n for n in entries.splitlines() if SESSION.fullmatch(n)))
        return
    if not SESSION.fullmatch(args.session):
        raise ValueError("Invalid capture directory")
    dest = Path(args.destination).expanduser()
    dest.mkdir(parents=True, exist_ok=True)
    target = dest / args.session
    if target.exists():
        raise FileExistsError(str(target))
    with TemporaryDirectory(dir=dest) as tmp:
        stage = Path(tmp) / args.session
        subprocess.run(
            [*command, "pull", base + "/" + args.session, str(stage)], check=True
        )
        if not (stage / "metadata.json").is_file():
            raise ValueError("Missing exported metadata")
        stage.rename(target)
    print(target)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    check = sub.add_parser("validate")
    check.add_argument("directory")
    check.add_argument("--json", action="store_true")
    pull = sub.add_parser("export")
    pull.add_argument("session", nargs="?")
    pull.add_argument("--serial")
    pull.add_argument("--destination", default=".")
    pull.add_argument("--folder", default="")
    args = parser.parse_args(argv)
    if args.command == "export":
        export(args)
        return 0
    report = validate(args.directory)
    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False))
    else:
        print(
            f"{report['format']} | {report['mode']} | {report['total_bytes']:,} bytes | complete={report['complete']}"
        )
        for name in (
            "frames",
            "sensor_rates_hz",
            "calibration",
            "alignment",
            "tracking_losses",
            "tracked_pose_reads",
            "issue_counts",
        ):
            print(name, json.dumps(report[name], ensure_ascii=False))
        for name in ("errors", "warnings"):
            for line in report[name]:
                print(name, line)
    return 0 if report["valid"] else 1


if __name__ == "__main__":
    sys.exit(main())
