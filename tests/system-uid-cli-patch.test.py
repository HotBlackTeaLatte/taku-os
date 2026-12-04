#!/usr/bin/env python3
"""Verify the SYSTEM_UID calling-package framework patch contract offline."""
import hashlib
import importlib.util
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('system_uid_cli', ROOT / 'image/apply-system-uid-cli-patch.py')
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
MANIFEST = json.loads((module.ROOT / 'manifest.json').read_text())
PATCH_FILE = module.ROOT / 'system-uid-cli-package.patch'


class SystemUidCliPatchTest(unittest.TestCase):
    def test_manifest_matches_patch_digest_and_targets(self):
        self.assertEqual(MANIFEST['schema'], 'taku.system-uid-cli-patch/1')
        self.assertEqual(MANIFEST['upstreamCommit'], module.UPSTREAM)
        self.assertEqual(module.digest(PATCH_FILE), MANIFEST['patchSha256'])
        patch_text = PATCH_FILE.read_text()
        touched = {line[6:] for line in patch_text.splitlines()
                   if line.startswith(('--- a/', '+++ b/'))}
        paths = [entry['path'] for entry in MANIFEST['files']]
        self.assertEqual(set(paths), touched)
        self.assertEqual(len(paths), 3)
        self.assertIn('packages/SettingsProvider/src/com/android/providers/settings/SettingsService.java', paths)
        self.assertIn('packages/SettingsProvider/src/com/android/providers/settings/DeviceConfigService.java', paths)
        self.assertIn('cmds/content/src/com/android/commands/content/Content.java', paths)
        self.assertEqual(patch_text.count('+                case Process.SYSTEM_UID: {'), 3)
        self.assertEqual(patch_text.count('+                    return "android";'), 3)

    def test_apply_reapply_verify_and_reject_unexpected_bytes_offline(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            repo = root / module.REPOSITORY
            repo.mkdir(parents=True)
            subprocess.run(['git', '-C', str(repo), 'init', '-q'], check=True)

            # Build minimal synthetic files matching the patch hunks to exercise apply/verify/dirty-guard offline.
            base_files = {}
            after_files = {}
            for entry in MANIFEST['files']:
                rel = entry['path']
                if rel.endswith('Content.java'):
                    header = 'public class Content {'
                    line_no = 542
                elif rel.endswith('DeviceConfigService.java'):
                    header = 'public final class DeviceConfigService extends Binder {'
                    line_no = 715
                else:
                    header = 'final public class SettingsService extends Binder {'
                    line_no = 576
                lines = ['// filler'] * (line_no - 2)
                lines[0] = header
                lines.extend([
                    '                case Process.SHELL_UID: {',
                    '                    return "com.android.shell";',
                    '                }',
                    '',
                    '                default: {',
                    '                    return null;',
                    '                }',
                    '            }',
                ])
                raw = ('\n'.join(lines) + '\n').encode()
                target = repo / rel
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(raw)
                base_files[rel] = raw

            # Apply the real patch once to compute synthetic expected hashes.
            subprocess.run(['git', '-C', str(repo), 'apply', '--whitespace=error', str(PATCH_FILE)], check=True)
            for rel in base_files:
                after_files[rel] = (repo / rel).read_bytes()
            subprocess.run(['git', '-C', str(repo), 'apply', '--reverse', '--whitespace=error', str(PATCH_FILE)], check=True)
            for rel, raw in base_files.items():
                self.assertEqual((repo / rel).read_bytes(), raw)

            synthetic_manifest = {
                'schema': MANIFEST['schema'],
                'upstreamCommit': MANIFEST['upstreamCommit'],
                'patchSha256': MANIFEST['patchSha256'],
                'files': [
                    {
                        'path': rel,
                        'beforeSha256': hashlib.sha256(base_files[rel]).hexdigest(),
                        'afterSha256': hashlib.sha256(after_files[rel]).hexdigest(),
                    }
                    for rel in [e['path'] for e in MANIFEST['files']]
                ],
            }
            manifest_dir = root / 'manifest-dir'
            manifest_dir.mkdir()
            (manifest_dir / 'manifest.json').write_text(json.dumps(synthetic_manifest))
            (manifest_dir / 'system-uid-cli-package.patch').write_bytes(PATCH_FILE.read_bytes())

            check_output = subprocess.check_output

            def revision(command, **kwargs):
                return module.UPSTREAM + '\n' if command[-2:] == ['rev-parse', 'HEAD'] else check_output(command, **kwargs)

            with patch.object(module, 'ROOT', manifest_dir), \
                 patch.object(module.subprocess, 'check_output', side_effect=revision):
                with self.assertRaisesRegex(ValueError, 'not applied'):
                    module.apply(root, root / 'result', verify_only=True)
                record = module.apply(root, root / 'result')
                self.assertTrue(record['sourcePatchVerified'])
                module.apply(root, root / 'result')
                module.apply(root, root / 'result', verify_only=True)
                first = repo / MANIFEST['files'][0]['path']
                dirty = after_files[MANIFEST['files'][0]['path']] + b'// drift\n'
                first.write_bytes(dirty)
                with self.assertRaisesRegex(ValueError, 'Unexpected source bytes'):
                    module.apply(root, root / 'result')
                self.assertEqual(first.read_bytes(), dirty)

    def test_both_image_build_paths_apply_patch(self):
        for script in ('image/build.sh', 'image/emulator/build.sh'):
            source = (ROOT / script).read_text()
            self.assertIn('python3 /taku/image/apply-system-uid-cli-patch.py --source-root /src --results-dir /results', source)
        self.assertIn(
            'python3 /taku/image/apply-system-uid-cli-patch.py --source-root /src --results-dir /results --verify-only',
            (ROOT / 'image/build.sh').read_text(),
        )


if __name__ == '__main__':
    unittest.main()
