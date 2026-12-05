#!/bin/sh
set -eu

project_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
apk="$project_dir/build/outputs/apk/debug/AuraLiveViewer-debug.apk"
if [ ! -f "$apk" ]; then
    printf 'Build the viewer first. See %s/README.md\n' "$project_dir" >&2
    exit 1
fi

package=dev.aura.liveviewer
key=$(openssl rand -hex 16)
adb install -r "$apk" >&2
adb shell pm grant "$package" android.permission.CAMERA
port=$(adb forward --no-rebind tcp:0 tcp:18766)
keep_forward=false
trap 'if [ "$keep_forward" = false ]; then adb forward --remove "tcp:$port"; fi' EXIT

adb shell am force-stop "$package"
adb shell am start -W -n "$package/.ViewerActivity" --es key "$key" >&2
base="http://127.0.0.1:$port"
attempt=0
while ! curl -fsS --max-time 1 "$base/" >/dev/null 2>&1; do
    attempt=$((attempt + 1))
    if [ "$attempt" -ge 12 ]; then
        adb shell am force-stop "$package"
        printf 'The viewer did not start. Check that the Puck is awake and unlocked.\n' >&2
        exit 1
    fi
    sleep 1
done

keep_forward=true
url="$base/#$key"
printf '%s\n' "$url"
if [ "${1:-}" != '--no-open' ] && ! open "$url"; then
    open -a Safari "$url"
fi
