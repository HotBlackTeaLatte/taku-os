#!/usr/bin/env python3
"""Exercise proxy ownership migration with isolated files and a stub package manager."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = (ROOT / 'image/runtime/start').read_text()
BLOCK = SOURCE[SOURCE.index('        proxy=/data/local/agentos/network-proxy'):SOURCE.index('        # Retry the same product bindings')]
DEFAULT = 'http://127.0.0.1:7890'

class ProxyPolicyTest(unittest.TestCase):
    def check_policy(self, installed, current, marked, expected, expected_marker):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            proxy, marker = root / 'network-proxy', root / 'network-proxy.auto'
            if current is not None:
                proxy.write_text(current + '\n')
            if marked:
                marker.touch()
            script = 'set -eu\npm() { printf "%s\\n" "$PACKAGES"; }; log() { :; };\n' + BLOCK.replace('/data/local/agentos', tmp)
            result = subprocess.run(['sh', '-c', script], env={**os.environ, 'PACKAGES': 'package:com.follow.clash' if installed else ''}, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(proxy.read_text().strip() if proxy.exists() else None, expected)
            self.assertEqual(marker.exists(), expected_marker)

    def test_new_automatic_setting(self):
        self.check_policy(True, None, False, DEFAULT, True)
    def test_absent_system_app_does_not_create_setting(self):
        self.check_policy(False, None, False, None, False)
    def test_automatic_setting_is_removed_with_system_app(self):
        self.check_policy(False, DEFAULT, True, None, False)
    def test_automatic_setting_is_kept_with_system_app(self):
        self.check_policy(True, DEFAULT, True, DEFAULT, True)
    def test_unmarked_setting_is_not_reclassified(self):
        self.check_policy(True, DEFAULT, False, DEFAULT, False)
    def test_unmarked_setting_survives_without_system_app(self):
        self.check_policy(False, DEFAULT, False, DEFAULT, False)
    def test_manual_override_releases_automatic_ownership(self):
        for installed in (False, True):
            with self.subTest(installed=installed):
                self.check_policy(installed, 'http://127.0.0.1:8888', True, 'http://127.0.0.1:8888', False)
    def test_unmarked_custom_setting_survives(self):
        self.check_policy(False, 'http://127.0.0.1:8888', False, 'http://127.0.0.1:8888', False)

if __name__ == '__main__':
    unittest.main()
