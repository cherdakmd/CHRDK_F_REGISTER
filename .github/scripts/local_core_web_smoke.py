#!/usr/bin/env python3
"""Disposable Purpur/Core/Web lifecycle test; never deploy or use existing data."""
import argparse
import base64
import hashlib
import hmac
import struct
import http.client
import json
import os
from pathlib import Path
import shutil
import signal
import socket
import ssl
import subprocess
import sys
import tempfile
import time
import uuid
import zipfile

from purpur_smoke import run_once
from local_proxy_web_smoke import prepare_proxy, exercise as exercise_proxy
from public_readonly_proxy_smoke import exercise as exercise_public_readonly
from guarded_server_launch_smoke import exercise as exercise_guarded_launch

ROOT=Path(__file__).resolve().parents[2]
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


def setup_legacy_snapshot(work, core, web, legacy_core_jar, legacy_web_jar, gson, java, live_logs=None):
    """Create synthetic files with historical JARs, then prepare an offline copy."""
    repo=Path(__file__).resolve().parents[2]; fixtures=repo/'.github/scripts/legacy-fixtures/ru/cherdakmd'
    reference=work/'legacy-reference'; old_core=reference/'core'; old_web=reference/'web'; refused=reference/'web-refused'
    reference.mkdir(); old_web.mkdir(); refused.mkdir()
    for package,jar in (('chrdkregister',legacy_core_jar),('chrdkweb',legacy_web_jar)):
        classes=work/('classes-'+package); classes.mkdir()
        source=fixtures/package/('LegacyCoreFixture.java' if package=='chrdkregister' else 'LegacyWebFixture.java')
        classpath=os.pathsep.join((str(jar),str(gson)))
        subprocess.run([str(Path(shutil.which(java)).with_name('javac')),'-encoding','UTF-8','-cp',classpath,'-d',str(classes),str(source)],check=True,timeout=90)
        name='ru.cherdakmd.'+package+('.LegacyCoreFixture' if package=='chrdkregister' else '.LegacyWebFixture')
        arguments=[str(old_core)] if package=='chrdkregister' else [str(old_web/'community'),str(refused/'community')]
        subprocess.run([java,'-cp',os.pathsep.join((str(classes),classpath)),name,*arguments],check=True,timeout=90)
    if live_logs is not None:
        # Historical stores created these fixtures offline; now the actual old plugins must load,
        # serve and shut down with them before a migration candidate is prepared.
        shutil.copytree(old_core,core,dirs_exist_ok=True)
        shutil.copytree(old_web,web,dirs_exist_ok=True)
        with socket.socket() as sock:
            sock.bind(('127.0.0.1',0)); old_port=sock.getsockname()[1]
        (web/'config.yml').write_text(f"enabled: true\nhost: '127.0.0.1'\nport: {old_port}\npublic-read-only: false\ntls:\n  enabled: false\nnews:\n  github-enabled: false\n")
        def check_old(lines):
            if not any('CHRDK_Core enabled for Purpur' in line for line in lines):
                raise RuntimeError('Historical Core did not complete enable')
            if (work/'plugins/luckperms.jar').exists() and not any('[LuckPerms]' in line and 'Successfully enabled' in line for line in lines):
                raise RuntimeError('Historical server LuckPerms did not finish enable')
            if not any('CHRDK_Web read-only started on' in line for line in lines):
                raise RuntimeError('Historical Web read-only listener did not start')
            conn=http.client.HTTPConnection('127.0.0.1',old_port,timeout=10)
            try:
                conn.request('GET','/api/forum'); response=conn.getresponse()
                body=response.read(); forum=json.loads(body)
                if response.status!=200 or forum.get('topics')!=[]:
                    raise RuntimeError('Historical forum response not as expected')
            finally: conn.close()
        run_once(work,java,live_logs/'historical-plugins.log',{'CHRDK_Core','CHRDK_Web'},600,check_old)
        old_core,old_web=core,web
        # Back up the entire synthetic Core/Web plugin directories and historical JARs,
        # only after a graceful stop. This is not a production transaction.
        backup=work/'legacy-server-backup'; backup.mkdir()
        for directory in ('CHRDK_Core','CHRDK_Web','LuckPerms'):
            source=work/'plugins'/directory
            if source.exists(): shutil.copytree(source,backup/directory)
        for name in ('core.jar','web.jar','luckperms.jar'):
            source=work/'plugins'/name
            if source.exists(): shutil.copyfile(source,backup/name)
    data=old_core/'data.json'; original=data.read_bytes(); checksum=data.with_name('data.json.sha256').read_bytes()
    parsed=json.loads(original); accounts=parsed.get('accounts',{})
    if set(accounts)!={'alice','bob'} or any('webAccountId' in item for item in accounts.values()) or not accounts['bob'].get('totpSecret'):
        raise RuntimeError('Historical Core fixture did not create expected legacy identities')
    old_community=(old_web/'community/community.json').read_bytes()
    if json.loads(old_community).get('schema')!=2 or json.loads(old_community).get('topics')!=[]:
        raise RuntimeError('Historical Web did not create an empty schema-2 fixture')
    candidate=work/'legacy-candidate'
    subprocess.run([sys.executable,str(repo/'tools/web_identity/prepare_appeal_ids.py'),str(data),str(candidate)],check=True,timeout=30)
    verifier=repo/'tools/web_identity/verify_candidate.py'
    subprocess.run([sys.executable,str(verifier),str(data),str(candidate),str(old_web)],check=True,timeout=30)
    rejected=subprocess.run([sys.executable,str(verifier),str(data),str(candidate),str(refused)],capture_output=True,text=True,timeout=30)
    if rejected.returncode==0 or 'verified migration' not in rejected.stderr:
        raise RuntimeError('Unknown legacy forum/appeal owner was not rejected')
    if data.read_bytes()!=original or data.with_name('data.json.sha256').read_bytes()!=checksum or (old_web/'community/community.json').read_bytes()!=old_community:
        raise RuntimeError('Historical source files were modified')
    for name in ('data.json','data.json.sha256'): shutil.copyfile(candidate/name,core/name)
    if live_logs is None:
        (web/'community').mkdir(exist_ok=True); shutil.copyfile(old_web/'community/community.json',web/'community/community.json')


def synthetic_totp():
    key=base64.b32decode('JBSWY3DPEHPK3PXP'); step=int(time.time())//30
    digest=hmac.new(key,struct.pack('>Q',step),hashlib.sha1).digest(); offset=digest[-1]&15
    return str((struct.unpack('>I',digest[offset:offset+4])[0]&0x7fffffff)%1000000).zfill(6)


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
    parser.add_argument('--generated-proxy-credentials',action='store_true',help='use disposable credentials generated by the Windows setup logic')
    parser.add_argument('--legacy-core-jar',type=Path)
    parser.add_argument('--legacy-web-jar',type=Path)
    parser.add_argument('--gson-jar',type=Path)
    parser.add_argument('--legacy-live',action='store_true',help='exercise historical plugin lifecycle and synthetic restoration')
    parser.add_argument('--legacy-luckperms-jar',type=Path,help='optional LuckPerms dependency for the disposable historical server')
    args=parser.parse_args()
    if not args.accept_eula: parser.error('Minecraft EULA acceptance is required')
    legacy=all((args.legacy_core_jar,args.legacy_web_jar,args.gson_jar))
    if any((args.legacy_core_jar,args.legacy_web_jar,args.gson_jar)) and not legacy: parser.error('all legacy fixture JARs are required together')
    if args.legacy_live and not legacy: parser.error('--legacy-live requires all historical fixture JARs')
    if args.legacy_luckperms_jar and (not args.legacy_live or not args.legacy_luckperms_jar.is_file() or args.legacy_luckperms_jar.is_symlink()): parser.error('LuckPerms requires --legacy-live and a regular JAR')
    for artifact in (args.server_jar,args.core_jar,args.web_jar)+((args.legacy_core_jar,args.legacy_web_jar,args.gson_jar) if legacy else ()):
        if not artifact.is_file() or artifact.is_symlink(): parser.error('JAR must be a regular file')
    args.logs.mkdir(parents=True,exist_ok=False)
    logs=args.logs.resolve()
    with tempfile.TemporaryDirectory(prefix='chrdk-local-web-test-') as tmp:
        work=Path(tmp); plugins=work/'plugins'; plugins.mkdir()
        shutil.copyfile(args.server_jar,work/'server.jar')
        shutil.copyfile(args.legacy_core_jar if args.legacy_live else args.core_jar,plugins/'core.jar')
        shutil.copyfile(args.legacy_web_jar if args.legacy_live else args.web_jar,plugins/'web.jar')
        if args.legacy_luckperms_jar: shutil.copyfile(args.legacy_luckperms_jar,plugins/'luckperms.jar')
        (work/'eula.txt').write_text('eula=true\n')
        (work/'server.properties').write_text('server-ip=127.0.0.1\nserver-port=0\nonline-mode=true\nenable-rcon=false\nenable-query=false\nenable-status=false\nmax-players=1\nview-distance=3\nsimulation-distance=3\nlevel-name=isolated-web-smoke\n')
        java=os.environ.get('JAVA','java')
        core=plugins/'CHRDK_Core'; web=plugins/'CHRDK_Web'
        if args.legacy_live:
            core.mkdir(); web.mkdir()
            setup_legacy_snapshot(work,core,web,args.legacy_core_jar.resolve(),args.legacy_web_jar.resolve(),args.gson_jar.resolve(),java,logs)
            shutil.copyfile(args.core_jar,plugins/'core.jar'); shutil.copyfile(args.web_jar,plugins/'web.jar')
            # The test configuration enables only the disposable loopback listener.
            with zipfile.ZipFile(args.web_jar) as jar: (web/'config.yml').write_bytes(jar.read('config.yml'))
        else:
            run_once(work,java,logs/'first-default.log',{'CHRDK_Core','CHRDK_Web'},600)
            if not (core/'data.json').is_file() or not (core/'data.json.sha256').is_file():
                raise RuntimeError('Core did not persist its initial synthetic account snapshot')
            if legacy:
                setup_legacy_snapshot(work,core,web,args.legacy_core_jar.resolve(),args.legacy_web_jar.resolve(),args.gson_jar.resolve(),java)
            else: seed_synthetic_account(core/'data.json')
        core_config=core/'config.yml'; core_text=core_config.read_text()
        if args.legacy_live and 'web-local:' not in core_text: core_text+='\nweb-local:\n  enabled: false\n'
        core_config.write_text(replace_once(core_text,'web-local:\n  enabled: false','web-local:\n  enabled: true'))
        (core/'local-web.setup-request').write_text('CHRDK-LOCAL-WEB-SETUP-1\n',encoding='ascii')
        with socket.socket() as sock:
            sock.bind(('0.0.0.0',0)); port=sock.getsockname()[1]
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
            # Model the API probe and the Chromium user as distinct clients.
            # Both addresses are loopback; keep the real per-IP limits intact.
            with socket.create_connection(('127.0.0.1',port),timeout=10,source_address=('127.0.0.2',0)) as raw:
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
            if legacy and first:
                bob={'name':'Bob','password':'synthetic-bob-secret','totp':synthetic_totp(),'remember':False}
                status,_,_=request('/api/auth/login',bob)
                if status!=200: raise RuntimeError(f'Legacy TOTP login failed: {status}')
                status,_,_=request('/api/auth/login',bob)
                if status!=403: raise RuntimeError('Legacy TOTP replay was accepted')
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
        if legacy:
            expected=json.loads((work/'legacy-candidate/data.json').read_bytes())['accounts']
            actual=json.loads((core/'data.json').read_bytes())['accounts']
            for name in ('alice','bob'):
                for field in ('uuid','playerName','passwordHash','totpSecret','registeredAt','webAccountId'):
                    if expected[name].get(field)!=actual[name].get(field):
                        raise RuntimeError(f'Historical account {name}: {field} changed after restart')
            community=json.loads((web/'community/community.json').read_bytes())
            if community.get('schema')!=5:
                raise RuntimeError('Historical community did not advance to the expected schema')
        text=config.read_text()
        if args.generated_proxy_credentials:
            # Use the same generator as the Windows helper, against a disposable directory only.
            credentials_parent=work/'generated-credentials'; credentials_parent.mkdir()
            classpath=os.pathsep.join((str(ROOT/'web/build/classes/java/webSetup'),str(ROOT/'build/web-setup-smoke-classes')))
            subprocess.run([java,'-cp',classpath,'WebSetupSyntheticFixture',str(credentials_parent),HOST],check=True,timeout=120)
            generated=credentials_parent/'CHRDK-web-credentials'; server_keys=generated/'server'; site_keys=generated/'website-private'
            for filename in ('web-tls.p12','web-tls-password.txt','web-proxy-client.pem','web-server-ca.pem'):
                shutil.copyfile(server_keys/filename,web/filename); os.chmod(web/filename,0o600)
            proxy_cert,proxy_key=site_keys/'proxy-client.pem',site_keys/'proxy-client.key'
            cert=site_keys/'web-server-ca.pem'
            text=replace_once(text,"  password-source: 'environment'", "  password-source: 'file'")
            text=replace_once(text,"  server-trust-source: 'system'", "  server-trust-source: 'pinned'")
            os.environ.pop('JAVA_TOOL_OPTIONS',None); os.environ.pop('CHRDK_WEB_TLS_PASSWORD',None)
        else:
            proxy_cert,proxy_key=prepare_proxy(web,work)
        text=replace_once(text,f"  origin: 'https://{HOST}:{port}'", "  origin: 'https://chrdk.space'")
        text=replace_once(text,'  proxy-enabled: false','  proxy-enabled: true')
        config.write_text(text)
        def check_proxy(lines):
            if not any('Local Core/Web proxy test running on loopback mTLS' in line for line in lines):
                summary=' | '.join(line.strip() for line in lines if '[CHRDK_Web]' in line or 'Local Core/Web' in line)
                raise RuntimeError('Web did not enable the proxy integration: '+summary[-3000:])
            exercise_proxy(port,cert,proxy_cert,proxy_key)
        run_once(work,java,logs/'local-web-proxy.log',{'CHRDK_Core','CHRDK_Web'},600,check_proxy)
        if args.generated_proxy_credentials:
            # Reconfigure only this disposable server to exercise the real public read-only listener.
            local_config=config.read_text()
            public_config=replace_once(local_config,"host: '127.0.0.1'", "host: '0.0.0.0'")
            public_config=replace_once(public_config,'public-read-only: false','public-read-only: true')
            public_config=replace_once(public_config,'local-core-test:\n  enabled: true','local-core-test:\n  enabled: false')
            public_config=replace_once(public_config,'  proxy-enabled: true','  proxy-enabled: false')
            public_config=replace_once(public_config,'proxy-read-only:\n  enabled: false','proxy-read-only:\n  enabled: true')
            config.write_text(public_config)
            try:
                def check_public(lines):
                    if not any('CHRDK_Web pinned mTLS read-only proxy started' in line for line in lines):
                        raise RuntimeError('Pinned read-only proxy did not start')
                    exercise_public_readonly(port,cert,proxy_cert,proxy_key)
                run_once(work,java,logs/'public-readonly-proxy.log',{'CHRDK_Core','CHRDK_Web'},600,check_public)
            finally: config.write_text(local_config)
        exercise_migration_guard(work,java,logs,port)
        exercise_guarded_launch(work,java,logs)
        if args.legacy_live:
            # Restore the saved synthetic plugin directories and JARs, not only selected JSON.
            # This deliberately discards post-upgrade synthetic writes and is NOT production recovery.
            backup=work/'legacy-server-backup'
            for directory in ('CHRDK_Core','CHRDK_Web','LuckPerms'):
                target=plugins/directory; saved=backup/directory
                if target.exists(): shutil.rmtree(target)
                if saved.exists(): shutil.copytree(saved,target)
            for name in ('core.jar','web.jar','luckperms.jar'):
                if (backup/name).exists(): shutil.copyfile(backup/name,plugins/name)
            for directory in ('CHRDK_Core','CHRDK_Web','LuckPerms'):
                saved=backup/directory; target=plugins/directory
                if not saved.exists():
                    if target.exists(): raise RuntimeError('Unexpected restored synthetic plugin directory')
                    continue
                expected={p.relative_to(saved) for p in saved.rglob('*') if p.is_file()}
                actual={p.relative_to(target) for p in target.rglob('*') if p.is_file()}
                if expected!=actual or any((saved/p).read_bytes()!=(target/p).read_bytes() for p in expected):
                    raise RuntimeError('Synthetic rollback does not match the saved plugin set')
            for name in ('core.jar','web.jar','luckperms.jar'):
                if (backup/name).exists() and (backup/name).read_bytes()!=(plugins/name).read_bytes():
                    raise RuntimeError('Synthetic rollback JAR mismatch')
            os.environ.pop('JAVA_TOOL_OPTIONS',None)
            restored_port=int(next(line.split(':',1)[1] for line in (web/'config.yml').read_text().splitlines() if line.startswith('port:')))
            def check_restored(lines):
                if not any('CHRDK_Core enabled for Purpur' in line for line in lines) or not any('CHRDK_Web read-only started on' in line for line in lines):
                    raise RuntimeError('Historical plugins did not start after synthetic restoration')
                conn=http.client.HTTPConnection('127.0.0.1',restored_port,timeout=10)
                try:
                    conn.request('GET','/api/forum'); response=conn.getresponse()
                    if response.status!=200 or json.loads(response.read()).get('topics')!=[]:
                        raise RuntimeError('Historical forum not available after synthetic restoration')
                finally: conn.close()
            run_once(work,java,logs/'historical-restored.log',{'CHRDK_Core','CHRDK_Web'},600,check_restored)
            cp=os.pathsep.join((str(work/'classes-chrdkregister'),str(args.legacy_core_jar.resolve()),str(args.gson_jar.resolve())))
            subprocess.run([java,'-cp',cp,'ru.cherdakmd.chrdkregister.LegacyCoreFixture',str(core),'verify'],check=True,timeout=90)
            print('Historical plugins started and restored on disposable Purpur; newer synthetic writes were discarded.')
    print('Disposable Core/Web plugins: synthetic HTTPS/PHP/mTLS and plugin/process migration guards passed.' + (' Historical Core/Web candidate migration exercised.' if legacy else ''))


if __name__=='__main__':
    main()
