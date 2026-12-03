#!/usr/bin/env python3
"""Disposable Purpur + real Nameless command-map test, with a synthetic player.

Uses synthetic data, no game client, and no website/API connection. The server binds
loopback only and is deleted on exit. This is not a live-server or end-to-end test.
"""
from __future__ import annotations
import argparse
import re
from pathlib import Path
import shutil
import sys
import tempfile
import zipfile

ROOT=Path(__file__).resolve().parents[2]
sys.path.insert(0,str(ROOT/'.github/scripts'))
from purpur_smoke import run_once


def main() -> None:
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--server-jar',type=Path,required=True)
    parser.add_argument('--core-jar',type=Path,required=True)
    parser.add_argument('--nameless-jar',type=Path,required=True)
    parser.add_argument('--probe-jar',type=Path,required=True)
    parser.add_argument('--log',type=Path,required=True)
    parser.add_argument('--accept-eula',action='store_true')
    args=parser.parse_args()
    if not args.accept_eula: parser.error('Minecraft EULA acceptance is required')
    inputs=[args.server_jar,args.core_jar,args.nameless_jar,args.probe_jar]
    if any(not p.is_file() or p.is_symlink() for p in inputs): parser.error('Expected regular JAR files')
    with zipfile.ZipFile(args.nameless_jar) as nameless:
        desc=nameless.read('plugin.yml').decode('utf-8')
        if not re.search(r'(?m)^name:\s*[\'"]?NamelessMC[\'"]?\s*$', desc) or not re.search(r'(?m)^version:\s*[\'"]?3\.4\.2[\'"]?\s*$', desc):
            raise ValueError('Unexpected Nameless plugin descriptor: ' + repr(desc[:1000]))
        main=nameless.read('main.yaml').decode('utf-8')
        commands=nameless.read('commands.yaml').decode('utf-8')
    if main.count('url: ""')!=1 or commands.count("verify: 'verify'")!=1 or commands.count("register: 'register'")!=1:
        raise ValueError('Unexpected official plugin defaults')
    main=main.replace('url: ""','url: "http://127.0.0.1:1/api/"',1)
    commands=commands.replace("verify: 'verify'","verify: 'sitecheck'",1)
    commands=commands.replace("register: 'register'","register: 'site-register'",1)
    args.log.parent.mkdir(parents=True,exist_ok=True)
    if args.log.exists(): raise ValueError('Log must be a new file')
    with tempfile.TemporaryDirectory(prefix='rc64-nameless-probe-') as tmp:
        work=Path(tmp); plugins=work/'plugins'; plugins.mkdir()
        for source,name in zip(inputs,['server.jar','plugins/core.jar','plugins/nameless.jar','plugins/probe.jar']):
            shutil.copyfile(source,work/name)
        (plugins/'NamelessMC').mkdir()
        (plugins/'NamelessMC'/'main.yaml').write_text(main,encoding='utf-8')
        (plugins/'NamelessMC'/'commands.yaml').write_text(commands,encoding='utf-8')
        (plugins/'bStats').mkdir()
        (plugins/'bStats'/'config.yml').write_text('enabled: false\n',encoding='utf-8')
        (work/'eula.txt').write_text('eula=true\n',encoding='utf-8')
        (work/'server.properties').write_text(
            'server-ip=127.0.0.1\nserver-port=0\nonline-mode=true\nenable-rcon=false\n'
            'enable-query=false\nenable-status=false\nmax-players=1\nview-distance=3\n'
            'simulation-distance=3\nspawn-protection=0\nlevel-name=probe-world\n',encoding='utf-8')
        (work/'commands.yml').write_text('aliases:\n  webverify:\n  - sitecheck $1\n',encoding='utf-8')
        def check(lines):
            text=''.join(lines)
            if '[NamelessMC] Enabling NamelessMC v3.4.2' not in text:
                raise RuntimeError('Official Nameless plugin did not enable')
            if 'NAMLESS_RC64_GUARD_PROBE_PASS' not in text or 'NAMLESS_RC64_GUARD_PROBE_FAILED' in text:
                raise RuntimeError('Command-map probe failed or did not run')
        run_once(work,'java',args.log,{'CHRDK_Core'},600,check)
    print('Disposable Purpur command-map probe passed; player and password evidence were synthetic. No website/API was tested.')

if __name__=='__main__': main()
