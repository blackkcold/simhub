#!/usr/bin/env python3
"""Unit tests for the local lab CLI; no network or emulator required."""
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CLI = ROOT / "scripts" / "simhub_lab.py"
sys.path.insert(0, str(ROOT / "scripts"))

import simhub_lab as lab  # noqa: E402


class SimhubLabCliTests(unittest.TestCase):
    def test_allocate_port_is_usable_local_port(self):
        port = lab.allocate_port()
        self.assertIsInstance(port, int)
        self.assertGreater(port, 0)
        self.assertLess(port, 65536)

    def test_lab_dir_isolation_and_mode(self):
        with tempfile.TemporaryDirectory() as td:
            old = os.environ.get("SIMHUB_LAB_DIR")
            try:
                os.environ["SIMHUB_LAB_DIR"] = str(Path(td) / "isolated")
                base = lab.lab_dir()
                self.assertTrue(base.is_dir())
                self.assertEqual(base.stat().st_mode & 0o777, 0o700)
                self.assertTrue(str(base).startswith(td))
            finally:
                if old is None: os.environ.pop("SIMHUB_LAB_DIR", None)
                else: os.environ["SIMHUB_LAB_DIR"] = old

    def test_doctor_json_runs_and_reports_required_fields(self):
        with tempfile.TemporaryDirectory() as td:
            env = {**os.environ, "SIMHUB_LAB_DIR": td}
            result = subprocess.run([sys.executable, str(CLI), "doctor", "--json"], capture_output=True, text=True, env=env, timeout=60)
            payload = json.loads(result.stdout)
            self.assertIn("ok", payload)
            self.assertIn("tools", payload)
            self.assertIn("blockers", payload)
            for name in ("python3", "node", "npm", "java", "gradle", "adb", "emulator", "sdkmanager", "flock"):
                self.assertIn(name, payload["tools"])

    def test_clean_dry_run_lists_only_lab_directory(self):
        with tempfile.TemporaryDirectory() as td:
            base = Path(td) / "lab"
            base.mkdir()
            (base / "relay").mkdir()
            (base / "relay" / "x.log").write_text("x", encoding="utf-8")
            env = {**os.environ, "SIMHUB_LAB_DIR": str(base)}
            result = subprocess.run([sys.executable, str(CLI), "clean", "--json"], capture_output=True, text=True, env=env, timeout=30)
            self.assertEqual(result.returncode, 0, result.stderr)
            payload = json.loads(result.stdout)
            self.assertTrue(payload["dryRun"])
            self.assertFalse(payload["deleted"])
            self.assertTrue((base / "relay" / "x.log").exists())
            self.assertTrue(any("relay/x.log" in item for item in payload["items"]))

    def test_bootstrap_dry_run_reports_actions_without_creating_state(self):
        with tempfile.TemporaryDirectory() as td:
            # Ignore host-installed SDK/Gradle tools so missing-tool dry-run
            # reporting is deterministic on both local machines and CI runners.
            env = {**os.environ, "SIMHUB_LAB_DIR": td, "SIMHUB_LAB_ISOLATE": "1",
                   "PATH": "/usr/bin:/bin:/usr/sbin:/sbin"}
            result = subprocess.run([sys.executable, str(CLI), "bootstrap", "--dry-run", "--with-gradle", "--with-emulator", "--install-flock", "--json"],
                                    capture_output=True, text=True, env=env, timeout=60)
            self.assertEqual(result.returncode, 0, result.stderr)
            payload = json.loads(result.stdout)
            self.assertIn("actions", payload)
            self.assertIn("gradle", payload["actions"])
            self.assertIn("emulator", payload["actions"])
            self.assertFalse((Path(td) / "venv").exists())
            self.assertFalse((Path(td) / "tools").exists())

    def test_relay_stop_and_clean_emit_single_json_documents(self):
        with tempfile.TemporaryDirectory() as td:
            env = {**os.environ, "SIMHUB_LAB_DIR": str(Path(td) / "lab")}
            stopped = subprocess.run([sys.executable, str(CLI), "relay", "stop", "--json"],
                                     capture_output=True, text=True, env=env, timeout=30)
            self.assertEqual(stopped.returncode, 0, stopped.stderr)
            self.assertFalse(json.loads(stopped.stdout)["running"])
            cleaned = subprocess.run([sys.executable, str(CLI), "clean", "--yes", "--json"],
                                     capture_output=True, text=True, env=env, timeout=30)
            self.assertEqual(cleaned.returncode, 0, cleaned.stderr)
            payload = json.loads(cleaned.stdout)
            self.assertTrue(payload["deleted"])

    def test_all_flag_aliases_and_min_api_defaults(self):
        import argparse
        from unittest.mock import patch
        parser = lab.build_parser()
        args = parser.parse_args(["all", "--with-ui", "--no-emulator", "--with-p2p"])
        self.assertTrue(args.with_ui and args.with_p2p and args.no_emulator)
        self.assertEqual(lab.resolve_min_api_apis(argparse.Namespace(api=None)), ["29", "30"])
        self.assertEqual(lab.resolve_min_api_apis(argparse.Namespace(api="30")), ["30"])
        parsed = parser.parse_args(["android", "min-api"])
        self.assertIsNone(parsed.api)
        with patch.object(lab, "venv_python", return_value=Path("/bin/true")), \
                patch.object(lab, "run_stage", side_effect=lambda name, *a, **k: {"name": name, "ok": True, "exitCode": 0}):
            stages = lab.stage_web(argparse.Namespace(ui=False, with_ui=True, timeout=1))
        self.assertTrue(any(stage["name"] == "web-ui" for stage in stages))

    def test_android_stage_fails_cleanly_without_sdk(self):
        with tempfile.TemporaryDirectory() as td:
            env = {**os.environ, "SIMHUB_LAB_DIR": td, "SIMHUB_LAB_ISOLATE": "1",
                   "ANDROID_HOME": "", "ANDROID_SDK_ROOT": "",
                   "PATH": "/usr/bin:/bin:/usr/sbin:/sbin"}
            result = subprocess.run([sys.executable, str(CLI), "android", "jvm", "--json"], capture_output=True, text=True, env=env, timeout=30)
            self.assertNotEqual(result.returncode, 0)
            payload = json.loads(result.stdout)
            self.assertEqual(payload["stages"][0]["name"], "android-jvm")
            self.assertIn("missing", payload["stages"][0]["stderr"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
