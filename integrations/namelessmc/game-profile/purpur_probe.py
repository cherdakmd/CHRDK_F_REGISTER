#!/usr/bin/env python3
"""Synthetic isolated server test; never opens a real site or game session."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import sys
import tempfile
import zipfile

root = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(root / '.github/scripts'))
from purpur_smoke import run_once

p = argparse.ArgumentParser()
p.add_argument('--server', type=Path, required=True)
p.add_argument('--zip', type=Path, required=True)
p.add_argument('--core', type=Path, required=True)
p.add_argument('--papi', type=Path, required=True)
p.add_argument('--nameless', type=Path, required=True)
p.add_argument('--skinsrestorer', type=Path, required=True)
p.add_argument('--candidate', type=Path, required=True)
p.add_argument('--probe', type=Path, required=True)
p.add_argument('--log', type=Path, required=True)
p.add_argument('--accept-eula', action='store_true')
a = p.parse_args()
if not a.accept_eula: p.error('Explicit Minecraft EULA acceptance required')
def digest(data): return hashlib.sha256(data).hexdigest()
if digest(a.zip.read_bytes()) != '2f0e7b8d798243e582ebb13edec2b563942ea892c4eaec2c388945fcc39e1b11':
    raise ValueError('Published RC64 complete bundle SHA-256 mismatch')
if digest(a.skinsrestorer.read_bytes()) != 'a85b4a370f988741c9a38f4d0498262edacbf3220314790ac1c127461996359c':
    raise ValueError('SkinsRestorer 15.12.6 SHA-256 mismatch')
if digest(a.core.read_bytes()) != '4886b6a807a6e6e0d0452bf1ef6b90aad3b245a3dc3dd1502a08e3522321e5db':
    raise ValueError('Published patched core SHA-256 mismatch')
with tempfile.TemporaryDirectory(prefix='chrdk-profile-ci-') as tmp:
    work = Path(tmp); (work/'plugins').mkdir()
    for file, target in [(a.server,'server.jar'),(a.core,'plugins/core.jar'),(a.papi,'plugins/papi.jar'),(a.nameless,'plugins/nameless.jar'),(a.skinsrestorer,'plugins/skinsrestorer.jar'),(a.candidate,'plugins/profile.jar'),(a.probe,'plugins/probe.jar')]:
        shutil.copyfile(file, work/target)
    with zipfile.ZipFile(a.zip) as archive:
        members = archive.namelist()
        # The complete release zip SHA is pinned above; no filesystem paths from it are extracted.
        for addon in ('ranks','skills','achievements','guilds'):
            matches = [x for x in members if x.rsplit('/',1)[-1] == f'chrdk-{addon}-2.0.26-rc.64.jar']
            if len(matches) != 1: raise ValueError(f'Missing/ambiguous RC64 addon {addon}: {matches}')
            (work/'plugins'/f'{addon}.jar').write_bytes(archive.read(matches[0]))
    if digest(a.nameless.read_bytes()) != '201666ae965f5a503a4d33045c9ba1a24cbee9483c80888912762de72e90ec99':
        raise ValueError('NamelessMC 3.4.2 SHA-256 mismatch')
    with zipfile.ZipFile(a.nameless) as nameless:
        main = nameless.read('main.yaml').decode('utf-8')
    for old, new in [('url: ""', 'url: "http://127.0.0.1:1/api/"'), ('key: ""', 'key: "disposable-ci-key"'), ('server-id: 0', 'server-id: 1'), ('offline-uuids: false', 'offline-uuids: true'), ('server-data-sender:\n  enabled: false', 'server-data-sender:\n  enabled: true'), ('  placeholders:\n    enabled: false', '  placeholders:\n    enabled: true'), ('player: []', 'player: [chrdkprofile_snapshot]')]:
        if main.count(old) != 1: raise ValueError('Unexpected Nameless defaults for ' + old)
        main = main.replace(old, new, 1)
    (work/'plugins/NamelessMC').mkdir()
    (work/'plugins/NamelessMC/main.yaml').write_text(main, encoding='utf-8')
    (work/'plugins/bStats').mkdir()
    (work/'plugins/bStats/config.yml').write_text('enabled: false\n')
    # No existing server, configs or user data are read or changed.
    (work/'eula.txt').write_text('eula=true\n')
    (work/'server.properties').write_text('server-ip=127.0.0.1\nserver-port=0\nonline-mode=true\nenable-rcon=false\nenable-query=false\nenable-status=false\nmax-players=1\nview-distance=3\nsimulation-distance=3\nspawn-protection=0\nlevel-name=synthetic-profile\n')
    # A free entry setting makes this independent of trial/pass configuration.
    (work/'plugins/CHRDK_Core').mkdir()
    (work/'plugins/CHRDK_Core/config.yml').write_text('pass:\n  enabled: false\n')
    def ready(lines):
        text = ''.join(lines)
        if 'CHRDK_PROFILE_PROBE_PASS' not in text or 'CHRDK_PROFILE_PROBE_FAIL' in text:
            raise RuntimeError('Synthetic profile integration probe failed or did not run')
    a.log.parent.mkdir(parents=True, exist_ok=True)
    run_once(work, 'java', a.log, {'CHRDK_Core','CHRDK_Ranks','CHRDK_Skills','CHRDK_Achievements','CHRDK_Guilds','SkinsRestorer'}, 600, ready)
print('Isolated Purpur/official RC64 services/PAPI/profile probe passed with simulated Player/auth; includes synthetic Nameless sender provider; no real login, HTTP or website/API tested.')
