#!/bin/sh
set -eu
app_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
if [ "$(uname -m)" = arm64 ] && [ -x "$app_dir/aura-sensor-lab-mac" ]; then
    exec "$app_dir/aura-sensor-lab-mac" "$@"
fi
exec python3 "$app_dir/sensor_lab.py" "$@"
