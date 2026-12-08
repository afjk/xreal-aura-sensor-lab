# AURA Sensor Lab
<img width="1920" height="1130" alt="image" src="https://github.com/user-attachments/assets/69138a84-9ae6-45ae-b350-4a25788215f7" />

XREAL AURAのセンサー値をブラウザで見ながら、プログラムで処理しやすいUTF-8のJSON Linesに記録できます。ビューアは `127.0.0.1` で動作します。XREALの非公式ツールです。

## 起動

### グラスとCompute Puckだけで見る

スタンドアロン表示に対応した `AuraLiveViewer.apk` を一度Puckにインストールしてください。以後はグラスをPuckのグラス用ポートにつなぎ、Android XRのアプリ一覧から **AURA Live Viewer** を開くと、PC接続やADBを使わずに確認できます。

ウィンドウを移動するには、外枠の辺にポインターを合わせ、枠が光ったらピンチしたまま目的の位置へドラッグして離します。四隅をつかむとサイズを変更できます。

ホームにはMac・Windows版と共通のライブギャラリーが開きます。カードを選ぶと、グラスとPuckの3D姿勢・コンパス、6DoFの軌跡、左右の手の3D骨格、RGB・深度、GNSS衛星、入力、センサー波形と生の値を詳しく見られます。初回は画面上のボタンから必要な権限を許可してください。単体モードでは「Puck入力」を開くと、物理タッチパッド（IQS9150）に触れた指の位置を表示します。ホームでも「タッチパッドを計測」で有効にできます。計測中の画面操作には手のピンチを使い、「計測を終了」または「戻る」でパッドのカーソル操作に戻ります。単体で画像と生センサーを保存するには「データセット収録」を開きます。

### MacまたはWindowsで見る

Apple Silicon MacとWindows x64向けの配布版は[Releases](https://github.com/afjk/xreal-aura-sensor-lab/releases)から `AURA-Sensor-Lab.zip` を取得し、展開して `Start-Mac.command` または `Start-Windows.cmd` を開きます。配布ZIPにはPuck用APKが入っています。

**グラスだけで使う場合**は、Macでは `Start-Glasses-Mac.command`、Windowsでは `Start-Glasses-Windows.cmd` を開き、データ通信対応のUSB-Cケーブルでグラスを直接つないでください。接続を待ってから、グラスの姿勢・方位・センサー波形を表示します。ADBやAPKのインストールは不要です。

### ソースから起動

このリポジトリを取得し、Python 3.10以上を用意します。Pythonパッケージの追加は不要です。Macでは `Start-Mac.command`、Windowsでは `Start-Windows.cmd` を開きます。ターミナルからは `python3 sensor_lab.py`、Windowsでは `py -3 sensor_lab.py` でも起動できます。

Puckを使う場合は、先に[専用APKをビルド](#puck用apkをソースからビルド)します。グラスをPCに直挿しする場合は、そのまま起動できます。

| 接続 | 手順 | 取得内容 |
|---|---|---|
| グラス直挿し | 通常ランチャーで自動検出。直挿し専用ランチャーまたは `--mode glasses` でも起動可能 | IMU 2基、磁気、タイミング、未解読ステータス。元のUSB Ethernetパケットも保存 |
| Puck | グラスをPuck右側のグラス用ポートに接続。Mac/PCをPuckの充電ポートに接続。PuckでUSBデバッグを有効化し、初回だけPCを許可 | Puckのセンサーとグラスの動的センサー。グラスの6DoF・手の関節・RGB・深度をライブ表示 |

Puck接続では、ADBがなければ初回にGoogle公式Platform-Toolsから取得し、APKをUSB経由でインストールします。Android Studioは不要です。開始時はPuckをロック解除してください。Windowsの直挿しはUSB NCM標準ドライバーがあるWindows 11を対象としています。WindowsでADBに出てこない場合は、WindowsがPuckのADBインターフェースを認識しているか確認してください。

## Puckセットアップ

初回やAPKの更新時は、Macでは `Setup-Puck-Mac.command`、Windowsでは `Setup-Puck-Windows.cmd` を開きます。画面にADBの準備状況とPuckのUSB接続状態が表示されます。Puckに「USBデバッグを許可」のダイアログが出たら許可してください。

「APKをインストール」または「APKを更新」を押すと、同梱またはビルド済みのAPKをPuckに転送し、インストール後のファイルを確認します。同じAPKがすでに入っていれば、すぐに「ライブビューアを起動」に進めます。通常ランチャーでPuckを認識できない場合も、この画面からUSB接続の準備を続けられます。

開発用APKから初めて配布版に切り替える際に署名の違いが表示された場合は、Puckから開発用のAURA Live Viewerを削除してから、配布版をインストールしてください。配布版どうしは同じ署名を使います。

## ビューア

ビューアの「JSONL記録を開始」を押すと、アプリフォルダの `captures/` に新しいファイルを作ります。取得元とチャンネルを選ぶと、用途、単位、時系列、各成分の値、最新のJSONが表示されます。ビューアのグラフは間引き表示し、ログには取得したサンプルをそのまま書き込みます。

ホームのライブギャラリーには、接続中に利用できる計器のプレビューが並びます。カードを選ぶと各詳細画面に移動します。グラス直挿しでは姿勢・方位とセンサー波形を表示し、Puck接続では利用できる機能に応じてRGB、深度、6DoF、手、GNSS衛星、Puck入力を表示します。

- **姿勢・方位**は、接続中のグラスとPuckを3Dモデルで表示します。コンパスの上がデバイスの前、Nの針がそのデバイスから見た磁北です。グラスはメインIMUと未校正の磁気、PuckはAndroidの回転ベクトルを使います。Puckの前はAndroidセンサー座標の+Yです。GPSで磁気偏角が取得できると真北基準の方位も表示します。
- **グラスの6DoF**は、Puck接続時にAndroid XRが追跡したグラスのXYZ位置と回転を表示します。グラスの3Dモデル、現在位置からの向きを示す矢印、表示中の直近30秒の軌跡を確認できます。「現在位置を原点にする」はビューアの相対表示だけに反映されます。
- **GPS**の3D天空図は、Puckから見た衛星の方位角と仰角を半球上に表示します。ドラッグまたは矢印キーで視点を回せます。衛星ごとの信号強度と測位への使用状況は一覧で確認できます。測位中は緯度・経度、精度、楕円体高、速度、移動方位、磁気偏角も表示します。
- GPSページで**「地図を表示」**を押すと、世界各地の道路地図にPuckの位置と水平精度の円を表示します。地図を移動した後は「測位位置に戻る」で追従を再開できます。地図を開くとPCまたはPuckが表示地域の画像をOpenStreetMapから取得します。APIキーは不要です。衛星の天空図と数値はオフラインでも利用できます。[OpenStreetMapのタイル利用条件](https://operations.osmfoundation.org/policies/tiles/)
- **Puck入力**はタッチパッドの生座標、指ごとのスロット、圧力と本体ボタンの押下・解放を表示します。画面座標への変換前の値を使い、Puckがロックされると入力の記録を止めます。
- **手のトラッキング**はグラスが見ている左右の手を、それぞれ最大26関節の3D骨格で表示します。視点を変えて奥行きを確認でき、手が視界から外れると最後に検出した時刻が表示されます。Puckでホームや別のアプリを開くとXR追跡が停止するため、6DoFまたは手のタブから「Puckでビューアを前面に戻す」を押せます。
- **バッテリー**はPuck接続時に残量と充電状態をヘッダーに表示します。

## データセット収録

PuckをPCにUSB接続して「データセット収録」を開くと、データをそのPCのストレージへ直接保存します。Puckにグラスだけをつなぎ、ランチャーからAURA Live Viewerを開いた場合はPuckの内部ストレージに保存します。PC・Puckとも、出力するディレクトリと画像・JSONLの形式は共通です。

1. Puckでカメラ・位置情報・頭部追跡を許可し、グラスを装着します。画面に「データセット収録」が出るAPKとPCビューアを組み合わせてください。
2. 保存先、対象センサー、RGB解像度、JPEG品質、RGBとDepthそれぞれの収録FPSを選びます。PCでは保存先フォルダのパス、Puckではアプリの `datasets/` 内に作る任意のサブフォルダ名を入力します。FPSは保存頻度の上限で、選択肢はカメラの公開能力から生成します。「ネイティブ頻度」は受信した画像をすべて収録対象とします。
3. 「収録開始」を押します。収録時間、使用量、空き容量、各カメラの実効FPS、欠落、センサーチャンネル数、頭部の追跡状態を確認できます。「軽量収録」はプレビューとダッシュボード用の描画を抑えます。
4. 歩行時はAURA Live Viewerを前面に保ちます。「収録停止」を押し「収録終了」を確認してください。Puckのスリープや別アプリへの移動によりActivityが一時停止すると、不完全な収録として終了します。強制終了後も収録済みファイルを検査できます。

Macでの検査・転送例です。Windowsは `Start-Windows.cmd` に置き換えます。ソースからは `python3 dataset_tool.py validate …` も使えます。検査はオフラインで動作します。

```sh
./Start-Mac.command dataset validate /path/to/capture_directory
./Start-Mac.command dataset validate /path/to/capture_directory --json
# 収録後にPuckをUSB接続し、デフォルト保存先の収録一覧を取得
./Start-Mac.command dataset export
# 一覧に表示されたディレクトリ名を指定。サブフォルダを使った場合は --folder で指定
./Start-Mac.command dataset export capture_YYYYMMDD_HHMMSS_UUID --destination ./datasets
```

撮影時刻、アプリ受信時刻、6DoFの読み取り時刻は個別に保存します。RGB・Depthの同期やカメラとヘッドの位置関係は、実機の公開情報に依存します。詳細は[ファイル形式・クロック](docs/dataset.md)と[実機ベンチマーク・再現手順](docs/recording-benchmarks.md)を参照してください。

## コマンド例

リポジトリのルートで実行します。Windowsでは `Start-Windows.cmd`、Pythonから直接起動する場合は `python3 sensor_lab.py` に読み替えられます。

```sh
# Puckで取得し、標準出力をプログラムに渡す
./Start-Mac.command --mode puck --stdout

# APKのセットアップ画面を開く
./Start-Mac.command --setup-puck

# 直挿しで10秒間記録する
./Start-Mac.command --mode glasses --stdout --duration 10 > aura.jsonl

# Puckで深度の元データもテキストログに含める
./Start-Mac.command --mode puck --depth --log session.jsonl

# カメラを起動せず、標準出力とファイルへ記録する
./Start-Mac.command --mode puck --no-camera --stdout --log session.jsonl
```

`--log` は新規ファイルを作成します。`--stdout` は標準出力にJSONLだけを流し、カメラは `--depth` 指定時に起動します。`--no-gps`、`--no-input`、`--no-hands`、`--no-6dof` でそれぞれGPS、物理入力、手、グラスの6DoFの取得を無効にします。`--no-open` でURLの表示だけにできます。終了はターミナルで `Ctrl+C` です。

直挿しでは `169.254.2.1` と `169.254.1.1` を調べます。OSで別のアドレスとして認識される環境では `--host` で明示できます。WindowsでUSB Ethernet自体が見えない場合は、デバイスマネージャーでUSB NCMネットワークアダプターを確認してください。

## JSON Lines

1行が1個のJSONオブジェクトです。`kind` でイベントの種類を区別します。

```jsonl
{"kind":"sensor","schema":"aura.sensor.v1","source":"glasses","sensor":"glasses/usb/imu_main","fields":["gx","gy","gz","ax","ay","az","temperature"],"units":["rad/s","rad/s","rad/s","m/s²","m/s²","m/s²","°C"]}
{"kind":"sample","schema":"aura.sensor.v1","source":"glasses","sensor":"glasses/usb/imu_main","transport":"usb_ethernet","clock":"aura_device","device_time_ns":"51040433523","host_unix_ns":"1796451800000000000","values":[0.007,-0.047,0.010,-0.252,9.644,1.781,21.8125]}
```

- `sensor` で定義とサンプルを結び付けます。`fields` と `units` が未定義の値は、Androidの `SensorEvent.values` または未解読の機器値の順序を保持します。
- `device_time_ns`、`host_unix_ns`、`host_monotonic_ns` は桁落ちを避けるため10進文字列です。`clock` は機器時刻の種類です。グラス直挿し、Androidセンサー、カメラの時計は自動同期しません。
- 直挿しの `raw_hex` はヘッダーを含む受信パケットの16進表記です。非有限浮動小数点は `values` に `null` を入れ、直挿しではパケット、Puckでは `nonfinite_float32_hex` に元のビットを残します。
- `--depth` の `depth_frame.data` は、`width × height` の16ビット符号なしリトルエンディアン画素を並べたBase64です。下位13ビットがmm、上位3ビットが信頼度コードです。Camera2で距離マップが変化したフレームを取得し、転送で飛ばした番号は `skipped_frames` に入ります。RGBはライブプレビューです。
- Puckの位置は `gps_fix`、測位状態と衛星は `gps_status` と `gps_satellites` です。`cached` はPuckに保存されていた最後の測位結果を示します。
- `input_inventory` はデバイス名・座標範囲・キー一覧、`input_raw` はタッチパッドのカーネルイベント、`touch` は同時接触点、`button` はボタンの押下・解放です。入力の機器時刻はLinuxの単調増加時計です。`battery_status` は残量・充電状態・電圧・温度を含みます。
- `hand_frame` は左右のトラッキング状態と各関節の位置・回転です。位置はAndroid XRのローカル座標（m）、回転は `[x,y,z,w]` のクォータニオンです。イベントの時刻はアプリがその姿勢を読んだ機器時刻です。
- `head_pose` はグラスの6DoFです。`pose.position` はAndroid XRのローカル座標 `[x,y,z]`（m）、`pose.rotation` はクォータニオン `[x,y,z,w]` です。追跡が失われると `pose` は `null` になります。`session_id` は手と6DoFを同じXRセッションで対応付ける識別子です。
- Puckで取得できるイベントは端末・ファームウェア・権限・接続状態によります。`sensor.registered` に購読可否、バッファが追いつかない場合は `gap` に欠落数が入ります。

ビューア起動中はHTTPからも最新のメタデータとリアルタイムJSONLを読めます。起動URLの `#` 以降を `X-Viewer-Key` に指定します。

```sh
curl -NsS -H 'X-Viewer-Key: 起動URLのキー' http://127.0.0.1:ポート/api/raw
```

## Puck用APKをソースからビルド

リポジトリのルートで、Android SDK Platform 37.2とJDK 17以上を設定して実行します。Android SDKのパスは `ANDROID_HOME` に設定できます。

```sh
./gradlew -p puck_live_viewer assembleDebug
```

Windowsでは `gradlew.bat -p puck_live_viewer assembleDebug` を実行します。ビューアはビルド出力の `puck_live_viewer/build/outputs/apk/debug/AuraLiveViewer-debug.apk` を自動で使います。別のAPKを指定する場合は `--apk` を使います。

## 開発

```sh
python3 -m unittest -v
```

AURAのIMUパケット形式は0xcaff/xr-toolsを参考にしました。付属のライセンス文書は [xr-tools](licenses/xr-tools-MIT.txt) と [Gradle Wrapper](licenses/gradle-wrapper-Apache-2.0.txt) です。

## Releaseの公開

GitHubでこのワークフローを含むコミットにタグを付けてReleaseを公開すると、[Build release assets](.github/workflows/release.yml) が署名済みの `AuraLiveViewer.apk` と、それを同梱した `AURA-Sensor-Lab.zip` をReleaseに添付します。Actionsタブの手動実行では、公開せずに同じ2ファイルを実行結果から取得できます。

APKの署名にはリポジトリのActions Secret `AURA_ANDROID_SIGNING` を使います。配布済みのAPKを上書き更新できるよう、Release間で同じ鍵を維持してください。
