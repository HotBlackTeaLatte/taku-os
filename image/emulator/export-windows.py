#!/usr/bin/env python3
"""Package a verified x86_64 emulator build (images.tar.gz) as a Windows-ready ZIP.

The ZIP holds one top-level folder with the hash-verified images and receipts, start.py,
Start-Taku.ps1/.cmd and a README. It is assembled from the build archive alone; nothing is
re-signed, rebuilt or downloaded. ARM64 receipts are refused: Windows x86_64 hosts cannot run
them at usable speed.
"""
import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import runpy
import sys
import tarfile
import tempfile
import zipfile

sys.dont_write_bytecode = True

HERE = Path(__file__).resolve().parent
START = runpy.run_path(str(HERE / 'start.py'))
WINDOWS = HERE / 'windows'
# Receipts the build may place next to images.json (see build.sh).
RECEIPTS = {'images.json', 'island-artifacts.json', 'assistant-pair.json', 'emulator-audio.json',
            'default-apps.json', 'emulator-input.json'}
TEXT = {'Start-Taku.ps1', 'Start-Taku.cmd', 'README.txt'}


def extract(archive, destination):
    """Extract only the expected regular files; reject links, devices and path tricks."""
    with tarfile.open(archive, 'r:*') as tar:
        for member in tar.getmembers():
            path = PurePosixPath(member.name)
            if path.is_absolute() or '..' in path.parts:
                raise ValueError('Unsafe archive path: ' + member.name)
            parts = [p for p in path.parts if p != '.']
            if member.isdir():
                if parts in ([], ['images']):
                    continue
                raise ValueError('Unexpected archive directory: ' + member.name)
            if not member.isfile():
                raise ValueError('Archive member is not a regular file: ' + member.name)
            if not ((len(parts) == 1 and parts[0] in RECEIPTS) or (len(parts) == 2 and parts[0] == 'images')):
                raise ValueError('Unexpected archive member: ' + member.name)
            target = destination.joinpath(*parts)
            target.parent.mkdir(parents=True, exist_ok=True)
            with tar.extractfile(member) as source, target.open('wb') as out:
                while chunk := source.read(1 << 20):
                    out.write(chunk)


def sha256(path):
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        while chunk := stream.read(1 << 20):
            digest.update(chunk)
    return digest.hexdigest()


def export(archive, output, folder=None):
    if output.exists():
        raise ValueError('Output already exists: ' + str(output))
    with tempfile.TemporaryDirectory(prefix='taku-emu-export.') as temp:
        root = Path(temp)
        extract(archive, root)
        receipt = json.loads((root / 'images.json').read_text())
        if receipt.get('abi') == 'x86_64' and not (root / 'images/VerifiedBootParams.textproto').is_file():
            raise ValueError('Missing required archive member: images/VerifiedBootParams.textproto')
        digest, abi = START['verify_images'](root)
        if abi != 'x86_64':
            raise ValueError(f'Expected an x86_64 image receipt for Windows, got {abi}')
        folder = folder or 'Taku-Emulator-x86_64-' + digest[:12]
        entries = sorted(p for p in root.rglob('*') if p.is_file())
        sums = ''.join(f'{sha256(p)}  {p.relative_to(root).as_posix()}\n' for p in entries)
        partial = output.with_name(output.name + '.partial')
        try:
            with zipfile.ZipFile(partial, 'x', zipfile.ZIP_DEFLATED, compresslevel=1, allowZip64=True) as zf:
                for path in entries:
                    zf.write(path, f'{folder}/{path.relative_to(root).as_posix()}')
                zf.write(HERE / 'start.py', f'{folder}/start.py')
                for name in sorted(TEXT):
                    # Windows tools expect CRLF in scripts and Notepad-friendly text.
                    raw = (WINDOWS / name).read_text().replace('\r\n', '\n').replace('\n', '\r\n')
                    zf.writestr(f'{folder}/{name}', raw.encode())
                zf.writestr(f'{folder}/SHA256SUMS', sums)
            partial.rename(output)
        finally:
            partial.unlink(missing_ok=True)
    return {'schema': 'taku.emulator-windows-export/1', 'zip': str(output), 'zipSha256': sha256(output),
            'folder': folder, 'receiptSha256': digest, 'abi': abi, 'product': receipt.get('product'),
            'distribution': receipt.get('distribution'),
            'omittedArm64OnlyModules': receipt.get('omittedArm64OnlyModules', [])}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--archive', type=Path, required=True, help='images.tar.gz from build.sh')
    parser.add_argument('--output', type=Path, required=True, help='New .zip path')
    parser.add_argument('--folder', help='Top-level folder name inside the ZIP')
    args = parser.parse_args()
    print(json.dumps(export(args.archive, args.output.resolve(), args.folder), indent=2))


if __name__ == '__main__':
    main()
