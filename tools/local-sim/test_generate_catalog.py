import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from generate_catalog import app_from_apk, main


class GenerateCatalogTest(unittest.TestCase):
    def test_app_from_apk_emits_numeric_version_code(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            apk_path = Path(temp_dir) / "com.example.app_42.apk"
            apk_path.write_bytes(b"test-apk")

            app = app_from_apk(apk_path, "http://10.0.2.2:8080")

            self.assertIsNotNone(app)
            self.assertEqual(42, app["versionCode"])

    def test_main_leaves_the_raw_fallback_unless_a_path_is_given(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            asset_dir = Path(temp_dir) / "local-apks"
            asset_dir.mkdir()
            (asset_dir / "com.example.app_42.apk").write_bytes(b"test-apk")
            raw_output = Path(temp_dir) / "app_store_catalog.json"
            raw_output.write_text("curated copy", encoding="utf-8")

            # 默认只写 local-apks/catalog.json：已跟踪的 raw 目录是手工润色过的，不能被静默覆盖。
            with mock.patch("sys.argv", ["generate_catalog.py", "--asset-dir", str(asset_dir)]):
                main()

            served = json.loads((asset_dir / "catalog.json").read_text(encoding="utf-8"))
            self.assertEqual(42, served["apps"][0]["versionCode"])
            self.assertEqual("curated copy", raw_output.read_text(encoding="utf-8"))

            with mock.patch("sys.argv", ["generate_catalog.py", "--asset-dir", str(asset_dir), "--raw-output", str(raw_output)]):
                main()

            self.assertEqual(42, json.loads(raw_output.read_text(encoding="utf-8"))["apps"][0]["versionCode"])


if __name__ == "__main__":
    unittest.main()
