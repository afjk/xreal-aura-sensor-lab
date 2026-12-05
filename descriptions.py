"""Display names and data notes for the channels reported by AURA and Android."""

import json
from pathlib import Path

CATALOG = json.loads(Path(__file__).with_name("sensor_catalog.json").read_text(encoding="utf-8"))
ANDROID = {int(k): (v["label"], v["meaning"]) for k, v in CATALOG["android"].items()}
VENDOR = {k: (v["label"], v["meaning"]) for k, v in CATALOG["vendor"].items()}
ANDROID_FIELDS = {int(k): (v["fields"], v["unit"]) for k, v in CATALOG["android"].items() if "fields" in v}
VENDOR_FIELDS = {k: (v["fields"], v["unit"]) for k, v in CATALOG["vendor"].items() if "fields" in v}

DIRECT = {
    52998: ("メインIMU", "主IMUの1パケット。角速度XYZ、加速度XYZ、温度を含みます。"),
    52992: ("サブIMU", "グラスの2基目のIMU。主IMUとサンプル時刻や取り付け位置が異なります。"),
    52994: ("磁気", "グラスの磁気センサーが報告するXYZの値。直挿しの生値は単位と軸の校正が未確認です。"),
    52996: ("タイミング", "周期イベントの時刻とカウンター。表示同期用と推定されています。"),
    52991: ("ステータスワード", "機器が出す32ビットワードを並べたもの。各ビットの意味は未解読です。"),
}

def describe(event):
    sensor_type = event.get("type", "")
    name = event.get("name", "")
    label, description = DIRECT.get(event.get("port"), VENDOR.get(sensor_type, ANDROID.get(
        event.get("type_id"), (name, "Androidが公開するチャンネル。生データは機器が報告した順に表示します。"))))
    if name.startswith(("main ", "minor ")):
        label = ("主 " if name.startswith("main ") else "副 ") + label
    elif name.startswith("temperature of ntc"):
        label += " " + name.removeprefix("temperature of ").upper()
    if event.get("wakeup"):
        label += "（Wake-up）"
    event.update(label=label, meaning=description)
