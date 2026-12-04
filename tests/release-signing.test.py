#!/usr/bin/env python3
"""Release signing: key coverage, key directory checks and generated key sets, without AOSP tools."""
from __future__ import annotations

import importlib.util
import json
import os
import shutil
import subprocess
import tempfile
import unittest
from unittest import mock
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def load(name: str, path: str):
    spec = importlib.util.spec_from_file_location(name, ROOT / path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


SIGN = load("sign_release", "image/sign-release.py")
KEYS = load("make_release_keys", "scripts/make-release-keys.py")
DEV = "build/make/target/product/security/"

APKCERTS = "\n".join([
    f'name="framework-res.apk" certificate="{DEV}platform.x509.pem" private_key="{DEV}platform.pk8"',
    f'name="Settings.apk" certificate="{DEV}platform.x509.pem" private_key="{DEV}platform.pk8"',
    f'name="Contacts.apk" certificate="{DEV}shared.x509.pem" private_key="{DEV}shared.pk8"',
    f'name="Updater.apk" certificate="{DEV}testkey.x509.pem" private_key="{DEV}testkey.pk8"',
    'name="TakuAgent.apk" certificate="PRESIGNED" private_key=""',
    'name="TakuInputMethod.apk" certificate="PRESIGNED" private_key=""',
])
APEXKEYS = "\n".join([
    'name="com.android.tzdata.apex" public_key="a.avbpubkey" private_key="a.pem" container_certificate="a.x509.pem" container_private_key="a.pk8" partition="system"',
    'name="com.google.mainline.apex" public_key="PRESIGNED" private_key="PRESIGNED" container_certificate="PRESIGNED" container_private_key="PRESIGNED" partition="system"',
])
MISC = "avb_enable=true\navb_vbmeta_key_path=external/avb/test/data/testkey_rsa4096.pem\navb_boot_key_path=x.pem\nab_update=true\n"


def plan(apkcerts: str = APKCERTS) -> dict:
    return SIGN.required_keys(SIGN.parse_records(apkcerts), SIGN.parse_records(APEXKEYS), SIGN.parse_properties(MISC))


class ReleaseSigningTests(unittest.TestCase):
    def test_required_keys_follow_the_target_metadata(self) -> None:
        result = plan()
        self.assertEqual(result["problems"], [])
        self.assertEqual(result["keys"], ["platform", "releasekey", "shared"])
        self.assertEqual(result["apex"], ["com.android.tzdata.apex"])
        self.assertEqual(result["avbPartitions"], ["boot", "vbmeta"])
        self.assertEqual(result["presigned"], ["TakuInputMethod.apk", "com.google.mainline.apex"])

    def test_takuagent_is_resigned_with_the_platform_key(self) -> None:
        arguments = SIGN.sign_arguments(Path("/keys"), plan())
        self.assertIn("TakuAgent.apk=/keys/platform", arguments)
        self.assertIn("com.android.tzdata.apex=/keys/apex/com.android.tzdata.pem", arguments)
        self.assertEqual(arguments[arguments.index("--avb_vbmeta_key") + 1], "/keys/avb.pem")
        self.assertEqual(arguments[:3], ["-o", "-d", "/keys"])

    def test_unmapped_or_missing_apps_stop_signing(self) -> None:
        missing = plan(APKCERTS.replace('name="TakuAgent.apk"', 'name="Other.apk"'))
        self.assertTrue(any("TakuAgent.apk is missing" in p for p in missing["problems"]))
        custom = plan(APKCERTS + '\nname="Vendor.apk" certificate="vendor/acme/keys/acme.x509.pem" private_key="vendor/acme/keys/acme.pk8"')
        self.assertTrue(any("Vendor.apk uses a key outside" in p for p in custom["problems"]))

    def test_generated_keys_pass_the_signing_checks(self) -> None:
        if shutil.which("openssl") is None:
            self.skipTest("openssl not installed")
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            target = base / "target_files.zip"
            with zipfile.ZipFile(target, "w") as archive:
                archive.writestr("META/apkcerts.txt", APKCERTS)
                archive.writestr("META/apexkeys.txt", APEXKEYS)
                archive.writestr("META/misc_info.txt", MISC)
            keys = base / "keys"
            self.assertEqual(KEYS.main([str(keys), "--target-files", str(target), "--bits", "2048"]), 0)
            self.assertEqual(oct(keys.stat().st_mode & 0o777), "0o700")
            self.assertEqual(oct((keys / "platform.pk8").stat().st_mode & 0o777), "0o600")
            self.assertFalse(list(keys.glob("*.key.pem")), "temporary PEM keys are removed")
            target_plan = SIGN.read_plan(target)
            SIGN.check_key_directory(keys, [ROOT], target_plan)
            staging = base / "staging"
            staging.mkdir()
            SIGN.stage_keys_for_aosp(keys, staging, target_plan)
            self.assertEqual(oct(staging.stat().st_mode & 0o777), "0o700")
            self.assertFalse((staging / "releasekey.x509.pem").is_symlink())
            self.assertTrue((staging / "releasekey.x509.pem").is_file())
            self.assertTrue((staging / "releasekey.pk8").is_symlink())
            self.assertEqual((staging / "releasekey.pk8").resolve(), (keys / "releasekey.pk8").resolve())
            self.assertTrue((staging / "avb.pem").is_symlink())
            self.assertTrue((staging / "apex/com.android.tzdata.pem").is_symlink())
            self.assertFalse((staging / "apex/com.android.tzdata.x509.pem").is_symlink())
            summary = json.loads((keys / "public-certificates.json").read_text())
            source = base / "src"
            (source / DEV).mkdir(parents=True)
            certificates = SIGN.check_not_development_keys(keys, source, target_plan)
            self.assertEqual(certificates["platform"], summary["certificates"]["platform"])

            # A key directory that holds the public development key is refused.
            shutil.copy(keys / "platform.x509.pem", source / DEV / "platform.x509.pem")
            with self.assertRaisesRegex(SIGN.SigningError, "public AOSP development key"):
                SIGN.check_not_development_keys(keys, source, target_plan)

            # Loose permissions, missing keys and keys inside a protected tree are refused.
            os.chmod(keys / "shared.pk8", 0o644)
            with self.assertRaisesRegex(SIGN.SigningError, "shared.pk8"):
                SIGN.check_key_directory(keys, [ROOT], target_plan)
            os.chmod(keys / "shared.pk8", 0o600)
            (keys / "avb.pem").unlink()
            with self.assertRaisesRegex(SIGN.SigningError, "Missing release keys: avb.pem"):
                SIGN.check_key_directory(keys, [ROOT], target_plan)
            with self.assertRaisesRegex(SIGN.SigningError, "outside"):
                SIGN.check_key_directory(keys, [base], target_plan)

            # The generator refuses a non-empty directory and the repository.
            self.assertEqual(KEYS.main([str(keys), "--bits", "2048"]), 1)
            self.assertEqual(KEYS.main([str(ROOT / "out" / "release-keys-test"), "--bits", "2048"]), 1)
            self.assertFalse((ROOT / "out" / "release-keys-test").exists())

            # The signed OTA must report release-keys and carry the release certificate.
            ota = base / "ota.zip"
            with zipfile.ZipFile(ota, "w") as archive:
                archive.writestr("META-INF/com/android/metadata", "post-build=Taku/x/tokay:17/ID/1:userdebug/release-keys\n")
                archive.writestr("META-INF/com/android/otacert", (keys / "releasekey.x509.pem").read_text())
            self.assertEqual(SIGN.verify_ota(ota, certificates)["signerCertificateSha256"], certificates["releasekey"])
            with zipfile.ZipFile(ota, "w") as archive:
                archive.writestr("META-INF/com/android/metadata", "post-build=Taku/x/tokay:17/ID/1:userdebug/test-keys\n")
                archive.writestr("META-INF/com/android/otacert", (keys / "releasekey.x509.pem").read_text())
            with self.assertRaisesRegex(SIGN.SigningError, "release-keys"):
                SIGN.verify_ota(ota, certificates)

    def test_presigned_v2_stripped_jar_fallback(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            otacert_pem = "-----BEGIN CERTIFICATE-----\nFAKE\n-----END CERTIFICATE-----\n"
            certs = {"releasekey": "r" * 64, "platform": "p" * 64}
            dev_cert = "d" * 64
            google_cert = "f" * 64
            signed_zip = base / "signed-target_files.zip"
            with zipfile.ZipFile(signed_zip, "w") as archive:
                archive.writestr("SYSTEM/build.prop", "ro.build.tags=release-keys\n")
                ota_buf = base / "otacerts.zip"
                with zipfile.ZipFile(ota_buf, "w") as otacerts:
                    otacerts.writestr("releasekey.x509.pem", otacert_pem)
                archive.write(ota_buf, "SYSTEM/etc/security/otacerts.zip")
                archive.writestr("SYSTEM/framework/framework-res.apk", b"framework")
                archive.writestr("SYSTEM_EXT/priv-app/TakuAgent/TakuAgent.apk", b"agent")
                archive.writestr("PRODUCT/app/PrebuiltExchange3Google/PrebuiltExchange3Google.apk", b"presigned")

            def fake_apk_signers(_apksigner: Path, apk: Path, _env: dict[str, str]) -> list[str]:
                data = apk.read_bytes()
                if data == b"presigned":
                    raise subprocess.CalledProcessError(1, "apksigner", stderr="Signature stripped?")
                if data in (b"framework", b"agent"):
                    return [certs["platform"]]
                return [certs["releasekey"]]

            with mock.patch.object(SIGN, "certificate_sha256", return_value=certs["releasekey"]), \
                 mock.patch.object(SIGN, "apk_signers", side_effect=fake_apk_signers), \
                 mock.patch.object(SIGN, "jar_signers", return_value=[google_cert]):
                result = SIGN.verify_signed_target_files(
                    signed_zip, certs, {dev_cert}, Path("/bin/apksigner"), base / "scratch", {},
                    presigned={"PrebuiltExchange3Google.apk"},
                )
            self.assertEqual(result["apksChecked"], 3)
            self.assertEqual(result["presignedV2Stripped"], ["PRODUCT/app/PrebuiltExchange3Google/PrebuiltExchange3Google.apk"])

            # Still rejects presigned APKs if JAR signer matches a development certificate.
            with mock.patch.object(SIGN, "certificate_sha256", return_value=certs["releasekey"]), \
                 mock.patch.object(SIGN, "apk_signers", side_effect=fake_apk_signers), \
                 mock.patch.object(SIGN, "jar_signers", return_value=[dev_cert]):
                with self.assertRaisesRegex(SIGN.SigningError, "development key"):
                    SIGN.verify_signed_target_files(
                        signed_zip, certs, {dev_cert}, Path("/bin/apksigner"), base / "scratch", {},
                        presigned={"PrebuiltExchange3Google.apk"},
                    )

            # Non-presigned APKs never fall back to keytool JAR verification.
            with mock.patch.object(SIGN, "certificate_sha256", return_value=certs["releasekey"]), \
                 mock.patch.object(SIGN, "apk_signers", side_effect=fake_apk_signers), \
                 mock.patch.object(SIGN, "jar_signers", return_value=[google_cert]):
                with self.assertRaises(subprocess.CalledProcessError):
                    SIGN.verify_signed_target_files(
                        signed_zip, certs, {dev_cert}, Path("/bin/apksigner"), base / "scratch", {},
                        presigned=set(),
                    )


if __name__ == "__main__":
    unittest.main()
