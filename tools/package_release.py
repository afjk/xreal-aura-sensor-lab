"""Build the self-contained Apple Silicon and Windows x64 distribution ZIP."""

import argparse
from hashlib import sha256
from importlib.metadata import distribution
from io import BytesIO
from pathlib import Path
import platform
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory
from urllib.request import urlopen
from zipfile import ZIP_DEFLATED, ZipFile

from PyInstaller import __main__ as pyinstaller


ROOT = Path(__file__).resolve().parents[1]
WINDOWS_PYTHON_URL = "https://www.python.org/ftp/python/3.13.13/python-3.13.13-embed-amd64.zip"
WINDOWS_PYTHON_SHA256 = "8766a8775746235e23cf5aee5027ab1060bb981d93110577adcf3508aa0cbd55"
DESKTOP_FILES = (
    "README.md", "Start-Mac.command", "Start-Windows.cmd", "Start-Glasses-Mac.command",
    "Start-Glasses-Windows.cmd", "Setup-Puck-Mac.command",
    "Setup-Puck-Windows.cmd", "sensor_lab.py", "transport.py", "attitude.py", "attitude.js",
    "aura_imu.py", "dataset_pc.py", "dataset_tool.py", "descriptions.py", "sensor_catalog.json", "puck_input.py", "puck_setup.py", "index.html", "setup.html",
)


def bundle_windows_python(target):
    with urlopen(WINDOWS_PYTHON_URL, timeout=90) as response:
        download = response.read()
    if sha256(download).hexdigest() != WINDOWS_PYTHON_SHA256:
        raise ValueError("Unexpected checksum for Windows embedded Python")
    with ZipFile(BytesIO(download)) as archive:
        archive.extractall(target)
    # Store command files with the Windows line endings used by the Git checkout.
    for path in target.parent.glob("*.cmd"):
        path.write_bytes(path.read_bytes().replace(b"\r\n", b"\n").replace(b"\n", b"\r\n"))


def bundle_macos(target, work):
    pyinstaller.run([
        "--noconfirm", "--onefile", "--name", "aura-sensor-lab-mac",
        "--distpath", str(target), "--workpath", str(work / "work"), "--specpath", str(work),
        "--add-data", f"{ROOT / 'index.html'}:.", "--add-data", f"{ROOT / 'setup.html'}:.",
        "--add-data", f"{ROOT / 'sensor_catalog.json'}:.", "--add-data", f"{ROOT / 'attitude.js'}:.",
        "--add-data", f"{ROOT / 'web'}:web", str(ROOT / "sensor_lab.py"),
    ])
    launcher = target / "aura-sensor-lab-mac"
    subprocess.run(["codesign", "--verify", launcher], check=True)
    subprocess.run([launcher, "--help"], stdout=subprocess.DEVNULL, check=True)
    python_license = Path(sys.base_prefix) / "lib" / f"python{sys.version_info.major}.{sys.version_info.minor}" / "LICENSE.txt"
    shutil.copy2(python_license, target / "licenses" / "CPython-mac.txt")
    installer = distribution("pyinstaller")
    copying = next(path for path in installer.files if path.name == "COPYING.txt")
    shutil.copy2(installer.locate_file(copying), target / "licenses" / "PyInstaller.txt")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if sys.platform != "darwin" or platform.machine() != "arm64":
        parser.error("Run the distribution build with arm64 Python on macOS.")
    if not args.apk.is_file():
        parser.error("A signed APK is required.")
    args.output.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory() as directory:
        work = Path(directory)
        stage = work / "AURA-Sensor-Lab"
        stage.mkdir()
        for name in DESKTOP_FILES:
            shutil.copy2(ROOT / name, stage / name)
        shutil.copytree(ROOT / "licenses", stage / "licenses")
        shutil.copytree(ROOT / "web", stage / "web")
        shutil.copy2(args.apk, stage / "AuraLiveViewer.apk")
        (stage/"docs").mkdir()
        for name in ("dataset.md","recording-benchmarks.md"):
            shutil.copy2(ROOT/"docs"/name,stage/"docs"/name)
        (stage/"tools").mkdir()
        shutil.copy2(ROOT/"tools"/"benchmark_dataset.py",stage/"tools"/"benchmark_dataset.py")
        bundle_windows_python(stage / "python-win")
        bundle_macos(stage, work)

        package = args.output / "AURA-Sensor-Lab.zip"
        with ZipFile(package, "w", ZIP_DEFLATED, compresslevel=5) as archive:
            for entry in sorted(stage.rglob("*")):
                if entry.is_file():
                    archive.write(entry, entry.relative_to(work))
        with ZipFile(package) as archive:
            broken = archive.testzip()
            if broken:
                raise ValueError(f"Corrupt ZIP entry: {broken}")
        shutil.copy2(args.apk, args.output / "AuraLiveViewer.apk")


if __name__ == "__main__":
    main()
