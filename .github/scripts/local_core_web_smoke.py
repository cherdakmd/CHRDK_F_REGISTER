#!/usr/bin/env python3
"""Disposable Purpur/Core/Web lifecycle test; never deploy or use existing data."""
import argparse
import base64
import hashlib
import http.client
import json
import os
from pathlib import Path
import shutil
import signal
import socket
import ssl
import subprocess
import tempfile
import time
import uuid

from purpur_smoke import run_once
from local_proxy_web_smoke import prepare_proxy, exercise as exercise_proxy
from guarded_server_launch_smoke import exercise as exercise_guarded_launch

HOST='site.example.test'
PASSWORD='synthetic-ci-only'


def replace_once(text, old, new):
    if text.count(old) != 1:
        raise ValueError('unexpected generated plugin config')
    return text.replace(old, new, 1)


def seed_synthetic_account(snapshot):
    """Edit only the disposable, empty CI server snapshot while the server is stopped."""
    data=json.loads(snapshot.read_text(encoding='utf-8'))
    if data.get('accounts') != {}: raise ValueError('Expected fresh empty test accounts')
    salt=os.urandom(16)
    encode=lambda raw: base64.urlsafe_b64encode(raw).decode('ascii').rstrip('=')
    password_hash='pbkdf2_sha256$65536$'+encode(salt)+'$'+encode(hashlib.pbkdf2_hmac('sha256',b'synthetic-secret',salt,65536))
    data['accounts']['alice']={'canonicalName':'alice','playerName':'Alice','uuid':str(uuid.uuid4()),
                               'webAccountId':str(uuid.uuid4()),'passwordHash':password_hash,
                               'registeredAt':int(time.time()*1000),'lastTotpStep':-1}
    raw=json.dumps(data,ensure_ascii=False,indent=2).encode('utf-8')
    snapshot.write_bytes(raw)
    snapshot.with_name(snapshot.name+'.sha256').write_text(hashlib.sha256(raw).hexdigest(),encoding='ascii')


def exercise_migration_guard(work, java, logs, port):
    """Check real plugin startup fencing in this throwaway server only."""
    plugins=work/'plugins'; core=plugins/'CHRDK_Core'; web=plugins/'CHRDK_Web'
    marker=plugins/'CHRDK-Core-Web-migration.blocked'
    original_config=(web/'config.yml').read_bytes()
    def snapshot():
        result={}
        for name,folder in (('core',core),('web',web)):
            for path in folder.rglob('*'):
                if path.is_symlink(): raise RuntimeError('Unexpected synthetic data symlink')
                if path.is_file(): result[(name,str(path.relative_to(folder)))]=hashlib.sha256(path.read_bytes()).hexdigest()
        return result
    original=snapshot()
    core_jar=plugins/'core.jar'; hidden=work/'disabled-core.jar'
    marker.write_text('synthetic incomplete migration\n',encoding='ascii')
    try:
        # A Core-side failure requests shutdown before it loads registration data.
        with (logs/'migration-core-blocked.log').open('w',encoding='utf-8') as log:
            process=subprocess.Popen([java,'-Xms512M','-Xmx2G','-jar','server.jar','--nogui'],
                                     cwd=work,stdin=subprocess.PIPE,stdout=log,stderr=subprocess.STDOUT,
                                     start_new_session=True)
            try:
                try: process.wait(timeout=180)
                except subprocess.TimeoutExpired:
                    raise RuntimeError('Server did not stop after Core migration block')
            finally:
                if process.poll() is None:
                    os.killpg(process.pid,signal.SIGKILL); process.wait(timeout=10)
                if process.stdin: process.stdin.close()
        text=(logs/'migration-core-blocked.log').read_text(errors='replace')
        if 'Core/Web migration guard blocked Core startup' not in text or 'Stopping server' not in text:
            raise RuntimeError('Core did not block and request server shutdown')
        if 'Local Core/Web proxy test running' in text or 'CHRDK_Web read-only started' in text:
            raise RuntimeError('Web listener started while migration was blocked')
        if snapshot()!=original or not marker.exists():
            raise RuntimeError('Blocked Core startup modified synthetic data or marker')
        # Web also refuses to touch its storage or listen when Core is not installed.
        core_jar.rename(hidden)
        (web/'config.yml').write_text(f"enabled: true\nhost: '127.0.0.1'\nport: {port}\npublic-read-only: false\ntls:\n  enabled: false\nnews:\n  github-enabled: false\n")
        before_web=snapshot()
        def check_web(lines):
            if not any('Core/Web migration guard blocked Web startup' in line for line in lines):
                raise RuntimeError('Standalone Web did not observe migration block')
            try:
                with socket.create_connection(('127.0.0.1',port),timeout=1):
                    raise RuntimeError('Standalone Web opened listener during migration block')
            except (ConnectionRefusedError,TimeoutError): pass
        run_once(work,java,logs/'migration-web-only-blocked.log',{'CHRDK_Web'},600,check_web)
        if snapshot()!=before_web or not marker.exists():
            raise RuntimeError('Blocked Web startup modified synthetic data or marker')
    finally:
        if hidden.exists(): hidden.rename(core_jar)
        (web/'config.yml').write_bytes(original_config)
        if marker.exists(): marker.unlink()  # disposable fixture only


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--server-jar',type=Path,required=True)
    parser.add_argument('--core-jar',type=Path,required=True)
    parser.add_argument('--web-jar',type=Path,required=True)
    parser.add_argument('--logs',type=Path,required=True)
    parser.add_argument('--accept-eula',action='store_true')
    parser.add_argument('--browser',action='store_true',help='also run real Chromium using the disposable fixture')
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
        seed_synthetic_account(core/'data.json')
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
        def request(path, data=None, cookie=None, csrf=None):
            context=ssl.create_default_context(cafile=str(cert))
            with socket.create_connection(('127.0.0.1',port),timeout=10) as raw:
                with context.wrap_socket(raw,server_hostname=HOST) as tls:
                    payload=json.dumps(data,separators=(',',':')).encode() if data is not None else b''
                    method='POST' if data is not None else 'GET'
                    headers=[f'{method} {path} HTTP/1.1',f'Host: {HOST}:{port}',f'Origin: https://{HOST}:{port}',
                             'Connection: close',f'Content-Length: {len(payload)}']
                    if data is not None: headers.append('Content-Type: application/json')
                    if cookie: headers.append(f'Cookie: {cookie}')
                    if csrf: headers.append(f'X-CSRF-Token: {csrf}')
                    tls.sendall(('\r\n'.join(headers)+'\r\n\r\n').encode()+payload)
                    response=http.client.HTTPResponse(tls); response.begin(); content=response.read()
                    headers=dict(response.getheaders())
                    result=json.loads(content) if headers.get('Content-Type','').startswith('application/json') else content.decode('utf-8')
                    return response.status,headers,result
        def check(lines, first):
            if not any('Local Core/Web test running on loopback HTTPS' in line for line in lines):
                summary=' | '.join(line.strip() for line in lines if '[CHRDK_Web]' in line or 'Local Core/Web' in line)
                raise RuntimeError('Web did not enable the Core integration: '+summary[-3000:])
            status,headers,page=request('/local-test-forum')
            if status != 200 or 'Не вводите настоящие игровые пароли' not in page or '/local-test-start.js' not in page:
                raise RuntimeError('Local test interface missing or unsafe')
            status,_,script=request('/local-test-forum.js')
            if status != 200 or '/api/auth/login' not in script or '/api/feedback/actions' not in script:
                raise RuntimeError('Local test interface is not connected to the real API')
            login={'name':'Alice','password':'synthetic-secret','totp':'','remember':False}
            if first:
                status,headers,_=request('/api/auth/login',{**login,'password':'wrong'})
                if status != 403 or 'Set-Cookie' in headers: raise RuntimeError('Wrong password accepted')
            status,headers,data=request('/api/auth/login',login)
            if status != 200 or not data.get('csrf') or 'Set-Cookie' not in headers: raise RuntimeError(f'Synthetic login failed: {status}')
            cookie=headers['Set-Cookie'].split(';',1)[0]; csrf=data['csrf']
            if first:
                status,_,_=request('/api/forum/actions',{'action':'create','category':'IDEAS','title':'Synthetic topic','body':'Test post'},cookie,csrf)
                if status != 200: raise RuntimeError(f'Synthetic forum post failed: {status}')
                status,_,_=request('/api/feedback/actions',{'action':'create','body':'Synthetic private appeal'},cookie,csrf)
                if status != 200: raise RuntimeError(f'Synthetic appeal failed: {status}')
            status,_,forum=request('/api/forum')
            if status != 200 or 'Synthetic topic' not in json.dumps(forum): raise RuntimeError('Synthetic topic unavailable after restart')
            if 'Synthetic private appeal' in json.dumps(forum): raise RuntimeError('Private appeal leaked publicly')
            status,_,tickets=request('/api/feedback/actions',{'action':'list'},cookie,csrf)
            if status != 200 or 'Synthetic private appeal' not in json.dumps(tickets): raise RuntimeError('Synthetic appeal unavailable after restart')
            if first and args.browser:
                browser=Path(__file__).resolve().parents[2]/'web/tests/local-browser-smoke.cjs'
                subprocess.run(['node',str(browser),f'https://{HOST}:{port}'],check=True,timeout=90)
        for number in (2,3):
            run_once(work,java,logs/f'local-web-{number}.log',{'CHRDK_Core','CHRDK_Web'},600,lambda lines: check(lines,number==2))
            if (core/'local-web.setup-request').exists() or not (core/'local-web-state'/'local-web.ready').is_file():
                raise RuntimeError('Local setup did not complete correctly')
        proxy_cert,proxy_key=prepare_proxy(web,work)
        text=config.read_text()
        text=replace_once(text,f"  origin: 'https://{HOST}:{port}'", "  origin: 'https://chrdk.space'")
        text=replace_once(text,'  proxy-enabled: false','  proxy-enabled: true')
        config.write_text(text)
        def check_proxy(lines):
            if not any('Local Core/Web proxy test running on loopback mTLS' in line for line in lines):
                summary=' | '.join(line.strip() for line in lines if '[CHRDK_Web]' in line or 'Local Core/Web' in line)
                raise RuntimeError('Web did not enable the proxy integration: '+summary[-3000:])
            exercise_proxy(port,cert,proxy_cert,proxy_key)
        run_once(work,java,logs/'local-web-proxy.log',{'CHRDK_Core','CHRDK_Web'},600,check_proxy)
        exercise_migration_guard(work,java,logs,port)
        exercise_guarded_launch(work,java,logs)
    print('Disposable Core/Web plugins: synthetic HTTPS/PHP/mTLS and plugin/process migration guards passed.')


if __name__=='__main__':
    main()
