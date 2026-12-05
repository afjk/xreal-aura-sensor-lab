import base64
import io
import json
from pathlib import Path
import struct
import tempfile
import unittest
from unittest.mock import Mock, patch
import zlib

from dataset_pc import PcRecorder, read_record
from dataset_tool import FORMAT, jpeg_size, validate

JPEG = base64.b64decode(
    "/9j/4AAQSkZJRgABAgAAAQABAAD//gAQTGF2YzYyLjI4LjEwMQD/2wBDAAgEBAQEBAUFBQUFBQYGBgYGBgYGBgYGBgYHBwcICAgHBwcGBgcHCAgICAkJCQgICAgJCQoKCgwMCwsODg4RERT/xABLAAEBAAAAAAAAAAAAAAAAAAAACAEBAAAAAAAAAAAAAAAAAAAAABABAAAAAAAAAAAAAAAAAAAAABEBAAAAAAAAAAAAAAAAAAAAAP/AABEIABAAEAMBIgACEQADEQD/2gAMAwEAAhEDEQA/AJ/AB//Z"
)


def wire(name, data):
    data = data if isinstance(data, bytes) else json.dumps(data).encode()
    filename = name.encode()
    return (
        struct.pack(">I", len(filename))
        + filename
        + struct.pack(">I", len(data))
        + data
    )


class DatasetTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.path = self.root / "capture"
        self.rec = PcRecorder(None, self.root)
        self.rec.remote = Mock(
            return_value={"device_before_ns": "100", "device_after_ns": "101"}
        )

    def receive(self, tail=True, frames=True):
        meta = dict(
            format=FORMAT,
            complete=False,
            mode="PC",
            session_id="session",
            settings=dict(gps=False, head=True),
        )
        data = wire("metadata.json", meta) + wire(
            "calibration.json",
            {
                "rgb": {"clock": "android_elapsed_realtime"},
                "depth": {"clock": "camera_11_unknown"},
            },
        )
        sensors = []
        for t in (100, 200):
            sensors.append(
                dict(kind="sample", sensor="imu", device_time_ns=str(t), values=[1])
            )
            sensors.append(
                dict(
                    kind="head_pose",
                    session_id="xr",
                    state="tracking",
                    pose=dict(position=[0, 0, 0], rotation=[0, 0, 0, 1]),
                    device_time_ns=str(t),
                    clock="android_elapsed_realtime",
                )
            )
        data += wire(
            "sensors.jsonl", b"".join(json.dumps(r).encode() + b"\n" for r in sensors)
        )
        if frames:
            for k, body, w, h, ext, clock in [
                ("rgb", JPEG, 16, 16, "jpg", "android_elapsed_realtime"),
                ("depth", b"\x01\xe0", 1, 1, "bin", "camera_11_unknown"),
            ]:
                name = f"{k}/00000001.{ext}"
                row = dict(
                    path=name,
                    stream=k,
                    width=w,
                    height=h,
                    frame_number=1,
                    bytes=len(body),
                    crc32=f"{zlib.crc32(body):08x}",
                    capture_ns="150",
                    received_elapsed_ns="160",
                    clock=clock,
                )
                data += wire(name, body) + wire(
                    "frames.jsonl", json.dumps(row).encode() + b"\n"
                )
        data += wire("statistics.json", {"streams": {}, "sensor_drops": 0})
        if tail:
            data += wire("metadata.json", dict(meta, complete=True, ended_unix_ms=1000))
        conn = Mock()
        self.rec._receive(conn, io.BytesIO(data), self.path, "session")
        conn.close.assert_called_once()

    def test_format_receipts_calibration_and_independent_clocks(self):
        self.receive()
        r = validate(self.path)
        self.assertTrue(r["valid"], r)
        self.assertEqual(r["alignment"]["rgb"]["bracketed"], 1)
        self.assertIsNone(r["alignment"]["depth"]["median_nearest_head_read_ms"])
        self.assertFalse(r["calibration"]["rgb_to_head"])
        self.assertEqual(r["frames"], {"rgb": 1, "depth": 1})
        self.assertEqual(jpeg_size(JPEG), (16, 16))
        self.assertEqual(
            r["total_bytes"],
            json.loads((self.path / "statistics.json").read_text())["total_bytes"],
        )
        row = json.loads((self.path / "frames.jsonl").read_text().splitlines()[0])
        self.assertIsInstance(row["pc_received_monotonic_ns"], str)

    def test_usb_disconnect_preserves_committed_images(self):
        self.receive(tail=False)
        self.assertEqual((self.path / "rgb/00000001.jpg").read_bytes(), JPEG)
        self.assertFalse(validate(self.path)["complete"])
        self.assertIn("USB", self.rec.status()["error"])

    def test_corruption_missing_frame_and_invalid_jsonl(self):
        self.receive()
        (self.path / "depth/00000001.bin").write_bytes(b"ab")
        (self.path / "rgb/00000001.jpg").unlink()
        with (self.path / "sensors.jsonl").open("ab") as file:
            file.write(b'{"partial"')
        r = validate(self.path)
        self.assertFalse(r["valid"])
        self.assertEqual(r["issue_counts"]["frame"], 2)
        self.assertEqual(r["issue_counts"]["jsonl"], 1)

    def test_refuses_traversal_oversize_and_truncated_records(self):
        for packet in [
            wire("../bad", b""),
            wire("rgb/00000001.jpg", JPEG)[:-1],
            struct.pack(">I", 0),
            wire("frames.jsonl", b"")[:-4] + struct.pack(">I", 2**31),
        ]:
            with self.assertRaises((ValueError, EOFError)):
                read_record(io.BytesIO(packet))

    def test_low_storage_rejected_before_start(self):
        with (
            patch("dataset_pc.shutil.disk_usage", return_value=Mock(free=1)),
            self.assertRaises(OSError),
        ):
            self.rec.start({})
        self.assertFalse(self.path.exists())

    def test_new_format_or_timestamp_reversal_is_reported(self):
        self.receive()
        (self.path / "metadata.json").write_text('{"format":"unknown","complete":true}')
        with (self.path / "sensors.jsonl").open("a") as f:
            f.write(
                '{"kind":"sample","sensor":"imu","device_time_ns":"1","values":[1]}\n'
            )
        r = validate(self.path)
        self.assertIn("version", r["issue_counts"])
        self.assertIn("sensor_time", r["issue_counts"])

    def test_tracking_loss_prevents_cross_session_interpolation(self):
        self.receive()
        f = self.path / "sensors.jsonl"
        data = [json.loads(l) for l in f.read_text().splitlines()]
        end = next(
            i
            for i, r in enumerate(data)
            if r.get("kind") == "head_pose" and r["device_time_ns"] == "200"
        )
        data.insert(end, dict(kind="head_status", state="paused"))
        f.write_text("".join(json.dumps(v) + "\n" for v in data))
        r = validate(self.path)
        self.assertEqual(r["tracking_losses"], 1)
        self.assertEqual(r["alignment"]["rgb"]["bracketed"], 0)

    def test_storage_full_during_recording_preserves_incomplete_metadata(self):
        with patch("dataset_pc.shutil.disk_usage",return_value=Mock(free=1)):
            self.receive()
        self.assertFalse(json.loads((self.path/"metadata.json").read_text())["complete"])
        self.assertIn("reserve",self.rec.status()["error"])

    def test_validator_reports_a_wrongly_typed_manifest(self):
        self.receive()
        (self.path/"calibration.json").write_text('{"rgb":true,"depth":{"intrinsics":"broken"}}')
        self.assertIn("metadata_type",validate(self.path)["issue_counts"])

    def test_interpolation_excludes_initial_snapshot(self):
        self.receive()
        file=self.path/"sensors.jsonl"
        rows=list(map(json.loads,file.read_text().splitlines()))
        next(row for row in rows if row["kind"]=="head_pose")["snapshot"]=True
        file.write_text("".join(json.dumps(x)+"\n" for x in rows))
        result=validate(self.path)
        self.assertEqual(result["tracked_pose_reads"],1)
        self.assertEqual(result["alignment"]["rgb"]["bracketed"],0)
