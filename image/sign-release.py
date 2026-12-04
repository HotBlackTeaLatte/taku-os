#!/usr/bin/env python3
"""Sign a Taku OS target-files package with private release keys.

Run after `m target-files-package bacon`, inside the builder container, with the release key
directory mounted read-only from outside the source tree and this repository (see
docs/release-signing.md). Preview builds are signed with the public AOSP test keys, so any app
signed with those keys is trusted as a platform component; this step replaces them.

The tool:
1. reads META/apkcerts.txt, META/apexkeys.txt and META/misc_info.txt and checks that the key
   directory covers every APK key, every APEX payload/container key and the AVB key;
2. re-signs TakuAgent, which the build imports presigned with the development platform key, with
   the release platform key (its trust is a signature match with the platform);
3. runs AOSP sign_target_files_apks, ota_from_target_files and img_from_target_files;
4. verifies the result (release-keys fingerprint, no development keys left, OTA certificates) and
   writes public-only evidence. Private key material is never read beyond passing paths to the
   AOSP tools, and never printed or copied.
"""
from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import re
import shutil
import ssl
import stat
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEV_KEY_DIR = "build/make/target/product/security/"
DEV_APEX_APK_KEYS = ("testkey", "devkey", "media", "shared", "platform", "networkstack", "sdk_sandbox", "bluetooth", "nfc")
# Imported presigned with the development platform key, but must carry the platform signature:
# AGENT_CLIENT, the Permission Center and the gateway trust it by signature match.
PLATFORM_PRESIGNED = ("TakuAgent.apk",)
AVB_KEY = "avb.pem"
AVB_ALGORITHM = "SHA256_RSA4096"


class SigningError(Exception):
    pass


def require(condition: object, message: str) -> None:
    if not condition:
        raise SigningError(message)


def parse_records(text: str) -> list[dict[str, str]]:
    """apkcerts.txt / apexkeys.txt: one record per line of key="value" pairs."""
    records = []
    for line in text.splitlines():
        line = line.strip()
        if not line:
            continue
        fields = dict(re.findall(r'([A-Za-z_]+)="([^"]*)"', line))
        require("name" in fields, f"Malformed signing metadata line: {line}")
        records.append(fields)
    return records


def parse_properties(text: str) -> dict[str, str]:
    values = {}
    for line in text.splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            values[key] = value
    return values


def apex_base(name: str) -> str:
    for suffix in (".apex", ".capex"):
        if name.endswith(suffix):
            return name[: -len(suffix)]
    return name


def required_keys(apkcerts: list[dict[str, str]], apexkeys: list[dict[str, str]],
                  misc_info: dict[str, str], installed_apks: set[str] | None = None) -> dict[str, object]:
    """Which release keys a target needs, derived only from its signing metadata."""
    names = {"releasekey"}
    presigned = []
    problems = []
    records = []
    for record in apkcerts:
        cert = record.get("certificate", "")
        cert_base = (cert[len(DEV_KEY_DIR):-len(".x509.pem")]
                     if cert.startswith(DEV_KEY_DIR) and cert.endswith(".x509.pem") else "")
        if installed_apks is None or record["name"] in installed_apks or (apexkeys and cert_base in DEV_APEX_APK_KEYS):
            records.append(record)
    seen = {record["name"] for record in records}
    for wanted in PLATFORM_PRESIGNED:
        if wanted not in seen:
            problems.append(f"{wanted} is missing from META/apkcerts.txt")
    for record in records:
        name, certificate = record["name"], record.get("certificate", "")
        if name in PLATFORM_PRESIGNED:
            names.add("platform")
        elif certificate in ("PRESIGNED", "EXTERNAL"):
            presigned.append(name)
        elif certificate.startswith(DEV_KEY_DIR) and certificate.endswith(".x509.pem"):
            base = certificate[len(DEV_KEY_DIR):-len(".x509.pem")]
            names.add("releasekey" if base == "testkey" else base)
        else:
            problems.append(f"{name} uses a key outside {DEV_KEY_DIR} ({certificate}); "
                            "add a release mapping for it before signing")
    apex = []
    for record in apexkeys:
        if record.get("private_key") == "PRESIGNED" and record.get("container_private_key") == "PRESIGNED":
            presigned.append(record["name"])
            continue
        apex.append(record["name"])
    avb_partitions = []
    if misc_info.get("avb_enable") == "true":
        avb_partitions = sorted(match.group(1) for key in misc_info
                                if (match := re.fullmatch(r"avb_([a-z0-9_]+)_key_path", key)))
    extra_recovery_keys = sorted(misc_info.get("extra_recovery_keys", "").split())
    return {"keys": sorted(names), "apex": sorted(apex), "avbPartitions": avb_partitions,
            "extraRecoveryKeys": extra_recovery_keys, "presigned": sorted(presigned), "problems": problems}


def key_files(plan: dict[str, object]) -> list[str]:
    files = []
    for name in plan["keys"]:
        files += [f"{name}.x509.pem", f"{name}.pk8"]
    for name in plan["apex"]:
        base = apex_base(name)
        files += [f"apex/{base}.pem", f"apex/{base}.x509.pem", f"apex/{base}.pk8"]
    if plan["avbPartitions"]:
        files.append(AVB_KEY)
    return files


def check_key_directory(keys: Path, forbidden_roots: list[Path], plan: dict[str, object]) -> None:
    require(keys.is_absolute(), "The key directory must be an absolute path")
    require(keys.is_dir() and not keys.is_symlink(), f"Key directory not found: {keys}")
    resolved = keys.resolve()
    for root in forbidden_roots:
        root = root.resolve()
        require(resolved != root and root not in resolved.parents,
                f"Release keys must live outside {root}; never in the repository or source tree")
    require(stat.S_IMODE(keys.stat().st_mode) & 0o077 == 0,
            "The key directory must not be readable by group or others (chmod 700)")
    missing = [name for name in key_files(plan) if not (keys / name).is_file()]
    require(not missing, "Missing release keys: " + ", ".join(missing))
    for name in key_files(plan):
        if name.endswith((".pk8", ".pem")) and not name.endswith(".x509.pem"):
            require(stat.S_IMODE((keys / name).stat().st_mode) & 0o077 == 0,
                    f"Private key {name} must not be readable by group or others (chmod 600)")


def certificate_sha256(pem: str) -> str:
    return hashlib.sha256(ssl.PEM_cert_to_DER_cert(pem)).hexdigest()


def check_not_development_keys(keys: Path, source_root: Path, plan: dict[str, object]) -> dict[str, str]:
    """Release certificates, refusing any that equal the source tree's public development key."""
    certificates = {}
    for name in plan["keys"]:
        digest = certificate_sha256((keys / f"{name}.x509.pem").read_text())
        development = source_root / DEV_KEY_DIR / f"{'testkey' if name == 'releasekey' else name}.x509.pem"
        if development.is_file():
            require(digest != certificate_sha256(development.read_text()),
                    f"{name} is the public AOSP development key; generate private keys "
                    "with scripts/make-release-keys.py")
        certificates[name] = digest
    return certificates


def stage_keys_for_aosp(keys: Path, staging: Path, plan: dict[str, object]) -> None:
    """Copy public certificates and symlink private keys so AOSP can chmod/utime certs on :ro mounts."""
    os.chmod(staging, 0o700)
    if plan["apex"]:
        (staging / "apex").mkdir(mode=0o700, exist_ok=True)
    for rel in key_files(plan):
        src = keys / rel
        dst = staging / rel
        if rel.endswith(".x509.pem"):
            shutil.copyfile(src, dst)
            os.chmod(dst, 0o644)
        else:
            os.symlink(src, dst)


def sign_arguments(keys: Path, plan: dict[str, object]) -> list[str]:
    arguments = ["-o", "-d", str(keys)]
    for key_path in plan.get("extraRecoveryKeys", ()):
        arguments += ["-k", f"{key_path}={keys}/releasekey"]
    for name in PLATFORM_PRESIGNED:
        arguments += ["--extra_apks", f"{name}={keys}/platform"]
    for name in plan["apex"]:
        base = apex_base(name)
        arguments += ["--extra_apks", f"{name}={keys}/apex/{base}",
                      "--extra_apex_payload_key", f"{name}={keys}/apex/{base}.pem"]
    for partition in plan["avbPartitions"]:
        arguments += [f"--avb_{partition}_key", str(keys / AVB_KEY), f"--avb_{partition}_algorithm", AVB_ALGORITHM]
    return arguments


def zip_text(archive: zipfile.ZipFile, name: str) -> str:
    require(name in archive.namelist(), f"Missing {name}")
    return archive.read(name).decode("utf-8")


def apk_signers(apksigner: Path, apk: Path, env: dict[str, str]) -> list[str]:
    output = subprocess.run([str(apksigner), "verify", "--print-certs", str(apk)], env=env, check=True,
                            capture_output=True, text=True).stdout
    return re.findall(r"certificate SHA-256 digest: ([0-9a-f]{64})", output)


def jar_signers(apk: Path, env: dict[str, str]) -> list[str]:
    keytool = str(Path(env["JAVA_HOME"]) / "bin/keytool") if "JAVA_HOME" in env else "keytool"
    output = subprocess.run([keytool, "-printcert", "-jarfile", str(apk)], env=env, check=True,
                            capture_output=True, text=True).stdout
    return [digest.replace(":", "").lower() for digest in re.findall(r"SHA256:\s*([0-9A-Fa-f:]+)", output)]


def development_certificates(source_root: Path) -> set[str]:
    directory = source_root / DEV_KEY_DIR
    return {certificate_sha256(path.read_text()) for path in directory.glob("*.x509.pem")} if directory.is_dir() else set()


def verify_signed_target_files(path: Path, certificates: dict[str, str], development: set[str],
                               apksigner: Path, scratch: Path, env: dict[str, str],
                               presigned: set[str] | None = None) -> dict[str, object]:
    """Checks the real APK signatures: none may carry a development certificate."""
    checked = 0
    presigned_set = set(presigned or ())
    v2_stripped_presigned: list[str] = []
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        build = parse_properties(zip_text(archive, "SYSTEM/build.prop"))
        require(build.get("ro.build.tags") == "release-keys", "Signed system does not report release-keys")
        require("SYSTEM/etc/security/otacerts.zip" in names, "Missing OTA certificates")
        with zipfile.ZipFile(io.BytesIO(archive.read("SYSTEM/etc/security/otacerts.zip"))) as otacerts:
            trusted = sorted({certificate_sha256(otacerts.read(n).decode("ascii")) for n in otacerts.namelist()})
        require(trusted == [certificates["releasekey"]], "Signed system trusts OTA certificates other than the release key")
        platform_apks = {name: None for name in ("framework-res.apk", *PLATFORM_PRESIGNED)}
        scratch.mkdir(parents=True, exist_ok=True)
        apk = scratch / "check.apk"
        try:
            for name in names:
                if not name.endswith(".apk") or not name.split("/", 1)[0].isupper():
                    continue
                apk.write_bytes(archive.read(name))
                base = name.rsplit("/", 1)[-1]
                try:
                    signers = apk_signers(apksigner, apk, env)
                except subprocess.CalledProcessError as err:
                    combined = (err.stderr or "") + (err.stdout or "")
                    if base in presigned_set and base not in platform_apks and "Signature stripped?" in combined:
                        signers = jar_signers(apk, env)
                        v2_stripped_presigned.append(name)
                    else:
                        raise
                require(signers, f"{name} has no signer")
                leaked = development.intersection(signers)
                require(not leaked, f"{name} is still signed with a development key")
                if base in platform_apks:
                    platform_apks[base] = signers
                checked += 1
        finally:
            apk.unlink(missing_ok=True)
            shutil.rmtree(scratch, ignore_errors=True)
        for base, signers in platform_apks.items():
            require(signers == [certificates["platform"]], f"{base} is not signed with the release platform key")
    return {
        "buildTags": "release-keys",
        "trustedOtaCertificates": trusted,
        "apksChecked": checked,
        "presignedV2Stripped": v2_stripped_presigned,
    }


def verify_ota(path: Path, certificates: dict[str, str]) -> dict[str, str]:
    with zipfile.ZipFile(path) as archive:
        metadata = parse_properties(zip_text(archive, "META-INF/com/android/metadata"))
        require(metadata.get("post-build", "").endswith("/release-keys"), "Signed OTA fingerprint is not release-keys")
        signer = certificate_sha256(zip_text(archive, "META-INF/com/android/otacert"))
        require(signer == certificates["releasekey"], "OTA is not signed with the release key")
    return {"postBuild": metadata["post-build"], "signerCertificateSha256": signer}


def file_record(path: Path) -> dict[str, object]:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(8 * 1024 * 1024), b""):
            digest.update(chunk)
    return {"file": path.name, "bytes": path.stat().st_size, "sha256": digest.hexdigest()}


def read_plan(target_files: Path) -> dict[str, object]:
    with zipfile.ZipFile(target_files) as archive:
        names = set(archive.namelist())
        apexkeys = zip_text(archive, "META/apexkeys.txt") if "META/apexkeys.txt" in names else ""
        installed_apks = {
            name.rsplit("/", 1)[-1]
            for name in names
            if name.endswith(".apk") and name.split("/", 1)[0].isupper()
        }
        return required_keys(parse_records(zip_text(archive, "META/apkcerts.txt")), parse_records(apexkeys),
                             parse_properties(zip_text(archive, "META/misc_info.txt")),
                             installed_apks or None)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--target-files", type=Path, required=True, help="Unsigned *-target_files*.zip from the build")
    parser.add_argument("--keys", type=Path, required=True, help="Release key directory (outside the repository)")
    parser.add_argument("--source-root", type=Path, default=Path("/src"), help="Android source tree with out/host tools")
    parser.add_argument("--output", type=Path, required=True, help="Directory for signed outputs and evidence")
    parser.add_argument("--check", action="store_true", help="Only check key coverage; sign nothing")
    parser.add_argument("--verify-only", action="store_true",
                        help="Verify already-signed outputs in --output and write release-signing.json without re-signing")
    args = parser.parse_args(argv)
    try:
        require(args.target_files.is_file(), f"Target files not found: {args.target_files}")
        plan = read_plan(args.target_files)
        require(not plan["problems"], "Cannot sign this target:\n  " + "\n  ".join(plan["problems"]))
        check_key_directory(args.keys, [ROOT, args.source_root, args.output], plan)
        certificates = check_not_development_keys(args.keys, args.source_root, plan)
        if args.check:
            print(json.dumps({"ok": True, "plan": plan, "certificates": certificates}, indent=2))
            return 0
        host = args.source_root / "out/host/linux-x86"
        tools = {name: host / "bin" / name for name in
                 ("sign_target_files_apks", "ota_from_target_files", "img_from_target_files", "apksigner")}
        missing = [name for name, path in tools.items() if not os.access(path, os.X_OK)]
        require(not missing, "Missing AOSP host tools (build them with `m otatools`): " + ", ".join(missing))
        env = dict(os.environ)
        java = args.source_root / "prebuilts/jdk/jdk21/linux-x86"
        env["JAVA_HOME"] = str(java)
        env["PATH"] = os.pathsep.join([str(java / "bin"), str(host / "bin"), env.get("PATH", os.defpath)])
        args.output.mkdir(parents=True, exist_ok=True)
        signed = args.output / "signed-target_files.zip"
        ota = args.output / "signed-full-ota.zip"
        images = args.output / "signed-img.zip"
        if args.verify_only:
            for path in (signed, ota, images):
                require(path.is_file(), f"Missing signed artifact for --verify-only: {path}")
        else:
            for path in (signed, ota, images):
                require(not path.exists(), f"Refusing to overwrite {path}")
            with tempfile.TemporaryDirectory(prefix="taku-sign-keys-") as staging_dir:
                staging = Path(staging_dir)
                stage_keys_for_aosp(args.keys, staging, plan)
                subprocess.run([str(tools["sign_target_files_apks"]), "-p", str(host), "--threads", "16",
                                *sign_arguments(staging, plan),
                                str(args.target_files), str(signed)], cwd=args.source_root, env=env, check=True)
                subprocess.run([str(tools["ota_from_target_files"]), "-p", str(host), "-k", str(staging / "releasekey"),
                                str(signed), str(ota)], env=env, check=True)
            subprocess.run([str(tools["img_from_target_files"]), str(signed), str(images)], env=env, check=True)
        evidence = {
            "schema": "taku.release-signing/1",
            "input": file_record(args.target_files),
            "outputs": [file_record(path) for path in (signed, ota, images)],
            "releaseCertificates": certificates,
            "presigned": plan["presigned"],
            "apex": plan["apex"],
            "avbPartitions": plan["avbPartitions"],
            "avbAlgorithm": AVB_ALGORITHM if plan["avbPartitions"] else None,
            "targetFiles": verify_signed_target_files(signed, certificates, development_certificates(args.source_root),
                                                      tools["apksigner"], args.output / "scratch", env,
                                                      presigned=set(plan["presigned"])),
            "ota": verify_ota(ota, certificates),
            "physicalDeviceVerified": False,
        }
        (args.output / "release-signing.json").write_text(json.dumps(evidence, indent=2) + "\n")
        print(json.dumps({"ok": True, "evidence": str(args.output / "release-signing.json")}))
        return 0
    except (SigningError, subprocess.CalledProcessError, zipfile.BadZipFile, ValueError, KeyError) as error:
        print(f"sign-release: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
