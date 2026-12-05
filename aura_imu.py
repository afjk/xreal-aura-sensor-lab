"""
aura_imu — XREAL AURA IMU over USB-Ethernet (TCP 52998), no Compute Puck.

Wire format (confirmed on AURA hardware, layout per 0xcaff/xr-tools, MIT):
  [0:2]  magic 0x28 0x36            (report channel)
  [2:6]  length u32 BIG-endian       (=128)
  body (128 bytes, little-endian fields), offsets relative to body:
  0x00 u64 device_id
  0x08 u64 hmd_time_nanos_device     (ns, device clock)
  0x18 u32 report_type               (0x0B = IMU, 0x04 = magnetometer)
  0x1C f32[3] gyro  (rad/s)
  0x28 f32[3] accel (m/s^2)
  0x34 f32[3] mag   (-3200 sentinel when report_type == IMU)
  0x40 f32 temperature (deg C)
  0x44 u8  imu_id
  0x45 u8[3] frame counter
"""
from __future__ import annotations

import math
import socket
import struct
from dataclasses import dataclass
from typing import Iterator, Optional

DEFAULT_HOST = "169.254.2.1"
REPORT_PORT = 52998
MAGIC = b"\x28\x36"
REPORT_IMU = 0x0B
REPORT_MAG = 0x04


@dataclass
class ImuSample:
    device_id: int
    t_ns: int
    report_type: int
    gyro: tuple  # rad/s, raw sensor frame
    accel: tuple  # m/s^2, raw sensor frame
    mag: tuple
    temperature: float
    imu_id: int
    frame_id: int


def parse_body(body: bytes) -> ImuSample:
    dev, t_ns = struct.unpack_from("<QQ", body, 0)
    rtype = struct.unpack_from("<I", body, 0x18)[0]
    g = struct.unpack_from("<3f", body, 0x1C)
    a = struct.unpack_from("<3f", body, 0x28)
    m = struct.unpack_from("<3f", body, 0x34)
    temp = struct.unpack_from("<f", body, 0x40)[0]
    imu_id = body[0x44]
    fid = body[0x45] | (body[0x46] << 8) | (body[0x47] << 16)
    return ImuSample(dev, t_ns, rtype, g, a, m, temp, imu_id, fid)


class AuraReportStream:
    """Passive reader: connects and only receives. Never writes to the socket."""

    def __init__(self, host: str = DEFAULT_HOST, port: int = REPORT_PORT, timeout: float = 2.0):
        self.sock = socket.create_connection((host, port), timeout=timeout)
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.buf = bytearray()
        self.unknown = 0

    def close(self):
        self.sock.close()

    def __iter__(self) -> Iterator[ImuSample]:
        while True:
            while len(self.buf) >= 6:
                if self.buf[0:2] != MAGIC:
                    # resync to next magic
                    j = self.buf.find(MAGIC, 1)
                    self.unknown += 1
                    del self.buf[: (j if j > 0 else len(self.buf) - 1)]
                    continue
                ln = struct.unpack_from(">I", self.buf, 2)[0]
                if ln != 128:
                    del self.buf[:1]
                    self.unknown += 1
                    continue
                if len(self.buf) < 6 + ln:
                    break
                body = bytes(self.buf[6 : 6 + ln])
                del self.buf[: 6 + ln]
                yield parse_body(body)
            chunk = self.sock.recv(65536)
            if not chunk:
                return
            self.buf += chunk


# ---------------------------------------------------------------------------------------------
# Orientation filter (Madgwick 6-axis IMU). Operates in a right-handed, Z-up body frame.
# The experimentally measured mapping from the AURA raw sensor frame to the body
# frame is configurable through AXIS_MAP.
# ---------------------------------------------------------------------------------------------

def quat_mul(a, b):
    aw, ax, ay, az = a
    bw, bx, by, bz = b
    return (
        aw * bw - ax * bx - ay * by - az * bz,
        aw * bx + ax * bw + ay * bz - az * by,
        aw * by - ax * bz + ay * bw + az * bx,
        aw * bz + ax * by - ay * bx + az * bw,
    )


def quat_conj(q):
    return (q[0], -q[1], -q[2], -q[3])


def quat_to_euler_zyx(q):
    """Returns (yaw, pitch, roll) in degrees for a Z-up body frame (x fwd, y left, z up)."""
    w, x, y, z = q
    roll = math.atan2(2 * (w * x + y * z), 1 - 2 * (x * x + y * y))
    s = max(-1.0, min(1.0, 2 * (w * y - z * x)))
    pitch = math.asin(s)
    yaw = math.atan2(2 * (w * z + x * y), 1 - 2 * (y * y + z * z))
    return math.degrees(yaw), math.degrees(pitch), math.degrees(roll)


class Madgwick:
    def __init__(self, beta: float = 0.05):
        self.q = (1.0, 0.0, 0.0, 0.0)
        self.beta = beta
        self.initialized = False

    def init_from_accel(self, a):
        ax, ay, az = a
        n = math.sqrt(ax * ax + ay * ay + az * az) or 1.0
        ax, ay, az = ax / n, ay / n, az / n
        roll = math.atan2(ay, az)
        pitch = math.atan2(-ax, math.sqrt(ay * ay + az * az))
        cr, sr = math.cos(roll / 2), math.sin(roll / 2)
        cp, sp = math.cos(pitch / 2), math.sin(pitch / 2)
        self.q = (cr * cp, sr * cp, cr * sp, -sr * sp)
        self.initialized = True

    def update(self, g, a, dt):
        if not self.initialized:
            self.init_from_accel(a)
        q0, q1, q2, q3 = self.q
        gx, gy, gz = g
        ax, ay, az = a
        qd0 = 0.5 * (-q1 * gx - q2 * gy - q3 * gz)
        qd1 = 0.5 * (q0 * gx + q2 * gz - q3 * gy)
        qd2 = 0.5 * (q0 * gy - q1 * gz + q3 * gx)
        qd3 = 0.5 * (q0 * gz + q1 * gy - q2 * gx)
        n = math.sqrt(ax * ax + ay * ay + az * az)
        if n > 1e-6 and abs(n - 9.81) < 3.0:  # reject strong linear acceleration
            ax, ay, az = ax / n, ay / n, az / n
            _2q0, _2q1, _2q2, _2q3 = 2 * q0, 2 * q1, 2 * q2, 2 * q3
            _4q0, _4q1, _4q2 = 4 * q0, 4 * q1, 4 * q2
            _8q1, _8q2 = 8 * q1, 8 * q2
            q0q0, q1q1, q2q2, q3q3 = q0 * q0, q1 * q1, q2 * q2, q3 * q3
            s0 = _4q0 * q2q2 + _2q2 * ax + _4q0 * q1q1 - _2q1 * ay
            s1 = _4q1 * q3q3 - _2q3 * ax + 4 * q0q0 * q1 - _2q0 * ay - _4q1 + _8q1 * q1q1 + _8q1 * q2q2 + _4q1 * az
            s2 = 4 * q0q0 * q2 + _2q0 * ax + _4q2 * q3q3 - _2q3 * ay - _4q2 + _8q2 * q1q1 + _8q2 * q2q2 + _4q2 * az
            s3 = 4 * q1q1 * q3 - _2q1 * ax + 4 * q2q2 * q3 - _2q2 * ay
            sn = math.sqrt(s0 * s0 + s1 * s1 + s2 * s2 + s3 * s3)
            if sn > 0:
                qd0 -= self.beta * s0 / sn
                qd1 -= self.beta * s1 / sn
                qd2 -= self.beta * s2 / sn
                qd3 -= self.beta * s3 / sn
        q0 += qd0 * dt
        q1 += qd1 * dt
        q2 += qd2 * dt
        q3 += qd3 * dt
        n = math.sqrt(q0 * q0 + q1 * q1 + q2 * q2 + q3 * q3)
        self.q = (q0 / n, q1 / n, q2 / n, q3 / n)
        return self.q


# Raw AURA sensor axes -> body frame (x forward, y left, z up). Each entry: (raw_index, sign).
# Determined experimentally on AURA: raw frame is right-handed
# X = right, Y = up, Z = back (toward the wearer). xr-tools documents "X = left", which would be
# left-handed; on AURA, mapping raw X as "left" inverted pitch while yaw was correct (2026-12-01).
AXIS_MAP = ((2, -1.0), (0, -1.0), (1, +1.0))


def to_body(v, axis_map=AXIS_MAP):
    return tuple(v[i] * s for i, s in axis_map)
