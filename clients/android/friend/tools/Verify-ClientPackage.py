"""Offline release audit: friend-only capabilities, public bootstrap, native alignment."""
import argparse
import hashlib
import io
import json
from pathlib import Path
import struct
from urllib.parse import urlsplit
import zipfile


def elf_alignment(data):
    if data[:6] != b'\x7fELF\x02\x01':
        raise AssertionError('Expected little-endian ELF64')
    assert struct.unpack_from('<H', data, 18)[0] == 183, 'Expected AArch64'
    offset = struct.unpack_from('<Q', data, 32)[0]
    entry_size, count = struct.unpack_from('<HH', data, 54)
    alignments = []
    for index in range(count):
        position = offset + index * entry_size
        if struct.unpack_from('<I', data, position)[0] == 1:
            alignments.append(struct.unpack_from('<Q', data, position + 48)[0])
    assert alignments and all(value >= 16384 for value in alignments), 'ELF is not 16 KiB aligned'
    return alignments


def inspect(apk, source):
    lock = json.loads((source / 'native/engine-files.json').read_text(encoding='utf-8-sig'))
    expected = {}
    for relative, digest in lock['files'].items():
        data = (source / relative).read_bytes()
        assert hashlib.sha256(data).hexdigest() == digest, relative
        if relative.endswith('.so'):
            expected['lib/arm64-v8a/' + Path(relative).name] = digest
        if relative.endswith('.aar'):
            with zipfile.ZipFile(io.BytesIO(data)) as aar:
                for member in aar.namelist():
                    if member.startswith('jni/arm64-v8a/') and member.endswith('.so'):
                        expected['lib/arm64-v8a/' + Path(member).name] = hashlib.sha256(aar.read(member)).hexdigest()
    with zipfile.ZipFile(apk) as archive:
        assert archive.testzip() is None
        names = archive.namelist()
        assert 'assets/activation.json' in names
        assert 'assets/bootstrap.lethe' not in names
        assert not any(name.startswith('assets/server/') for name in names)
        assert not any(name.startswith('assets/') and any(token in name.lower() for token in ('fixture', 'jsch', 'bouncycastle', 'profile.key')) for name in names)
        assets = [name for name in names if name.startswith('assets/') and not name.endswith('/')]
        assert all(name == 'assets/activation.json' or name.startswith('assets/licenses/') for name in assets), assets
        config = json.loads(archive.read('assets/activation.json'))
        assert set(config) == {'baseUrl', 'version'} and config['version'] == 1
        url = urlsplit(config['baseUrl'])
        assert url.scheme == 'https' and url.hostname and not url.username and not url.password
        assert url.path.rstrip('/') == '/lethe-access/v1' and not url.query and not url.fragment
        for name in names:
            if name.endswith('.dex'):
                dex = archive.read(name)
                for forbidden in (b'Lapp/lethe/android/DeployService;', b'Lapp/lethe/android/DeployManager;', b'Lapp/lethe/android/SshDeployTransport;', b'Lcom/jcraft/jsch/', b'Lorg/bouncycastle/'):
                    assert forbidden not in dex, 'Administrative class is still packaged'
        native = {}
        for name, digest in expected.items():
            data = archive.read(name)
            assert hashlib.sha256(data).hexdigest() == digest, name
            native[name] = elf_alignment(data)
        assert len(native) == 3
    return {'result': 'PASS', 'bytes': apk.stat().st_size, 'sha256': hashlib.sha256(apk.read_bytes()).hexdigest(), 'native_16k': native, 'public_activation_config': True, 'admin_capabilities_absent': True}


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('apk', type=Path)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[1]
    print(json.dumps(inspect(args.apk.resolve(), root), ensure_ascii=False))
