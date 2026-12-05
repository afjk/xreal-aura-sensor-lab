#!/bin/sh
set -eu
app_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
if [ "$(uname -m)" = arm64 ] && [ -x "$app_dir/aura-sensor-lab-mac" ]; then
    exec "$app_dir/aura-sensor-lab-mac" "$@"
fi
for python in python3 /opt/homebrew/bin/python3 /usr/local/bin/python3 /usr/bin/python3; do
    if "$python" -c 'import sys; sys.exit(sys.version_info < (3, 10))' 2>/dev/null; then
        exec "$python" "$app_dir/sensor_lab.py" "$@"
    fi
done
echo 'Python 3.10以上を用意するか、Releasesの配布ZIPを利用してください。' >&2
exit 1
