"""Build, verify, stage and optionally publish the Android development APK."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
LOCAL = ROOT / ".runtime"
ANDROID = ROOT / "android-app"
APK = ANDROID / "app/build/outputs/apk/debug/app-debug.apk"


def verify(apk, base, certificate):
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0"
    info = subprocess.check_output([tools / "aapt.exe", "dump", "badging", apk])
    match = re.match(rb"package: name='cn\.newsanalysis\.brief' versionCode='(\d+)' versionName='([^']+)'", info)
    if not match:
        raise ValueError("Unexpected application ID")
    result = subprocess.check_output([tools / "apksigner.bat", "verify", "--print-certs", apk])
    signers = re.findall(rb"Signer #\d+ certificate SHA-256 digest: ([0-9a-f]+)", result)
    if signers != [certificate.encode()]:
        raise ValueError("Unexpected signing certificate")
    with zipfile.ZipFile(apk) as archive:
        if not any(base.encode() + b"\0" in archive.read(entry)
                   for entry in archive.namelist() if re.fullmatch(r"classes\d*\.dex", entry)):
            raise ValueError("API base missing in APK")
    return int(match[1]), match[2].decode()


def main():
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--stage", action="store_true")
    mode.add_argument("--publish", action="store_true")
    parser.add_argument("--version", help="New versionName, increments versionCode once")
    parser.add_argument("--minimum", type=int, default=1)
    parser.add_argument("--note", action="append", required=True)
    parser.add_argument("--built", action="store_true", help="Verify an already built APK")
    args = parser.parse_args()
    config = json.loads((LOCAL / "update-config.json").read_text(encoding="utf-8-sig"))
    base = (LOCAL / "api-base.txt").read_text(encoding="utf-8-sig").strip().rstrip("/")
    if not re.fullmatch(r"https://[a-zA-Z0-9.-]+(:\d+)?(/brief)?", base):
        raise ValueError("Invalid HTTPS API base")
    if args.version:
        if args.built or not re.fullmatch(r"\d+\.\d+\.\d+(-dev)?", args.version):
            parser.error("Specify a valid new version when building")
        gradle = ANDROID / "app/build.gradle.kts"
        source = gradle.read_text()
        if f'versionName = "{args.version}"' not in source:
            source = re.sub(r"versionCode = (\d+)", lambda m: "versionCode = " + str(int(m[1])+1), source, count=1)
            source = re.sub(r'versionName = "[^"]+"', f'versionName = "{args.version}"', source, count=1)
            gradle.write_text(source)
    if not args.built:
        subprocess.run([ANDROID / "gradlew.bat", "-PapiBase=" + base, ":app:assembleDebug",
                        ":app:testDebugUnitTest", ":app:lintDebug"], cwd=ANDROID, check=True)
    code, name = verify(APK, base, config["certificate"])
    if not 1 <= args.minimum <= code or not 0 < APK.stat().st_size <= 268435456:
        raise ValueError("Invalid minimum or APK size")
    sha = hashlib.sha256(APK.read_bytes()).hexdigest()
    meta = dict(versionCode=code, versionName=name, minSupportedVersion=args.minimum,
                fileSize=APK.stat().st_size, sha256=sha, changelog=args.note,
                downloadUrl=f"/api/v1/app/brief-{code}-{sha}.apk")
    raw = json.dumps(meta, ensure_ascii=False).encode()
    if len(raw) > 32768:
        raise ValueError("Changelog too long")
    stage = LOCAL / f"update-{code}"
    stage.mkdir(exist_ok=True)
    shutil.copyfile(APK, stage / "app.apk")
    (stage / "version").write_bytes(raw)
    print(name, code, sha, flush=True)
    if not (args.stage or args.publish):
        return
    with urllib.request.urlopen(base + "/api/v1/health", timeout=15) as response:
        health = json.load(response)
        if health.get("service") != "brief" or health.get("status") != "ok":
            raise ValueError("Unexpected health response")
    host = config["host"]
    options = ["-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes", "-i", os.path.expanduser(config["key"])]
    remote = f"brief-upload-{code}-{sha[:12]}"
    def ssh(command):
        subprocess.run(["ssh", *options, host, command], check=True)
    ssh(f"mkdir -m 700 -p {remote}")
    subprocess.run(["scp", *options, stage / "app.apk", stage / "version",
                    ROOT / "tools/activate_update.py", ROOT / "tools/enable_updates.py",
                    f"{host}:{remote}/"], check=True)
    ssh(f"cd {remote} && echo '{sha}  app.apk' | sha256sum -c -")
    print(remote)
    if args.stage:
        (LOCAL / "update-stage.txt").write_text(remote, encoding="ascii")
    if args.publish:
        ssh(f"cd {remote} && python3 activate_update.py {base}")


if __name__ == "__main__":
    main()
