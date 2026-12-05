"""Sample an attached Android XR Puck from the PC without changing its workload."""

import argparse
import json
import re
import subprocess
import time


def sample(adb, package):
    def shell(*args):
        result = subprocess.run(
            [*adb, "shell", *args], text=True, capture_output=True, timeout=15
        )
        return result.stdout if result.returncode == 0 else ""

    def field(pattern, text, scale=1):
        match = re.search(pattern, text)
        return float(match[1]) * scale if match else None

    pid = shell("pidof", "-s", package).strip()
    mem = shell("dumpsys", "meminfo", pid) if pid.isdigit() else ""
    # utime/stime are ticks. Two samples and CLK_TCK give CPU core utilization.
    stat = shell("cat", "/proc/" + pid + "/stat") if pid.isdigit() else ""
    parts = stat.rpartition(") ")[2].split()
    battery = shell("dumpsys", "battery")
    thermal = shell("dumpsys", "thermalservice")
    gpu = shell("cat", "/sys/class/kgsl/kgsl-3d0/gpubusy").split()
    gpu_percent = None
    if len(gpu) == 2 and all(n.isdigit() for n in gpu):
        busy, total = map(int, gpu)
        if 0 <= busy <= total and total:
            gpu_percent = 100 * busy / total
    return dict(
        monotonic_s=time.monotonic(),
        pid=pid or None,
        cpu_ticks=sum(map(int, parts[11:13])) if len(parts) > 12 else None,
        tick_hz=field(r"(\d+)", shell("getconf", "CLK_TCK")),
        pss_kib=field(r"TOTAL PSS:\s*(\d+)", mem),
        battery_percent=field(r"level:\s*(\d+)", battery),
        battery_c=field(r"temperature:\s*(-?\d+)", battery, 0.1),
        thermal_status=field(r"Thermal Status:\s*(\d+)", thermal),
        gpu_device_percent=gpu_percent,
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("condition", choices=list("ABCDEF"))
    parser.add_argument("--serial")
    parser.add_argument("--duration", type=float, default=30)
    parser.add_argument("--package", default="dev.aura.liveviewer")
    args = parser.parse_args()
    adb = ["adb"] + (["-s", args.serial] if args.serial else [])
    samples = []
    deadline = time.monotonic() + args.duration
    while True:
        s = sample(adb, args.package)
        if samples:
            p = samples[-1]
            if (
                s["pid"] == p["pid"]
                and s["cpu_ticks"] is not None
                and p["cpu_ticks"] is not None
                and s["tick_hz"]
            ):
                s["cpu_percent_one_core"] = (
                    (s["cpu_ticks"] - p["cpu_ticks"])
                    * 100
                    / s["tick_hz"]
                    / (s["monotonic_s"] - p["monotonic_s"])
                )
        samples.append(s)
        if time.monotonic() >= deadline:
            break
        time.sleep(min(2, max(0, deadline - time.monotonic())))
    print(json.dumps(dict(condition=args.condition, samples=samples), indent=2))


if __name__ == "__main__":
    main()
