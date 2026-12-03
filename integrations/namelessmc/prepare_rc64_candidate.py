#!/usr/bin/env python3
"""Materialize an isolated RC64 + Nameless guard build without changing git branches.

Never writes to an existing directory or a live server. Only five explicitly listed
production source files are overlaid from the reviewed guard commit. The remainder is
exactly the published RC64 source tree. The resulting candidate still requires tests
and must not be treated as a release or installed on a live server automatically.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[2]
BASE = '71a069ab1babe94498c14d63ee2bbe40fb3f640c'
GUARD = 'fa9c7bf2807efc5a980640d0ffa64ecd4ee0d1fa'
PRODUCTION = (
    'src/main/java/ru/cherdakmd/chrdkregister/AccessManager.java',
    'src/main/java/ru/cherdakmd/chrdkregister/RegisterPlugin.java',
    'src/main/java/ru/cherdakmd/chrdkregister/LogMasker.java',
    'src/main/java/ru/cherdakmd/chrdkregister/NamelessFreshLogin.java',
    'src/main/java/ru/cherdakmd/chrdkregister/NamelessCommandGuard.java',
)
TESTS = (
    'src/test/java/ru/cherdakmd/chrdkregister/NamelessFreshLoginTest.java',
    'src/test/java/ru/cherdakmd/chrdkregister/NamelessCommandGuardTest.java',
    'src/test/java/ru/cherdakmd/chrdkregister/NamelessAuthenticationIntegrationTest.java',
)


def git(*args: str) -> bytes:
    return subprocess.check_output(['git', *args], cwd=ROOT)


def prepare(destination: Path, patched: bool) -> None:
    # The caller chooses a new directory; never replace or clean anything.
    if destination.exists() or destination.is_symlink():
        raise ValueError('Destination must not exist')
    destination.mkdir(parents=True)
    archive = subprocess.Popen(['git', 'archive', '--format=tar', BASE], cwd=ROOT, stdout=subprocess.PIPE)
    assert archive.stdout is not None
    try:
        subprocess.run(['tar', '-xf', '-', '-C', str(destination.resolve())], stdin=archive.stdout, check=True)
    finally:
        archive.stdout.close()
    if archive.wait() != 0:
        raise RuntimeError('Could not archive the published base commit')
    source_sha = git('rev-parse', 'HEAD').decode().strip()
    hashes = {}
    if patched:
        for path in PRODUCTION:
            data = git('show', f'{GUARD}:{path}')
            target = destination / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
            hashes[path] = hashlib.sha256(data).hexdigest()
        for path in TESTS:
            # In CI the checkout is pinned to the triggering commit.
            source = ROOT / path
            if not source.is_file() or source.is_symlink():
                raise ValueError(f'Invalid test source: {path}')
            data = source.read_bytes()
            target = destination / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
            hashes[path] = hashlib.sha256(data).hexdigest()
    manifest = {'kind': 'candidate-not-release', 'base_commit': BASE,
                'guard_commit': GUARD if patched else None, 'checkout_commit': source_sha,
                'overlays_sha256': hashes}
    (destination / 'nameless-candidate-source.json').write_text(
        json.dumps(manifest, indent=2, sort_keys=True) + '\n', encoding='utf-8')
    print(json.dumps(manifest, indent=2, sort_keys=True))


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('destination', type=Path)
    parser.add_argument('--patched', action='store_true')
    args = parser.parse_args()
    prepare(args.destination, args.patched)


if __name__ == '__main__':
    main()
