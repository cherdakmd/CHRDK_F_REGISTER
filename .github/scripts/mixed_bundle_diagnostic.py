#!/usr/bin/env python3
"""Disposable startup diagnostic of candidate modules alongside historical JARs.

This is not a release or a production compatibility test. Uses only synthetic
files and never accepts a server directory or accesses the owner's files.
"""
import argparse
import hashlib
import http.client
import json
import socket
import os
from pathlib import Path
import re
import shutil
import tempfile
import zipfile

from purpur_smoke import run_once
from release_spec import archive_name
from verify_release import expected_plugins

ROOT=Path(__file__).resolve().parents[2]
BUNDLE_SHA256='81dbe171d6c2b9a30aaa3eac78b09ea684ba04d09c65221e95cb19a85534d03d'
WEB_SHA256='5b10f8720806077671b4317cd16a2fde9795bb210a236513186baad0a1c1a6e4'
# VK is intentionally retired from the candidate; an earlier diagnostic confirmed
# the old VK JAR cannot load against the new Core. Never ship it as compatible.
OLD_NAMES={'chrdk-fishing-2.0.26-rc.63.jar'}


def extract_old(bundle,plugins):
    if bundle.is_symlink() or not bundle.is_file() or bundle.stat().st_size>100_000_000:
        raise ValueError('Unsafe historical bundle')
    if hashlib.sha256(bundle.read_bytes()).hexdigest()!=BUNDLE_SHA256:
        raise ValueError('Historical bundle hash mismatch')
    with zipfile.ZipFile(bundle) as archive:
        for name in sorted(OLD_NAMES):
            entry='plugins/'+name
            matches=[item for item in archive.infolist() if item.filename==entry]
            if len(matches)!=1 or matches[0].file_size>30_000_000:
                raise ValueError('Missing or ambiguous historical plugin')
            payload=archive.read(matches[0]); dest=plugins/name
            with dest.open('xb') as file: file.write(payload)
            print('Historical reference',name,hashlib.sha256(payload).hexdigest(),flush=True)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    for name in ('server-jar','old-bundle','old-web-jar','luckperms-jar','logs'):
        parser.add_argument('--'+name,type=Path,required=True)
    parser.add_argument('--candidate-web-jar',type=Path,help='test the newly built Web instead of the historical Web')
    parser.add_argument('--accept-eula',action='store_true')
    args=parser.parse_args()
    if not args.accept_eula: parser.error('Explicit EULA acceptance required')
    for path in (args.server_jar,args.old_web_jar,args.luckperms_jar):
        if path.is_symlink() or not path.is_file(): parser.error('JAR must be a regular file')
    if args.candidate_web_jar and (args.candidate_web_jar.is_symlink() or not args.candidate_web_jar.is_file()): parser.error('Candidate Web must be a regular JAR')
    if hashlib.sha256(args.old_web_jar.read_bytes()).hexdigest()!=WEB_SHA256:
        parser.error('Historical Web hash mismatch')
    modules=re.findall(r"^include\s+['\"]([^'\"]+)['\"]",(ROOT/'settings.gradle').read_text(),re.M)
    if len(set(modules))!=len(modules) or any(x in modules for x in ('fishing','vk')): raise ValueError('Unexpected module set')
    args.logs.mkdir(parents=True,exist_ok=False); logs=args.logs.resolve()
    with tempfile.TemporaryDirectory(prefix='chrdk-mixed-diagnostic-') as tmp:
        work=Path(tmp); plugins=work/'plugins'; plugins.mkdir()
        shutil.copyfile(args.server_jar,work/'server.jar')
        for module in ['core',*modules]:
            folder=ROOT/('build/libs' if module=='core' else f'{module}/build/libs')
            jar=folder/(archive_name(ROOT,module)+'-2.0.26-rc.64.jar')
            if jar.is_symlink() or not jar.is_file(): raise ValueError('Missing candidate JAR: '+str(jar))
            shutil.copyfile(jar,plugins/jar.name)
        extract_old(args.old_bundle,plugins)
        shutil.copyfile(args.candidate_web_jar if args.candidate_web_jar else args.old_web_jar,plugins/'web.jar')
        if args.candidate_web_jar:
            with socket.socket() as sock:
                sock.bind(('127.0.0.1',0)); web_port=sock.getsockname()[1]
            folder=plugins/'CHRDK_Web'; folder.mkdir()
            (folder/'config.yml').write_text(f"enabled: true\nhost: '127.0.0.1'\nport: {web_port}\npublic-read-only: false\ntls:\n  enabled: false\nnews:\n  github-enabled: false\n")
        shutil.copyfile(args.luckperms_jar,plugins/'luckperms.jar')
        (work/'eula.txt').write_text('eula=true\n')
        (work/'server.properties').write_text('server-ip=127.0.0.1\nserver-port=0\nonline-mode=true\nenable-rcon=false\nenable-query=false\nenable-status=false\nmax-players=1\nview-distance=3\nsimulation-distance=3\nlevel-name=synthetic-mixed-test\n')
        expected=expected_plugins(ROOT)|{'CHRDK_Fishing','CHRDK_Web'}
        def check(lines):
            if not any('CHRDK_Core enabled for Purpur' in line for line in lines): raise RuntimeError('Core did not complete enable')
            if not any('[LuckPerms]' in line and 'Successfully enabled' in line for line in lines): raise RuntimeError('LuckPerms did not complete enable')
            if not any('CHRDK_Fishing DEV:' in line for line in lines): raise RuntimeError('Historical Fishing did not complete enable')
            if not any('КОМПЛЕКТ CHRDK СМЕШАННЫХ ВЕРСИЙ' in line for line in lines): raise RuntimeError('Expected mixed-version warning is absent')
            if args.candidate_web_jar:
                if not any('CHRDK_Web read-only started on' in line for line in lines):
                    summary=' | '.join(line.strip() for line in lines if '[CHRDK_Web]' in line)
                    raise RuntimeError('Candidate Web did not start read-only: '+summary[-2000:])
                conn=http.client.HTTPConnection('127.0.0.1',web_port,timeout=10)
                try:
                    conn.request('GET','/api/forum'); response=conn.getresponse()
                    if response.status!=200 or json.loads(response.read()).get('topics')!=[]: raise RuntimeError('Candidate Web forum unavailable')
                finally: conn.close()
        for i in (1,2):
            run_once(work,os.environ.get('JAVA','java'),logs/f'mixed-{i}.log',expected,600,check)
    print('Synthetic mixed-version startup diagnostic passed; mixed versions remain UNSUPPORTED, no gameplay, data migration or production authorization.')


if __name__=='__main__': main()
