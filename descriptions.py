"""Display names and data notes for the channels reported by AURA and Android."""

ANDROID = {
    1: ("加速度", "重力を含むXYZの加速度。静止していても重力に沿う軸に約9.8 m/s²が出ます。"),
    2: ("磁気", "端末座標のXYZ方向の磁場。重力と合わせると磁北の方向を推定できます。"),
    4: ("ジャイロ", "XYZ各軸まわりの角速度。止まっているとゼロに近づきます。"),
    5: ("照度", "センサーに入る光の強さ。単位はルクス（lx）です。"),
    6: ("気圧", "センサーが測る気圧。単位はhPaです。"),
    8: ("近接", "物体がセンサーに近いかを示します。機種によって近・遠の2値です。"),
    9: ("重力", "加速度などからAndroidが推定した、端末座標の重力ベクトルです。"),
    10: ("線形加速度", "重力成分を除いてAndroidが推定した、端末の並進加速度です。"),
    11: ("回転ベクトル", "加速度・ジャイロ・磁気を融合した姿勢。x、y、z、wはクォータニオンです。"),
    12: ("相対湿度", "センサー位置の相対湿度です。"),
    13: ("温度", "端末のこのチャンネルが報告する温度。筐体内のセンサー値も含みます。"),
    14: ("磁気・未校正", "XYZの磁場とバイアス欄。グラスの推定方位は磁気の歪みに影響されます。"),
    15: ("相対姿勢", "磁場を使わない回転ベクトル。向きの変化は追えますが、絶対方位は徐々にずれます。"),
    16: ("ジャイロ・未校正", "XYZの角速度に続き、利用可能ならXYZのバイアス推定値が入ります。"),
    20: ("地磁気姿勢", "加速度と磁気から求める回転ベクトル。ジャイロを使わない推定です。"),
    22: ("傾き検知", "端末の向きに大きな傾きが検知された時に届くイベントです。"),
    27: ("画面方向", "Androidが分類した画面の向き。連続した角度とは別の値です。"),
    29: ("静止検知", "端末が静止したことを知らせるイベント。連続サンプリングではありません。"),
    30: ("動き検知", "端末の動きを知らせるイベント。連続サンプリングではありません。"),
    34: ("装着検知", "グラスが装着中かを示すイベント。Androidでは1が装着、0が取り外しです。"),
    35: ("加速度・未校正", "重力を含むXYZ加速度に続き、利用可能ならバイアス推定値が入ります。"),
}

DIRECT = {
    52998: ("メインIMU", "主IMUの1パケット。角速度XYZ、加速度XYZ、温度を含みます。"),
    52992: ("サブIMU", "グラスの2基目のIMU。主IMUとサンプル時刻や取り付け位置が異なります。"),
    52994: ("磁気", "グラスの磁気センサーが報告するXYZの値。直挿しの生値は単位と軸の校正が未確認です。"),
    52996: ("タイミング", "周期イベントの時刻とカウンター。表示同期用と推定されています。"),
    52991: ("ステータスワード", "機器が出す32ビットワードを並べたもの。各ビットの意味は未解読です。"),
}

VENDOR = {
    "com.google.matrix.sensor.proximity": ("近接", "Puck側の近・遠の変化を示す独自センサー。観測値は0と5です。"),
    "com.google.matrix.sensor.ambient_light": ("照度", "Puck側の独自照度チャンネル。先頭が照度の報告値で、追加フィールドの定義は未確認です。"),
    "com.google.matrix.sensor.magnetic_field": ("磁気・校正済み", "Puck側のXYZ方向の磁場。Androidの標準磁気センサーとは別に公開されています。"),
    "com.google.matrix.sensor.magnetic_field_uncalibrated": ("磁気・未校正", "Puck側の磁場XYZと、バイアスの報告値XYZです。"),
    "com.google.sensor.gyro_temperature": ("IMU温度", "IMU内部の温度。室温やバッテリー温度とは別のチャンネルです。"),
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
