import math
from pathlib import Path
import subprocess
from threading import Event
import unittest
from unittest.mock import Mock, patch

import transport
from attitude import Attitude
from puck_input import Contacts, discover, parse_event
from puck_setup import ConnectionSetup
from sensor_lab import Hub, SetupRequired, resolve_connection


class ConnectionTest(unittest.TestCase):
    hosts = ("169.254.2.1", "169.254.1.1")

    def test_auto_detects_glasses_without_adb(self):
        with patch("sensor_lab.direct_hosts", return_value=self.hosts[0]), patch("sensor_lab.adb_path") as adb:
            self.assertEqual(resolve_connection(Mock(), "auto", self.hosts), ("glasses", self.hosts[0], None, None))
        adb.assert_not_called()

    def test_glasses_start_before_usb_is_ready(self):
        capture = Mock()
        setup = ConnectionSetup("glasses", self.hosts, None, None, Event(), capture, allow_glasses=True, allow_puck=False)
        with patch("sensor_lab.direct_hosts", return_value=None), patch("sensor_lab.adb_path") as adb:
            with self.assertRaises(SetupRequired):
                resolve_connection(Mock(), "glasses", self.hosts)
            adb.assert_not_called()
        with patch("puck_setup.direct_hosts", side_effect=[None, self.hosts[1]]), patch("puck_setup.adb_path") as adb:
            setup.detect()
            self.assertFalse(setup.snapshot()["viewing"])
            setup.detect()
            adb.assert_not_called()
        capture.assert_called_once_with("glasses", self.hosts[1], None, None)
        self.assertTrue(setup.snapshot()["viewing"])

    def test_auto_wait_recovers_when_glasses_appear(self):
        capture = Mock()
        setup = ConnectionSetup("auto", self.hosts, None, None, Event(), capture, allow_glasses=True, allow_puck=True)
        with patch("puck_setup.direct_hosts", side_effect=[None, self.hosts[0]]), patch("puck_setup.adb_path", return_value=None):
            setup.detect()
            setup.detect()
        capture.assert_called_once_with("glasses", self.hosts[0], None, None)

    def test_puck_wait_can_be_selected_from_connection_screen(self):
        setup = ConnectionSetup("auto", self.hosts, None, None, Event(), Mock(), allow_glasses=True, allow_puck=True)
        setup.submit("puck")
        setup.perform(setup.actions.get_nowait())
        with patch.object(setup, "probe") as probe, patch("puck_setup.direct_hosts") as direct:
            setup.detect()
        probe.assert_called_once_with()
        direct.assert_not_called()


class PoseTest(unittest.TestCase):
    def test_glasses_magnetic_north_and_west(self):
        for mag, heading in [([0, 0, -50], 0), ([50, 0, 0], 270)]:
            pose = Attitude()
            for port in (52998, 52994):
                pose.observe(transport.describe_usb(port), 10)
            pose.observe(dict(kind="sample", sensor="glasses/usb/magnetometer", values=mag), 10)
            pose.observe(dict(kind="sample", sensor="glasses/usb/imu_main", device_time_ns="8500000000",
                              values=[0, 0, 0, 0, 9.81, 0, 20]), 10)
            self.assertAlmostEqual(pose.status(10)["glasses"]["magnetic_heading_deg"], heading)

    def test_puck_clockwise_turn_and_vertical_forward(self):
        pose = Attitude()
        pose.observe(dict(kind="sensor", source="puck", sensor="rotation",
                          type="android.sensor.rotation_vector", wakeup=False), 5)
        half = math.sqrt(.5)
        pose.observe(dict(kind="sample", sensor="rotation", values=[0, 0, -half, half, .1]), 5)
        self.assertAlmostEqual(pose.status(5)["puck"]["magnetic_heading_deg"], 90)
        pose.observe(dict(kind="sample", sensor="rotation", values=[half, 0, 0, half, .1]), 6)
        self.assertIsNone(pose.status(6)["puck"]["magnetic_heading_deg"])


class XrTest(unittest.TestCase):
    def test_last_hand_detection_survives_tracking_loss_without_stale_joints(self):
        hub = Hub("puck", Event())
        paused = {"state": "paused", "joints": {}}
        joint = {"position": [0.1, 0.2, -0.3], "rotation": [0, 0, 0, 1]}
        hub.add(dict(kind="hand_frame", left={"state": "tracking", "joints": {"WRIST": joint}}, right=paused))
        detected = hub.telemetry()["hands"]
        hub.add(dict(kind="hand_frame", left=paused, right=paused))
        lost = hub.telemetry()["hands"]
        self.assertEqual(lost["frame"]["left"], paused)
        self.assertEqual(lost["last_seen"], detected["last_seen"])
        self.assertEqual(lost["last_seen"]["left"]["joints"], 1)
        self.assertNotIn("right", lost["last_seen"])


class PuckInstallTest(unittest.TestCase):
    def test_updates_in_place_and_checks_installed_digest(self):
        with patch.object(transport, "puck_apk_state", side_effect=["outdated", "current"]) as state:
            with patch.object(transport, "adb_call", return_value="Success") as adb:
                changed = transport.install_puck_apk("adb", "puck", Path("viewer.apk"), "hash")
        self.assertTrue(changed)
        adb.assert_called_once_with("adb", "install", "--no-streaming", "-r", "viewer.apk", serial="puck", timeout=75)
        self.assertEqual(state.call_count, 2)

    def test_current_apk_skips_install(self):
        with patch.object(transport, "puck_apk_state", return_value="current"):
            with patch.object(transport, "adb_call") as adb:
                self.assertFalse(transport.install_puck_apk("adb", "puck", Path("viewer.apk"), "hash"))
        adb.assert_not_called()

    def test_verifies_a_commit_after_adb_timeout(self):
        with patch.object(transport, "puck_apk_state", side_effect=["missing", "current"]):
            with patch.object(transport, "adb_call", side_effect=subprocess.TimeoutExpired("adb", 75)):
                self.assertTrue(transport.install_puck_apk("adb", "puck", Path("viewer.apk"), "hash"))


class InputTest(unittest.TestCase):
    def test_packet_time_and_touch_slots(self):
        pad = Contacts()
        lines = [
            "[ 787.000001] EV_ABS ABS_MT_TRACKING_ID 00000012",
            "[ 787.000001] EV_ABS ABS_MT_POSITION_X 000000ab",
            "[ 787.000001] EV_ABS ABS_MT_POSITION_Y 0000025b",
        ]
        for line in lines:
            ns, event, code, value, _ = parse_event(line)
            self.assertEqual(ns, "787000001000")
            self.assertIsNone(pad.update(event, code, value))
        self.assertEqual(pad.update("EV_SYN", "SYN_REPORT", 0),
                         [dict(slot=0, tracking_id=18, x=171, y=603)])
        _, event, code, value, _ = parse_event("[ 788.000001] EV_ABS ABS_MT_TRACKING_ID ffffffff")
        pad.update(event, code, value)
        self.assertEqual(pad.update("EV_SYN", "SYN_REPORT", 0), [])
        self.assertEqual(parse_event("[ 788.000001] EV_KEY KEY_POWER DOWN")[3], 1)

    def test_scan_selects_physical_controls(self):
        devices = discover('add device 1: /dev/input/event7\n  name: "frames-virtual-keyboard"\n'
                           'add device 2: /dev/input/event5\n  name: "IQS9150"\n'
                           '  ABS_MT_POSITION_X : value 1, min 0, max 1440, fuzz 0\n'
                           'add device 3: /dev/input/event2\n  name: "pmic_pwrkey"\n  KEY_POWER\n')
        self.assertEqual([d['device'] for d in devices], ['IQS9150', 'pmic_pwrkey'])
        self.assertEqual(devices[0]['axes'], {'x': [0, 1440]})
        self.assertEqual(devices[1]['buttons'], ['KEY_POWER'])


if __name__ == "__main__":
    unittest.main()
