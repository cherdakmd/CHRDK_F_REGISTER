#!/usr/bin/env python3
"""Disposable Purpur/Core/Web lifecycle test; never deploy or use existing data."""
import argparse
import http.client
import os
from pathlib import Path
import shutil
import socket
import ssl
import subprocess
import tempfile

from purpur_smoke import run_once

HOST='site.example.test'
PASSWORD='synthetic-ci-only'


def replace_once(text, old, new):
    if text.count(old) != 1:
        raise ValueError('unexpected generated plugin config')
    return text.replace(old, new, 1)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--server-jar',type=Path,required=True)
    parser.add_argument('--core-jar',type=Path,required=True)
    parser.add_argument('--web-jar',type=Path,required=True)
    parser.add_argument('--logs',type=Path,required=True)
    parser.add_argument('--accept-eula',action='store_true')
    args=parser.parse_args()
    if not args.accept_eula: parser.error('Minecraft EULA acceptance is required')
    for artifact in (args.server_jar,args.core_jar,args.web_jar):
        if not artifact.is_file() or artifact.is_symlink(): parser.error('JAR must be a regular file')
    args.logs.mkdir(parents=True,exist_ok=False)
    logs=args.logs.resolve()
    with tempfile.TemporaryDirectory(prefix='chrdk-local-web-test-') as tmp:
        work=Path(tmp); plugins=work/'plugins'; plugins.mkdir()
        shutil.copyfile(args.server_jar,work/'server.jar')
        shutil.copyfile(args.core_jar,plugins/'core.jar')
        shutil.copyfile(args.web_jar,plugins/'web.jar')
        (work/'eula.txt').write_text('eula=true\n')
        (work/'server.properties').write_text('server-ip=127.0.0.1\nserver-port=0\nonline-mode=true\nenable-rcon=false\nenable-query=false\nenable-status=false\nmax-players=1\nview-distance=3\nsimulation-distance=3\nlevel-name=isolated-web-smoke\n')
        java=os.environ.get('JAVA','java')
        run_once(work,java,logs/'first-default.log',{'CHRDK_Core','CHRDK_Web'},600)
        core=plugins/'CHRDK_Core'; web=plugins/'CHRDK_Web'
        if not (core/'data.json').is_file() or not (core/'data.json.sha256').is_file():
            raise RuntimeError('Core did not persist its initial synthetic account snapshot')
        core_config=core/'config.yml'
        core_config.write_text(replace_once(core_config.read_text(),'web-local:\n  enabled: false','web-local:\n  enabled: true'))
        (core/'local-web.setup-request').write_text('CHRDK-LOCAL-WEB-SETUP-1\n',encoding='ascii')
        with socket.socket() as sock:
            sock.bind(('127.0.0.1',0)); port=sock.getsockname()[1]
        config=web/'config.yml'; text=config.read_text()
        for old,new in [('enabled: false\nhost:', 'enabled: true\nhost:'),('port: 8099',f'port: {port}'),
                        ("tls:\n  enabled: false\n  hostname: ''",f"tls:\n  enabled: true\n  hostname: '{HOST}'"),
                        ('github-enabled: true','github-enabled: false'),
                        ("local-core-test:\n  enabled: false\n  origin: ''",f"local-core-test:\n  enabled: true\n  origin: 'https://{HOST}:{port}'")]:
            text=replace_once(text,old,new)
        config.write_text(text)
        keytool=str(Path(shutil.which(java)).with_name('keytool'))
        subprocess.run([keytool,'-genkeypair','-alias','test','-keyalg','RSA','-keysize','2048','-validity','3',
                        '-dname',f'CN={HOST}','-ext',f'SAN=dns:{HOST}','-storetype','PKCS12','-keystore',str(web/'web-tls.p12'),
                        '-storepass',PASSWORD,'-keypass',PASSWORD,'-noprompt'],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        os.chmod(web/'web-tls.p12',0o600)
        cert=work/'test-ca.pem'
        subprocess.run([keytool,'-exportcert','-rfc','-alias','test','-keystore',str(web/'web-tls.p12'),'-storepass',PASSWORD,'-file',str(cert)],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        os.environ['CHRDK_WEB_TLS_PASSWORD']=PASSWORD
        # Test certificate is trusted only by this disposable Java process.
        os.environ['JAVA_TOOL_OPTIONS']=f'-Djavax.net.ssl.trustStore={web / "web-tls.p12"} -Djavax.net.ssl.trustStorePassword={PASSWORD} -Djavax.net.ssl.trustStoreType=PKCS12'
        def check(lines):
            if not any('Local Core/Web test running on loopback HTTPS' in line for line in lines):
                raise RuntimeError('Web did not enable the Core integration')
            context=ssl.create_default_context(cafile=str(cert))
            with socket.create_connection(('127.0.0.1',port),timeout=10) as raw:
                with context.wrap_socket(raw,server_hostname=HOST) as tls:
                    body=b'{"name":"Alice","password":"synthetic","totp":"","remember":false}'
                    tls.sendall(b'POST /api/auth/login HTTP/1.1\r\nHost: '+HOST.encode()+b'\r\nOrigin: https://'+HOST.encode()+b':'+str(port).encode()+b'\r\nContent-Type: application/json\r\nContent-Length: '+str(len(body)).encode()+b'\r\n\r\n'+body)
                    response=http.client.HTTPResponse(tls); response.begin(); response.read()
                    if response.status != 403 or response.getheader('Set-Cookie') is not None:
                        raise RuntimeError(f'Unexpected synthetic empty-account login response: {response.status}')
        for number in (2,3):
            run_once(work,java,logs/f'local-web-{number}.log',{'CHRDK_Core','CHRDK_Web'},600,check)
            if (core/'local-web.setup-request').exists() or not (core/'local-web-state'/'local-web.ready').is_file():
                raise RuntimeError('Local setup did not complete correctly')
    print('Disposable Core/Web plugin startup, TLS denial and restart passed; no player accounts tested.')


if __name__=='__main__':
    main()
