"""Publish a staged release as the unprivileged deployment user."""
import hashlib
import json
from pathlib import Path
import shutil
import tempfile
import urllib.request
import sys


def activate(stage, root, base):
    import fcntl
    with (root / ".publish.lock").open("w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        raw = (stage / "version").read_bytes()
        meta = json.loads(raw)
        code = int(meta["versionCode"])
        digest = hashlib.sha256((stage / "app.apk").read_bytes()).hexdigest()
        name = f"brief-{code}-{digest}.apk"
        if (digest != meta["sha256"] or meta["fileSize"] != (stage / "app.apk").stat().st_size
                or meta["downloadUrl"] != "/api/v1/app/" + name):
            raise ValueError("Invalid upload")
        manifest = root / "version"
        if manifest.exists():
            old = json.loads(manifest.read_bytes())
            if old != meta and old["versionCode"] >= code:
                raise ValueError("Increase versionCode before publishing")
        with tempfile.TemporaryDirectory(dir=root) as tmp:
            temp = Path(tmp) / "upload"
            shutil.copyfile(stage / "app.apk", temp)
            if hashlib.sha256(temp.read_bytes()).hexdigest() != digest:
                raise ValueError("Staged APK changed during publish")
            temp.chmod(0o644)
            temp.replace(root / name)
            url = base + meta["downloadUrl"]
            req = urllib.request.Request(url, headers={"Range": "bytes=0-3"})
            with urllib.request.urlopen(req, timeout=20) as response:
                if response.status != 206 or response.url != url or response.read(4) != b"PK\x03\x04":
                    raise ValueError("APK range check failed")
            temp.write_bytes(raw)
            temp.chmod(0o644)
            temp.replace(manifest)
        with urllib.request.urlopen(base + "/api/v1/app/version", timeout=20) as response:
            if json.load(response) != meta:
                raise ValueError("Published manifest mismatch")
        print("Published", code, digest)


if __name__ == "__main__":
    activate(Path(__file__).resolve().parent, Path("/var/www/brief-updates"), sys.argv[1])
