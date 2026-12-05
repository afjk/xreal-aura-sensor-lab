"""Derived orientation for the viewer. Recording keeps the original samples."""

import math

from aura_imu import Madgwick, quat_mul, quat_to_euler_zyx, to_body


def yaw_quaternion(radians):
    return (math.cos(radians / 2), 0, 0, math.sin(radians / 2))


def rotate(q, vector):
    _, x, y, z = quat_mul(quat_mul(q, (0, *vector)), (q[0], -q[1], -q[2], -q[3]))
    return x, y, z


def finite_vector(values, count):
    return len(values) >= count and all(isinstance(x, (int, float)) and math.isfinite(x) for x in values[:count])


def normalize_quaternion(q):
    norm = math.hypot(*q)
    return tuple(value / norm for value in q) if norm > 1e-6 else None


def angle_delta(a, b):
    return math.atan2(math.sin(a - b), math.cos(a - b))


class Attitude:
    def __init__(self):
        self.routes = {}
        self.imu = Madgwick(beta=.09)
        self.accel = None
        self.magnetic = None
        self.magnetic_at = -100.0
        self.gyro_ns = None
        self.glasses_at = -100.0
        self.mag_yaw_offset = None
        self.magnetic_ready = False
        self.puck = {}

    def observe(self, event, now):
        sensor = event.get("sensor")
        kind = event.get("kind")
        if not sensor:
            return
        if kind == "sensor_removed":
            self.routes.pop(sensor, None)
            return
        if kind == "sensor":
            self._identify(sensor, event)
            return
        if kind != "sample":
            return
        role = self.routes.get(sensor)
        if not role:
            return
        values = event["values"]
        if not finite_vector(values, 3):
            return
        if role == "accel":
            self.accel = to_body(values)
        elif role == "mag":
            self.magnetic, self.magnetic_at = to_body(values), now
        elif role in ("gyro", "imu") and event.get("device_time_ns"):
            if role == "imu":
                if not finite_vector(values, 6):
                    return
                self.accel = to_body(values[3:6])
            self._integrate(to_body(values), int(event["device_time_ns"]), now)
        elif role in ("puck_mag", "puck_relative"):
            x, y, z = values[:3]
            w = values[3] if finite_vector(values, 4) else math.sqrt(max(0, 1 - x*x - y*y - z*z))
            q = normalize_quaternion((w, x, y, z))
            if q:
                # Convert Android device axes to forward/left/up, and ENU to north/west/up.
                converted = quat_mul(yaw_quaternion(-math.pi/2), quat_mul(q, yaw_quaternion(math.pi/2)))
                accuracy = values[4] if role == "puck_mag" and finite_vector(values, 5) and values[4] >= 0 else None
                self.puck[role] = (converted, now, accuracy)

    def _identify(self, sensor, event):
        if event.get("source") == "glasses":
            port = event.get("port")
            name = event.get("name", "").lower()
            if port == 52998:
                self.routes[sensor] = "imu"
            elif port == 52994 or name == "magnetometer data":
                self.routes[sensor] = "mag"
            elif name == "main accelerometer data":
                self.routes[sensor] = "accel"
            elif name == "main gyroscope data":
                self.routes[sensor] = "gyro"
        elif event.get("source") == "puck" and not event.get("wakeup"):
            sensor_type = event.get("type")
            if sensor_type == "android.sensor.rotation_vector":
                self.routes[sensor] = "puck_mag"
            elif sensor_type == "android.sensor.game_rotation_vector" and event.get("vendor", "").strip() != "AOSP":
                self.routes[sensor] = "puck_relative"

    def _integrate(self, gyro, timestamp, now):
        if self.accel is None or math.hypot(*self.accel) < .1:
            return
        dt = (timestamp - self.gyro_ns) / 1e9 if self.gyro_ns is not None else 0
        if 0 < dt < .003:
            return
        if not 0 < dt < .1:
            self.imu = Madgwick(beta=.09)
            self.mag_yaw_offset = None
            dt = .003
        self.gyro_ns = timestamp
        self.glasses_at = now
        q = self.imu.update(gyro, self.accel, dt)
        if self.magnetic is None or now - self.magnetic_at > 2:
            self.magnetic_ready = False
            return
        north_x, north_y, vertical = rotate(q, self.magnetic)
        horizontal = math.hypot(north_x, north_y)
        self.magnetic_ready = horizontal > max(1e-6, .15 * math.hypot(horizontal, vertical))
        if self.magnetic_ready:
            target = -math.atan2(north_y, north_x)
            if self.mag_yaw_offset is None:
                self.mag_yaw_offset = target
            else:
                self.mag_yaw_offset += angle_delta(target, self.mag_yaw_offset) * (1 - math.exp(-dt / .6))

    @staticmethod
    def _pose(q, north, age, accuracy=None):
        yaw, pitch, roll = quat_to_euler_zyx(q)
        # Heading is undefined if the forward vector is nearly vertical.
        heading = (-yaw) % 360 if north is not None and abs(pitch) < 85 else None
        return dict(quaternion=q, yaw_deg=(-yaw) % 360, pitch_deg=-pitch, roll_deg=roll,
                    magnetic_heading_deg=heading, heading_source=north, age_s=round(age, 2),
                    heading_accuracy_deg=math.degrees(accuracy) if accuracy is not None else None)

    def status(self, now):
        result = {"glasses": None, "puck": None}
        if self.imu.initialized:
            q = quat_mul(yaw_quaternion(self.mag_yaw_offset or 0), self.imu.q)
            north = "glasses_raw" if self.magnetic_ready and now - self.magnetic_at < 2 else None
            result["glasses"] = self._pose(q, north, now - self.glasses_at)
        for role in ("puck_mag", "puck_relative"):
            if role not in self.puck:
                continue
            q, at, accuracy = self.puck[role]
            north = "android_rotation_vector" if role == "puck_mag" else None
            result["puck"] = self._pose(q, north, now - at, accuracy)
            if now - at < 2:
                break
        return result
