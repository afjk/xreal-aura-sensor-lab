# AURA Live Viewer

Compute PuckをMacにUSBでつなぎ、AURAの前方カメラと深度画像をブラウザでリアルタイムに表示する。映像はADBで転送され、ファイルには記録しない。

1. グラスをPuck右側のグラス用ポートにつなぐ。MacをPuckの充電ポートにつなぎ、USBデバッグを有効にしてロックを解除する。
2. Android SDKとJDKを設定し、リポジトリのルートでビルドする。

   ```sh
   export ANDROID_HOME="$HOME/Library/Android/sdk"
   ./gradlew -p puck_live_viewer assembleDebug
   ```

3. Macで `sh puck_live_viewer/launch.sh` を実行する。Puckにアプリが入り、Macのブラウザが開く。複数のAndroid端末がある場合は `ANDROID_SERIAL` でPuckを選ぶ。
4. 終わったらブラウザの「配信を停止」、またはPuckのビューアの「Stop streaming」を押す。Puckで別のアプリを開くとカメラは一時停止する。

深度の色は0.25 mから6 mまでの距離を表す。黒は深度データなし。RGBと深度はそれぞれの映像で、視野や画素の位置は一致しない場合がある。

Puckから同じ深度データが届き続けると、最後に内容が変わってからの時間を表示する。深度パネルの「再接続」でRGBを表示したまま深度カメラを開き直せる。
