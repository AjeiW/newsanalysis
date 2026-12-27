import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import MagicMock, patch
import sys

from tools import activate_update, enable_updates


class UpdateDeployment(unittest.TestCase):
    def test_insert_once_and_reject_ambiguous_sites(self):
        original = "server {\n    location ^~ /brief/api/v1/ {\n    }\n}\n"
        site = enable_updates.patch(original, "/brief")
        self.assertEqual(enable_updates.patch(site, "/brief"), site)
        self.assertIn("location = /brief/api/v1/app/version", site)
        self.assertIn("disable_symlinks on", site)
        for bad in ("server {}", original * 2):
            with self.assertRaises(ValueError):
                enable_updates.patch(bad, "/brief")

    def test_activation(self):
        with tempfile.TemporaryDirectory() as folder, patch.dict(sys.modules, fcntl=MagicMock()):
            root = Path(folder)
            stage = root / "staging"
            stage.mkdir()
            data = b"PK\x03\x04"
            sha = hashlib.sha256(data).hexdigest()
            meta = dict(versionCode=9, fileSize=len(data), sha256=sha,
                        downloadUrl=f"/api/v1/app/brief-9-{sha}.apk")
            raw = json.dumps(meta).encode()
            base = "https://example.org"
            (stage / "version").write_bytes(raw)
            (stage / "app.apk").write_bytes(data)
            manifest = root / "version"
            manifest.write_text('{"versionCode":8}')
            with patch("urllib.request.urlopen") as request:
                response = request.return_value.__enter__.return_value
                response.status = 200
                with self.assertRaises(ValueError):
                    activate_update.activate(stage, root, base)
                self.assertEqual(json.loads(manifest.read_bytes())["versionCode"], 8)
                response.status = 206
                response.url = base + meta["downloadUrl"]
                response.read.side_effect = [data, raw]
                activate_update.activate(stage, root, base)
                self.assertEqual(manifest.read_bytes(), raw)
                manifest.write_text('{"versionCode":10}')
                with self.assertRaises(ValueError):
                    activate_update.activate(stage, root, base)
                (stage / "app.apk").write_bytes(b"bad")
                with self.assertRaisesRegex(ValueError, "Invalid upload"):
                    activate_update.activate(stage, root, base)
