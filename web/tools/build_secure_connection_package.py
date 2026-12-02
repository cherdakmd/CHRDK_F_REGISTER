#!/usr/bin/env python3
"""Build the point-1 read-only mTLS package, never including credentials."""
import argparse
import hashlib
from pathlib import Path
import zipfile

WEB = Path(__file__).resolve().parents[1]

def build(output: Path, setup: Path, jar: Path) -> None:
    php = (WEB/'reg-hosting/api-https.php').read_text(encoding='utf-8')
    if php.count('const PUBLIC_BRIDGE_MTLS = false;') != 1:
        raise ValueError('Unexpected PHP opt-in setting')
    php = php.replace('const PUBLIC_BRIDGE_MTLS = false;', 'const PUBLIC_BRIDGE_MTLS = true;')
    if "const UPSTREAM = 'https://web-api.chrdk.space:18566';" not in php:
        raise ValueError('Unexpected upstream')
    with zipfile.ZipFile(jar) as archive:
        names = set(archive.namelist())
        if not {'plugin.yml','config.yml','ru/cherdakmd/chrdkweb/WebPlugin.class'}.issubset(names):
            raise ValueError('Invalid Web JAR')
        config = archive.read('config.yml').decode()
        if 'proxy-read-only:\n  enabled: false' not in config or not config.startswith('#'):
            raise ValueError('JAR must have disabled-by-default public mTLS')
    with zipfile.ZipFile(setup) as archive:
        names = set(archive.namelist())
        if not {'CHRDK-web-setup/START.bat','CHRDK-web-setup/runtime/bin/keytool.exe',
                'CHRDK-web-setup/classes/ru/cherdakmd/chrdkweb/setup/WebCredentialSetup.class'}.issubset(names):
            raise ValueError('Invalid Windows setup archive')
        if any(n.endswith(('.p12','.pem','.key')) or 'web-tls-password' in n for n in names):
            raise ValueError('Credentials found in setup archive')
        if archive.testzip() is not None: raise ValueError('Invalid setup archive')
    entries = {
        'README-RU.txt': (WEB/'secure-connection-package/README-RU.txt').read_text(encoding='utf-8').encode('utf-8-sig'),
        'setup-Windows-x64.zip': setup.read_bytes(),
        'server/chrdk-web-0.3.4-dev.jar': jar.read_bytes(),
        'server/config.yml': (WEB/'secure-connection-package/config.yml').read_bytes(),
        'website/api-secure-test.php': php.encode('utf-8'),
    }
    output.parent.mkdir(parents=True,exist_ok=True)
    with zipfile.ZipFile(output,'w',zipfile.ZIP_DEFLATED,compresslevel=6) as archive:
        for name,data in sorted(entries.items()):
            info=zipfile.ZipInfo(name,(2020,1,1,0,0,0)); info.compress_type=zipfile.ZIP_DEFLATED; info.external_attr=0o100644<<16
            archive.writestr(info,data)
    with zipfile.ZipFile(output) as archive:
        if set(archive.namelist()) != set(entries) or archive.testzip() is not None:
            raise ValueError('Package verification failed')
    print(hashlib.sha256(output.read_bytes()).hexdigest(),output.name)

if __name__=='__main__':
    parser=argparse.ArgumentParser(); parser.add_argument('--output',type=Path,required=True)
    parser.add_argument('--setup',type=Path,required=True); parser.add_argument('--jar',type=Path,required=True)
    args=parser.parse_args(); build(args.output,args.setup,args.jar)
