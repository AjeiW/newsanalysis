"""One-time server setup. Run with sudo from the deployment user's shell."""
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time

ROOT = Path("/var/www/brief-updates")
MARKER = "# brief app updates"


def patch(text, prefix):
    if MARKER in text:
        return text
    matches = list(re.finditer(r"(?m)^[ \t]*location\s+(?:\^~\s+)?"
                              + re.escape(prefix) + r"/api/v1/?\s*\{", text))
    if len(matches) != 1:
        raise ValueError("Expected a single existing API location")
    index = matches[0].start()
    route = prefix + "/api/v1/app/"
    block = f"""    {MARKER}
    location = {route}version {{
        alias {ROOT}/version;
        disable_symlinks on;
        default_type application/json;
        add_header Cache-Control "no-store";
    }}
    location ^~ {route} {{
        alias {ROOT}/;
        disable_symlinks on;
        if ($uri !~ "^{route}brief-[0-9]+-[a-f0-9]+[.]apk$") {{ return 404; }}
        types {{ application/vnd.android.package-archive apk; }}
        add_header X-Content-Type-Options nosniff;
    }}

"""
    return text[:index] + block + text[index:]


def main():
    site = Path(sys.argv[1]).resolve(strict=True)
    prefix = sys.argv[2] if len(sys.argv) > 2 else "/brief"
    if prefix not in ("", "/brief") or os.geteuid() != 0:
        raise ValueError("Run with sudo and specify the deployment prefix")
    owner = os.environ["SUDO_USER"]
    original = site.read_text()
    updated = patch(original, prefix)
    if not ROOT.exists():
        ROOT.mkdir(mode=0o755)
        shutil.chown(ROOT, user=owner)
    if ROOT.is_symlink() or ROOT.owner() != owner:
        raise RuntimeError("Unexpected update directory owner")
    if original == updated:
        return
    backup = Path("/var/backups") / ("brief-nginx-" + str(time.time_ns()))
    shutil.copy2(site, backup)
    print("Backup", backup)
    try:
        site.write_text(updated)
        subprocess.run(["nginx", "-t"], check=True)
        subprocess.run(["systemctl", "reload", "nginx"], check=True)
    except BaseException:
        shutil.copy2(backup, site)
        raise


if __name__ == "__main__":
    main()
