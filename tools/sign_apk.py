"""Sign the APK from CI with the repository's Android release key."""

import base64
import json
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory


def main():
    apksigner, unsigned_apk, output_apk = sys.argv[1:]
    config = os.environ.pop("AURA_ANDROID_SIGNING", "")
    if not config:
        raise SystemExit("Set the AURA_ANDROID_SIGNING repository Actions secret.")
    signing = json.loads(config)
    Path(output_apk).parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory() as directory:
        key = Path(directory) / "aura-release.p12"
        key.write_bytes(base64.b64decode(signing["keystore"], validate=True))
        key.chmod(0o600)
        subprocess.run(
            [apksigner, "sign", "--ks", str(key), "--ks-type", "PKCS12", "--ks-key-alias", "aura-release",
             "--ks-pass", "env:AURA_KEYSTORE_PASSWORD", "--out", output_apk, unsigned_apk],
            env={**os.environ, "AURA_KEYSTORE_PASSWORD": signing["password"]},
            check=True,
        )
    subprocess.run([apksigner, "verify", "--print-certs", output_apk], check=True)


if __name__ == "__main__":
    main()
