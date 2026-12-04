#!/usr/bin/env python3
"""Manifest authorization regression tests; Android enforcement still needs a device."""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[3]
ANDROID = '{http://schemas.android.com/apk/res/android}'
PERMISSION = 'org.agentos.audio.USE_AUDIO'


def manifest(path):
    return ET.parse(ROOT / path).getroot()


class EntryPointSecurityTest(unittest.TestCase):
    def setUp(self):
        self.engine = manifest('system/audio-engine/AndroidManifest.xml')

    def component(self, kind, name):
        return next(node for node in self.engine.findall('application/' + kind)
                    if node.get(ANDROID + 'name') == name)

    def test_engine_start_bind_and_stop_require_signature_permission(self):
        # An action check or onStartCommand token is too late to protect the
        # framework's started-service / FGS timeout state. Gate the component.
        service = self.component('service', '.AudioEngineService')
        self.assertEqual(service.get(ANDROID + 'exported'), 'true')
        self.assertEqual(service.get(ANDROID + 'permission'), PERMISSION)
        permission = next(p for p in self.engine.findall('permission')
                          if p.get(ANDROID + 'name') == PERMISSION)
        self.assertEqual(permission.get(ANDROID + 'protectionLevel'), 'signature')

    def test_both_external_native_clients_request_access(self):
        # Signing alone is insufficient: permission must also be requested.
        for path in ('system/assistant/AndroidManifest.xml',
                     'system/agent-app/modules/taku-home/android/src/main/AndroidManifest.xml'):
            with self.subTest(path=path):
                requested = {p.get(ANDROID + 'name') for p in manifest(path).findall('uses-permission')}
                self.assertIn(PERMISSION, requested)

    def test_shell_keeps_its_separate_protected_bootstrap(self):
        receiver = self.component('receiver', '.AudioBridgeReceiver')
        self.assertEqual(receiver.get(ANDROID + 'exported'), 'true')
        self.assertEqual(receiver.get(ANDROID + 'permission'), 'android.permission.DUMP')

    def test_boot_receiver_is_private_and_only_reminds(self):
        # Decision B: a reboot never re-arms the microphone; the receiver only posts a reminder.
        receiver = self.component('receiver', '.EarBootReceiver')
        self.assertEqual(receiver.get(ANDROID + 'exported'), 'false')
        actions = {a.get(ANDROID + 'name') for a in receiver.iter('action')}
        self.assertEqual(actions, {'android.intent.action.BOOT_COMPLETED'})
        source = (ROOT / 'system/audio-engine/src/org/agentos/audio/EarStore.kt').read_text()
        body = source.split('class EarBootReceiver', 1)[1].split('internal object WakeCue', 1)[0]
        for forbidden in ('startForegroundService', 'startService', 'AudioRecord', 'StandbyVadEngine'):
            self.assertNotIn(forbidden, body)

    def test_recording_requires_local_service_and_confirmation(self):
        service = self.component('service', '.RecordingService')
        self.assertEqual(service.get(ANDROID + 'exported'), 'false')
        self.assertEqual(service.get(ANDROID + 'foregroundServiceType'), 'microphone')
        self.assertEqual(self.component('activity', '.RecordingActivity').get(ANDROID + 'exported'), 'false')

    def test_recording_foreground_promotion_precedes_cancelled_consent_guard(self):
        source = (ROOT / 'system/audio-engine/src/org/agentos/audio/RecordingCapture.kt').read_text()
        start = source.split('override fun onStartCommand', 1)[1].split('private fun action(', 1)[0]
        # No action is the startForegroundService path, unlike the notification's ordinary service actions.
        fgs = start.split('if (started) return START_NOT_STICKY', 1)[1]
        promotion = fgs.index('startForeground(ID, notification()')
        self.assertLess(promotion, fgs.index('if (!RecordingCapture.isCurrent(token)'))
        self.assertLess(promotion, fgs.index('stopSelf()'))
        self.assertLess(fgs.index('if (!RecordingCapture.isCurrent(token)'), fgs.index('RecordingCapture.run('))

    def test_capture_bridges_are_not_an_unprotected_promotion_entry(self):
        for name in ('.LiveCameraBridgeActivity', '.LiveProjectionActivity'):
            with self.subTest(name=name):
                self.assertEqual(self.component('activity', name).get(ANDROID + 'exported'), 'false')


if __name__ == '__main__':
    unittest.main()
