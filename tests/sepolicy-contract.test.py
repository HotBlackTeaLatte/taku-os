#!/usr/bin/env python3
"""Static contract checks for enforcing Taku SELinux policies (Android 17 / API 37)."""
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SEPOLICY_DIR = ROOT / 'image/sepolicy'


class SepolicyContractTests(unittest.TestCase):
    def read_te(self, name):
        return (SEPOLICY_DIR / name).read_text(encoding='utf-8')

    def test_no_permissive_or_su_domains_in_sepolicy_or_init_rc(self):
        for path in sorted(SEPOLICY_DIR.glob('*.te')):
            text = path.read_text(encoding='utf-8')
            self.assertNotRegex(text, r'(?m)^\s*permissive\b', path.name)
            self.assertNotIn('u:r:su:s0', text, path.name)
        for rc in (ROOT / 'image/runtime/taku-runtime.rc', ROOT / 'adapters/magpie-runtime/taku-magpie.rc'):
            text = rc.read_text(encoding='utf-8')
            self.assertNotIn('u:r:su:s0', text, rc.name)

    def test_android17_platform_apps_use_platform_app_all(self):
        """Android 17 splits targetSdk<=36 platform-signed apps into platform_app_36."""
        bare_platform_app = re.compile(r'\bplatform_app\b')
        for path in sorted(SEPOLICY_DIR.glob('*.te')):
            lines = [line.split('#', 1)[0] for line in path.read_text(encoding='utf-8').splitlines()]
            for index, line in enumerate(lines, 1):
                self.assertIsNone(
                    bare_platform_app.search(line),
                    f'{path.name}:{index} uses bare platform_app instead of platform_app_all (misses platform_app_36)',
                )
        self.assertIn('allow platform_app_all taku_broker:unix_stream_socket connectto;', self.read_te('platform_app.te'))
        broker = self.read_te('taku_broker.te')
        self.assertIn('platform_app_all', broker)
        self.assertIn('mlstrustedsubject', broker)
        display = self.read_te('taku_display.te')
        self.assertIn('platform_app_all', display)
        self.assertIn('mlstrustedsubject', display)
        self.assertIn('mlstrustedobject', self.read_te('file.te'))

    def test_filesystem_socket_and_netguard_rules_present(self):
        self.assertIn('sock_file', self.read_te('taku_broker.te'))
        self.assertIn('sock_file', self.read_te('taku_display.te'))
        self.assertIn('sock_file', self.read_te('taku_system_app.te'))
        broker = self.read_te('taku_broker.te')
        self.assertIn('allow taku_broker taku_system_app:unix_stream_socket connectto;', broker)
        self.assertIn('allow taku_broker self:unix_stream_socket { create_stream_socket_perms connectto };', broker)
        netguard = self.read_te('taku_netguard.te')
        self.assertIn('allow taku_netguard taku_data_file:dir search;', netguard)
        self.assertIn('allow taku_netguard taku_data_file:file getattr;', netguard)
        runtime_rc = (ROOT / 'image/runtime/taku-runtime.rc').read_text(encoding='utf-8')
        self.assertRegex(runtime_rc, r'service taku_netguard\b[\s\S]*?\bgroup root system\b')

    def test_generic_system_app_and_untrusted_app_have_no_broker_or_data_access(self):
        """C2 (P1-5b) & C3 (P1-6): scope system_app to taku_system_app and block untrusted_app_all."""
        self.assertFalse((SEPOLICY_DIR / 'system_app.te').exists(), 'generic system_app.te must be removed')
        seapp = (SEPOLICY_DIR / 'seapp_contexts').read_text(encoding='utf-8')
        self.assertRegex(
            seapp,
            r'user=system\s+seinfo=platform\s+isPrivApp=true\s+name=org\.agentos\.assistant\s+domain=taku_system_app\s+type=system_app_data_file',
        )
        bare_system_app = re.compile(r'\bsystem_app\b')
        untrusted_rx = re.compile(r'\buntrusted_app(?:_all)?\b')
        for path in sorted(SEPOLICY_DIR.glob('*.te')):
            lines = [line.split('#', 1)[0] for line in path.read_text(encoding='utf-8').splitlines()]
            for index, line in enumerate(lines, 1):
                if line.lstrip().startswith('neverallow'):
                    continue
                self.assertIsNone(
                    bare_system_app.search(line),
                    f'{path.name}:{index} grants rules to generic system_app instead of taku_system_app',
                )
                self.assertIsNone(
                    untrusted_rx.search(line),
                    f'{path.name}:{index} must not grant direct broker/data rules to untrusted_app',
                )

    def test_runtime_secret_isolation_and_agent_worker_domain(self):
        """C1 (P1-5a): isolate plaintext secrets in taku_secret_file and Codex in taku_agent_worker."""
        file_te = self.read_te('file.te')
        self.assertRegex(file_te, r'(?m)^type taku_secret_file\b')
        self.assertNotIn('mlstrustedobject', [l for l in file_te.splitlines() if 'taku_secret_file' in l][0])
        self.assertRegex(file_te, r'(?m)^type taku_codex_exec\b')

        fc = (SEPOLICY_DIR / 'file_contexts').read_text(encoding='utf-8')
        for secret_dir in (
            r'/data/local/agentos/magpie(/.*)?',
            r'/data/local/agentos/ai/credentials(/.*)?',
            r'/data/local/agentos/private(/.*)?',
        ):
            self.assertRegex(fc, re.escape(secret_dir) + r'\s+u:object_r:taku_secret_file:s0')
        for codex_bin in ('codex', 'codex-aarch64-unknown-linux-musl', 'codex-code-mode-host'):
            self.assertRegex(
                fc,
                r'/\(system_ext\|system/system_ext\)/bin/' + re.escape(codex_bin) + r'\s+u:object_r:taku_codex_exec:s0',
            )

        worker = self.read_te('taku_agent_worker.te')
        self.assertIn('domain_auto_trans(taku_broker, taku_codex_exec, taku_agent_worker)', worker)
        self.assertIn('neverallow { taku_agent_worker taku_system_app } taku_secret_file:', worker)
        self.assertIn('neverallow taku_agent_worker taku_system_app:unix_stream_socket connectto;', worker)
        # No allow rule in any non-broker/magpie policy may reference taku_secret_file.
        for path in sorted(SEPOLICY_DIR.glob('*.te')):
            if path.name in ('file.te', 'taku_broker.te', 'taku_magpie.te'):
                continue
            for index, raw in enumerate(path.read_text(encoding='utf-8').splitlines(), 1):
                line = raw.split('#', 1)[0].strip()
                if line.startswith('neverallow'):
                    continue
                self.assertNotIn(
                    'taku_secret_file',
                    line,
                    f'{path.name}:{index} must not allow taku_secret_file outside taku_broker/taku_magpie',
                )
        # Broker must transition (not execute_no_trans) Codex binaries.
        broker = self.read_te('taku_broker.te')
        self.assertNotIn('taku_codex_exec', broker)
        self.assertIn('r_dir_file(taku_broker, taku_agent_worker)', broker)
        self.assertIn('allow taku_broker taku_agent_worker:process', broker)
        self.assertIn('allow taku_broker taku_secret_file:dir create_dir_perms;', broker)
        self.assertIn('allow taku_magpie taku_secret_file:dir create_dir_perms;', self.read_te('taku_magpie.te'))

        runtime_rc = (ROOT / 'image/runtime/taku-runtime.rc').read_text(encoding='utf-8')
        restore_idx = runtime_rc.index('restorecon_recursive /data/local/agentos')
        for d in ('/data/local/agentos/magpie', '/data/local/agentos/ai/credentials', '/data/local/agentos/private'):
            self.assertIn(f'mkdir {d} 0700 system system', runtime_rc[:restore_idx])

        self.assertRegex(
            fc,
            r'/\(system_ext\|system/system_ext\)/bin/taku-magpie-gate\s+u:object_r:taku_magpie_exec:s0',
        )
        magpie_rc = (ROOT / 'adapters/magpie-runtime/taku-magpie.rc').read_text(encoding='utf-8')
        self.assertRegex(magpie_rc, r'service taku_magpie\b[\s\S]*?\bgroup 2950 system inet\b')
        self.assertIn('rm /data/local/agentos/magpie/gateway.key', magpie_rc)


if __name__ == '__main__':
    unittest.main()
