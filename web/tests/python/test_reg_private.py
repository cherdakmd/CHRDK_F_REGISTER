"""Exercise the disabled private bridge with synthetic credentials and local TLS only."""
import base64
import json
import os
from pathlib import Path
import shutil
import socket
import ssl
import subprocess
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT=Path(__file__).resolve().parents[3]
SOURCE=ROOT/'web/reg-hosting/api-private.php'
TOKEN=base64.urlsafe_b64encode(b'X'*32).decode().rstrip('=')
CSRF=base64.urlsafe_b64encode(b'Y'*32).decode().rstrip('=')
COOKIE='__Host-chrdk_session='+TOKEN

class Upstream(BaseHTTPRequestHandler):
    protocol_version='HTTP/1.0'
    def do_GET(self):
        self.server.seen.append((self.path,dict(self.headers),b''))
        body=json.dumps({'path':self.path}).encode()
        self.send_response(200); self.send_header('Content-Type','application/json'); self.send_header('Content-Length',str(len(body))); self.end_headers(); self.wfile.write(body)
    def do_POST(self):
        length=int(self.headers.get('Content-Length','0'))
        data=self.rfile.read(length)
        self.server.seen.append((self.path,dict(self.headers),data))
        if self.server.mode=='redirect':
            self.send_response(302); self.send_header('Location','https://example.invalid/'); self.send_header('Content-Length','0'); self.end_headers(); return
        status=200; payload={'ok':True}
        if self.path=='/api/auth/login': payload['csrf']=CSRF
        if self.path=='/api/auth/session': payload.update({'csrf':CSRF,'name':'Alice'})
        if self.server.mode=='failure': status=403; payload={'ok':False}
        if self.server.mode=='diagnostic': status=403; payload={'ok':False,'detail':'FAKE-SECRET-DIAGNOSTIC'}
        if self.server.mode=='rate-limit': status=429; payload={'ok':False}
        data=json.dumps(payload).encode()
        if self.server.mode=='duplicate-json' and self.path=='/api/auth/login':
            data=('{"ok":true,"ok":true,"csrf":"'+CSRF+'","csrf":"'+CSRF+'"}').encode()
        self.send_response(status); self.send_header('Content-Type','application/json')
        if self.path=='/api/auth/login' and status==200:
            cookie=COOKIE+'; Path=/; Secure; HttpOnly; SameSite=Strict'
            if self.server.mode=='badcookie': cookie+='; Domain=example.org'
            self.send_header('Set-Cookie',cookie)
            if self.server.mode=='twocookies': self.send_header('Set-Cookie',cookie)
        if self.path=='/api/auth/logout' and status==200:
            cleared='__Host-chrdk_session=; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=0'
            if self.server.mode=='badclear': cleared+='; Domain=evil.test'
            self.send_header('Set-Cookie',cleared)
        if self.server.mode=='bad-forum-cookie': self.send_header('Set-Cookie',COOKIE+'; Path=/; Secure; HttpOnly; SameSite=Strict')
        self.send_header('Content-Length',str(len(data))); self.end_headers(); self.wfile.write(data)
    def log_message(self,*args): pass

class QuietServer(ThreadingHTTPServer):
    def handle_error(self,*args): pass

class PrivateBridgeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        php=shutil.which('php'); openssl=shutil.which('openssl')
        if not php or not openssl or subprocess.run([php,'-r',"exit(function_exists('curl_init') ? 0 : 1);"],check=False).returncode:
            if os.getenv('REQUIRE_PHP')=='1': raise RuntimeError('PHP/cURL and OpenSSL required')
            raise unittest.SkipTest('PHP/cURL or OpenSSL unavailable')
        cls.temp=tempfile.TemporaryDirectory(); root=Path(cls.temp.name)
        def cmd(*args): subprocess.run([openssl,*args],cwd=root,check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        cmd('req','-x509','-newkey','rsa:2048','-nodes','-keyout','ca.key','-out','ca.pem','-days','1','-subj','/CN=Test CA',
            '-addext','basicConstraints=critical,CA:TRUE','-addext','keyUsage=critical,keyCertSign,cRLSign')
        cmd('req','-newkey','rsa:2048','-nodes','-keyout','server.key','-out','server.csr','-subj','/CN=127.0.0.1')
        (root/'ext.cnf').write_text('basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\nsubjectAltName=IP:127.0.0.1\n')
        cmd('x509','-req','-in','server.csr','-CA','ca.pem','-CAkey','ca.key','-CAcreateserial','-days','1','-out','server.pem','-extfile','ext.cnf')
        cmd('req','-newkey','rsa:2048','-nodes','-keyout','client.key','-out','client.csr','-subj','/CN=Test Proxy')
        (root/'client-ext.cnf').write_text('basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature\nextendedKeyUsage=clientAuth\n')
        cmd('x509','-req','-in','client.csr','-CA','ca.pem','-CAkey','ca.key','-CAcreateserial','-days','1','-out','client.pem','-extfile','client-ext.cnf')
        # Certificate with no public CA, as created by the offline setup utility.
        cmd('req','-x509','-newkey','rsa:2048','-nodes','-keyout','leaf-server.key','-out','leaf-server.pem','-days','1',
            '-subj','/CN=127.0.0.1','-addext','subjectAltName=IP:127.0.0.1',
            '-addext','basicConstraints=critical,CA:FALSE','-addext','extendedKeyUsage=serverAuth')
        os.chmod(root/'client.key',0o600)
        front=root/'front'; front.mkdir()
        cls.backend=QuietServer(('127.0.0.1',0),Upstream); cls.backend.seen=[]; cls.backend.mode='ok'
        ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER); ctx.load_cert_chain(root/'server.pem',root/'server.key')
        ctx.load_verify_locations(root/'ca.pem'); ctx.verify_mode=ssl.CERT_REQUIRED
        cls.backend.socket=ctx.wrap_socket(cls.backend.socket,server_side=True)
        cls.thread=threading.Thread(target=cls.backend.serve_forever,daemon=True); cls.thread.start()
        cls.leafBackend=QuietServer(('127.0.0.1',0),Upstream); cls.leafBackend.seen=[]; cls.leafBackend.mode='ok'
        leaf_ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER); leaf_ctx.load_cert_chain(root/'leaf-server.pem',root/'leaf-server.key')
        leaf_ctx.load_verify_locations(root/'ca.pem'); leaf_ctx.verify_mode=ssl.CERT_REQUIRED
        cls.leafBackend.socket=leaf_ctx.wrap_socket(cls.leafBackend.socket,server_side=True)
        cls.leafThread=threading.Thread(target=cls.leafBackend.serve_forever,daemon=True); cls.leafThread.start()
        source=SOURCE.read_text(); port=cls.backend.server_port
        assert 'const PRIVATE_BRIDGE_ENABLED = false;' in source
        assert 'CURLOPT_SSL_VERIFYPEER => true' in source and 'CURLOPT_SSL_VERIFYHOST => 2' in source and 'CURLOPT_PROTOCOLS => CURLPROTO_HTTPS' in source
        original="const UPSTREAM = 'https://web-api.chrdk.space:18566';"
        assert source.count(original)==1
        for name,upstream,enabled,simulate_https,trust in (
                ('trusted',f'https://127.0.0.1:{port}',True,True,True),
                ('disabled',f'https://127.0.0.1:{port}',False,True,True),
                ('plain-front',f'https://127.0.0.1:{port}',True,False,True),
                ('untrusted',f'https://127.0.0.1:{port}',True,True,False),
                ('wrong-host',f'https://localhost:{port}',True,True,True),
                ('http-backend',f'http://127.0.0.1:{port}',True,True,True)):
            code=source.replace(original,f"const UPSTREAM = '{upstream}';")
            if enabled: code=code.replace('const PRIVATE_BRIDGE_ENABLED = false;', 'const PRIVATE_BRIDGE_ENABLED = true;')
            if simulate_https: code=code.replace('declare(strict_types=1);',"declare(strict_types=1);\n$_SERVER['HTTPS']='on'; // test-only synthetic front-end TLS")
            if trust: code=code.replace('    CURLOPT_POST => true,', f"    CURLOPT_CAINFO => '{root / 'ca.pem'}',\n    CURLOPT_POST => true,")
            (front/f'{name}.php').write_text(code)
        # Login-only boundary is byte-for-byte the same bridge except that the
        # two writing routes are not present, so it cannot enable them accidentally.
        login_source=(ROOT/'web/reg-hosting/api-login-only.php').read_text()
        removed=("elseif ($route === 'route=forum') { $path = '/api/forum/actions'; $maxBody = 24000; }\n"
                 "elseif ($route === 'route=feedback') { $path = '/api/feedback/actions'; $maxBody = 24000; }\n")
        assert source.count(removed)==1 and login_source==source.replace(removed,'')
        login_source=login_source.replace(original,f"const UPSTREAM = 'https://127.0.0.1:{port}';")
        login_source=login_source.replace('const PRIVATE_BRIDGE_ENABLED = false;', 'const PRIVATE_BRIDGE_ENABLED = true;')
        login_source=login_source.replace('declare(strict_types=1);',"declare(strict_types=1);\n$_SERVER['HTTPS']='on'; // synthetic TLS")
        login_source=login_source.replace('    CURLOPT_POST => true,', f"    CURLOPT_CAINFO => '{root / 'ca.pem'}',\n    CURLOPT_POST => true,")
        (front/'login-only.php').write_text(login_source)
        # Fixed, owner-controlled fallback directory works without PHP environment settings.
        private=root/'chrdk-web-private'; private.mkdir(mode=0o700)
        shutil.copyfile(root/'client.pem',private/'proxy-client.pem')
        shutil.copyfile(root/'client.key',private/'proxy-client.key')
        os.chmod(private/'proxy-client.key',0o600)
        cls.private=private; cls.ca=root/'ca.pem'
        (front/'fallback.php').write_text((front/'trusted.php').read_text().replace("getenv($environment)","false"))
        # Real cURL trust must come from the fixed CA file, not a test-injected option.
        default_ca=(front/'fallback.php').read_text().replace(f"    CURLOPT_CAINFO => '{root / 'ca.pem'}',\n",'')
        (front/'default-ca.php').write_text(default_ca)
        leaf=default_ca.replace(f"https://127.0.0.1:{port}",f"https://127.0.0.1:{cls.leafBackend.server_port}")
        (front/'leaf-ca.php').write_text(leaf)
        cls.leafCertificate=root/'leaf-server.pem'
        # An explicitly empty setting and a web-accessible key never fall back.
        (front/'missing-key.php').write_text((front/'trusted.php').read_text().replace("getenv($environment)","''"))
        (front/'inside-key.php').write_text((front/'trusted.php').read_text().replace("getenv($environment)","__DIR__ . '/exposed.key'"))
        (front/'exposed.key').write_text('not a key'); os.chmod(front/'exposed.key',0o600)
        public_source=(ROOT/'web/reg-hosting/api-https.php').read_text()
        assert 'const PUBLIC_BRIDGE_MTLS = false;' in public_source
        original_public="const UPSTREAM = 'https://web-api.chrdk.space:18566';"
        public=public_source.replace(original_public,f"const UPSTREAM = 'https://127.0.0.1:{port}';")
        public=public.replace('const PUBLIC_BRIDGE_MTLS = false;', 'const PUBLIC_BRIDGE_MTLS = true;')
        (front/'public-mtls.php').write_text(public)
        with socket.socket() as sock: sock.bind(('127.0.0.1',0)); php_port=sock.getsockname()[1]
        cls.base=f'http://127.0.0.1:{php_port}'
        env=dict(os.environ,NO_PROXY='127.0.0.1,localhost',no_proxy='127.0.0.1,localhost', CHRDK_WEB_PROXY_CERT=str(root/'client.pem'), CHRDK_WEB_PROXY_KEY=str(root/'client.key'))
        cls.proc=subprocess.Popen([php,'-S',f'127.0.0.1:{php_port}','-t',str(front)],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,env=env)
        for _ in range(100):
            if cls.proc.poll() is not None: raise RuntimeError('PHP failed to start')
            try:
                with socket.create_connection(('127.0.0.1',php_port),timeout=.1): break
            except OSError: time.sleep(.05)
        else: raise RuntimeError('PHP server did not start')
    @classmethod
    def tearDownClass(cls):
        cls.proc.terminate(); cls.proc.wait(timeout=5); cls.backend.shutdown(); cls.backend.server_close(); cls.thread.join(timeout=5)
        cls.leafBackend.shutdown(); cls.leafBackend.server_close(); cls.leafThread.join(timeout=5); cls.temp.cleanup()
    def setUp(self): self.backend.seen.clear(); self.backend.mode='ok'
    def request(self, variant='trusted', route='login', body=b'{"name":"Alice","password":"FAKE","totp":"","remember":false}', headers=None, method='POST'):
        incoming={'Host':'chrdk.space','Origin':'https://chrdk.space','Content-Type':'application/json'}
        incoming.update(headers or {})
        req=urllib.request.Request(f'{self.base}/{variant}.php?route={route}',data=body if method=='POST' else None,headers=incoming,method=method)
        try: response=urllib.request.urlopen(req,timeout=12)
        except urllib.error.HTTPError as error: response=error
        with response: return response.status,dict(response.headers),response.read()
    def test_login_only_bridge_rejects_all_writing_routes_before_forwarding(self):
        status,headers,body=self.request('login-only',headers={'X-Chrdk-Client-IP':'198.51.100.88','Authorization':'Bearer secret'})
        self.assertEqual(status,200); self.assertEqual(json.loads(body),{'ok':True,'csrf':CSRF})
        self.assertEqual(headers['Set-Cookie'],COOKIE+'; Path=/; Secure; HttpOnly; SameSite=Strict')
        forwarded={k.lower():v for k,v in self.backend.seen[-1][1].items()}
        self.assertEqual(forwarded['x-chrdk-client-ip'],'127.0.0.1'); self.assertNotIn('authorization',forwarded)
        self.assertEqual(self.request('login-only',route='session',body=b'{}',headers={'Cookie':COOKIE})[0],200)
        self.assertEqual(self.request('login-only',route='logout',body=b'{}',headers={'Cookie':COOKIE})[0],403)
        self.assertEqual(self.request('login-only',route='logout',body=b'{}',headers={'Cookie':COOKIE,'X-CSRF-Token':CSRF})[0],200)
        count=len(self.backend.seen)
        for route in ('forum','feedback','forum&route=login','login&route=forum','unknown'):
            self.assertEqual(self.request('login-only',route=route,headers={'Cookie':COOKIE,'X-CSRF-Token':CSRF})[0],400)
        self.assertEqual(self.request('login-only',headers={'Origin':'https://evil.test'})[0],403)
        self.assertEqual(len(self.backend.seen),count)

    def test_binding_is_disabled_by_default_and_filters_credentials(self):
        payload=json.dumps({'name':'Alice','code':'A'*32,'password':'FAKE-SITE-PASSWORD'}).encode()
        self.assertEqual(self.request('disabled',route='bind',body=payload)[0],503)
        self.assertEqual(self.backend.seen,[])
        for variant in ('trusted','login-only'):
            status,headers,body=self.request(variant,route='bind',body=payload,headers={
                'Cookie':COOKIE,'X-CSRF-Token':CSRF,'Authorization':'Bearer secret','X-Forwarded-For':'198.51.100.3'})
            self.assertEqual(status,200); self.assertEqual(json.loads(body),{'ok':True})
            self.assertNotIn('Set-Cookie',headers)
            path,forwarded,forwarded_body=self.backend.seen[-1]; forwarded={k.lower():v for k,v in forwarded.items()}
            self.assertEqual(path,'/api/auth/bind'); self.assertEqual(json.loads(forwarded_body),json.loads(payload))
            for key in ('cookie','authorization','x-csrf-token','x-forwarded-for'): self.assertNotIn(key,forwarded)
            self.assertEqual(forwarded['x-chrdk-client-ip'],'127.0.0.1')
        count=len(self.backend.seen)
        self.assertEqual(self.request('trusted',route='bind',body=payload,headers={'Origin':'https://evil.test'})[0],403)
        self.assertEqual(len(self.backend.seen),count)
        self.backend.mode='bad-forum-cookie'
        status,headers,_=self.request('trusted',route='bind',body=payload)
        self.assertEqual(status,503); self.assertNotIn('Set-Cookie',headers)

    def test_login_forwards_only_allowlisted_headers_and_valid_cookie(self):
        status,headers,body=self.request(headers={'Cookie':'unrelated=secret','Authorization':'Bearer secret','X-Forwarded-For':'1.2.3.4','X-Chrdk-Client-IP':'203.0.113.9'})
        self.assertEqual(status,200); self.assertEqual(json.loads(body),{'ok':True,'csrf':CSRF})
        self.assertEqual(headers['Set-Cookie'],COOKIE+'; Path=/; Secure; HttpOnly; SameSite=Strict')
        self.assertEqual(headers['Cache-Control'],'no-store')
        path,forwarded,content=self.backend.seen[-1]; forwarded={k.lower():v for k,v in forwarded.items()}
        self.assertEqual(path,'/api/auth/login'); self.assertEqual(json.loads(content)['password'],'FAKE')
        for key in ('cookie','authorization','x-forwarded-for'): self.assertNotIn(key,forwarded)
        self.assertEqual(forwarded['origin'],'https://chrdk.space')
        self.assertEqual(forwarded['x-chrdk-client-ip'],'127.0.0.1')
    def test_fixed_private_files_work_without_environment_and_reject_bad_permissions(self):
        self.assertEqual(self.request('fallback')[0],200)
        self.assertEqual(len(self.backend.seen),1)
        key=self.private/'proxy-client.key'
        try:
            os.chmod(key,0o644)
            self.assertEqual(self.request('fallback')[0],503)
            os.chmod(key,0o600)
            os.chmod(self.private,0o777)
            self.assertEqual(self.request('fallback')[0],503)
            self.assertEqual(len(self.backend.seen),1)
        finally:
            os.chmod(key,0o600)
            os.chmod(self.private,0o700)

    def test_fixed_ca_is_used_and_an_untrusted_replacement_is_rejected(self):
        ca=self.private/'web-server-ca.pem'
        try:
            shutil.copyfile(self.ca,ca)
            self.assertEqual(self.request('default-ca')[0],200)
            self.assertEqual(len(self.backend.seen),1)
            ca.write_bytes((self.private/'proxy-client.pem').read_bytes())
            self.assertEqual(self.request('default-ca')[0],503)
            self.assertEqual(len(self.backend.seen),1)
        finally: ca.unlink(missing_ok=True)

    def test_generated_style_self_signed_server_certificate_can_be_pinned(self):
        ca=self.private/'web-server-ca.pem'; self.leafBackend.seen.clear()
        try:
            shutil.copyfile(self.leafCertificate,ca)
            self.assertEqual(self.request('leaf-ca')[0],200)
            self.assertEqual(len(self.leafBackend.seen),1)
            shutil.copyfile(self.ca,ca)
            self.assertEqual(self.request('leaf-ca')[0],503)
            self.assertEqual(len(self.leafBackend.seen),1)
        finally: ca.unlink(missing_ok=True)

    def test_public_get_can_use_same_pinned_proxy_without_forwarding_credentials(self):
        ca=self.private/'web-server-ca.pem'
        try:
            shutil.copyfile(self.ca,ca)
            status,_,body=self.request('public-mtls',route='forum&page=2',method='GET',headers={
                'Cookie':'secret=1','Authorization':'Bearer secret','X-Forwarded-For':'198.51.100.3',
                'X-Chrdk-Client-IP':'203.0.113.3'})
            self.assertEqual(status,200); self.assertEqual(json.loads(body)['path'],'/api/forum?page=2')
            path,forwarded,_=self.backend.seen[-1]; forwarded={k.lower():v for k,v in forwarded.items()}
            self.assertEqual(forwarded['x-chrdk-client-ip'],'127.0.0.1')
            for key in ('cookie','authorization','x-forwarded-for'): self.assertNotIn(key,forwarded)
            self.assertEqual(self.request('public-mtls',route='news&route=chat',method='GET')[0],400)
            ca.write_bytes((self.private/'proxy-client.pem').read_bytes())
            self.assertEqual(self.request('public-mtls',route='chat',method='GET')[0],503)
            self.assertEqual(len(self.backend.seen),1)
        finally: ca.unlink(missing_ok=True)

    def test_private_file_validation_is_the_same_for_public_and_private_bridges(self):
        first=SOURCE.read_text(); second=(ROOT/'web/reg-hosting/api-https.php').read_text()
        def body(text): return text[text.index('function private_proxy_file('):text.index('\n}',text.index('function private_proxy_file('))+2]
        self.assertEqual(body(first),body(second))

    def test_forum_sends_only_session_cookie_and_csrf(self):
        status,headers,_=self.request(route='forum',body=b'{"action":"notifications"}',headers={'Cookie':'other=1; '+COOKIE,'X-CSRF-Token':CSRF,'Authorization':'Bearer secret'})
        self.assertEqual(status,200); self.assertNotIn('Set-Cookie',headers)
        path,forwarded,_=self.backend.seen[-1]; forwarded={k.lower():v for k,v in forwarded.items()}
        self.assertEqual(path,'/api/forum/actions'); self.assertEqual(forwarded['cookie'],COOKIE); self.assertEqual(forwarded['x-csrf-token'],CSRF)
        self.assertNotIn('authorization',forwarded)
        for h in ({'Cookie':COOKIE+'; '+COOKIE,'X-CSRF-Token':CSRF}, {'Cookie':COOKIE,'X-CSRF-Token':'invalid'}, {'X-CSRF-Token':CSRF}):
            self.assertEqual(self.request(route='forum',headers=h)[0],403)
        self.assertEqual(len(self.backend.seen),1)
    def test_feedback_is_private_and_requires_cookie_and_csrf(self):
        status,headers,_=self.request(route='feedback',body=b'{"action":"list"}',headers={'Cookie':'other=1; '+COOKIE,'X-CSRF-Token':CSRF,'Authorization':'Bearer secret'})
        self.assertEqual(status,200); self.assertEqual(headers['Cache-Control'],'no-store'); self.assertNotIn('Set-Cookie',headers)
        path,forwarded,_=self.backend.seen[-1]; forwarded={k.lower():v for k,v in forwarded.items()}
        self.assertEqual(path,'/api/feedback/actions'); self.assertEqual(forwarded['cookie'],COOKIE); self.assertEqual(forwarded['x-csrf-token'],CSRF)
        self.assertNotIn('authorization',forwarded)
        self.assertEqual(self.request(route='feedback',body=b'{"action":"list"}',headers={'Cookie':COOKIE})[0],403)
        self.assertEqual(self.request('disabled',route='feedback',headers={'Cookie':COOKIE,'X-CSRF-Token':CSRF})[0],503)
        self.assertEqual(len(self.backend.seen),1)
    def test_session_refresh_and_logout_forward_cookie_and_require_csrf_for_logout(self):
        status,headers,body=self.request(route='session',body=b'{}',headers={'Cookie':COOKIE})
        self.assertEqual(status,200); self.assertEqual(json.loads(body),{'ok':True,'name':'Alice','csrf':CSRF})
        self.assertNotIn('Set-Cookie',headers)
        path,forwarded,_=self.backend.seen[-1]; forwarded={k.lower():v for k,v in forwarded.items()}
        self.assertEqual(path,'/api/auth/session'); self.assertEqual(forwarded['cookie'],COOKIE); self.assertNotIn('x-csrf-token',forwarded)
        self.assertEqual(self.request(route='session',body=b'{}')[0],403)
        self.assertEqual(self.request(route='logout',body=b'{}',headers={'Cookie':COOKIE})[0],403)
        status,headers,body=self.request(route='logout',body=b'{}',headers={'Cookie':COOKIE,'X-CSRF-Token':CSRF})
        self.assertEqual(status,200); self.assertEqual(json.loads(body),{'ok':True})
        self.assertEqual(headers['Set-Cookie'],'__Host-chrdk_session=; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=0')
        self.backend.mode='badclear'
        status,headers,_=self.request(route='logout',body=b'{}',headers={'Cookie':COOKIE,'X-CSRF-Token':CSRF})
        self.assertEqual(status,503); self.assertNotIn('Set-Cookie',headers)
    def test_default_disabled_http_origin_host_and_input_fail_closed(self):
        self.assertEqual(self.request('disabled')[0],503)
        self.assertEqual(self.request('plain-front',headers={'X-Forwarded-Proto':'https'})[0],403)
        self.assertEqual(self.request(headers={'Origin':'https://evil.test'})[0],403)
        self.assertEqual(self.request(headers={'Host':'evil.test'})[0],403)
        self.assertEqual(self.request(route='forum&extra=1')[0],400)
        self.assertEqual(self.request(headers={'Content-Type':'text/plain'})[0],400)
        self.assertEqual(self.request(body=b'x'*4097)[0],400)
        self.assertEqual(self.request(method='GET')[0],405)
        self.assertEqual(self.backend.seen,[])
    def test_tls_trust_redirect_and_cookie_injection_fail_closed(self):
        for variant in ('untrusted','wrong-host','http-backend','missing-key','inside-key'):
            self.assertEqual(self.request(variant)[0],503,variant)
        self.assertEqual(self.backend.seen,[])
        for mode in ('redirect','badcookie','twocookies'):
            self.backend.mode=mode
            status,headers,_=self.request(); self.assertEqual(status,503,mode); self.assertNotIn('Set-Cookie',headers)
        self.backend.mode='bad-forum-cookie'
        status,headers,_=self.request(route='forum',headers={'Cookie':COOKIE,'X-CSRF-Token':CSRF})
        self.assertEqual(status,503); self.assertNotIn('Set-Cookie',headers)
    def test_forum_rate_limit_passes_through_without_cookie(self):
        self.backend.mode='rate-limit'
        status,headers,body=self.request(route='forum',body=b'{"action":"notifications"}',headers={'Cookie':COOKIE,'X-CSRF-Token':CSRF})
        self.assertEqual(status,429); self.assertEqual(json.loads(body),{'ok':False}); self.assertNotIn('Set-Cookie',headers)
    def test_upstream_diagnostics_do_not_reach_browser_on_failure(self):
        self.backend.mode='diagnostic'
        for variant in ('trusted','login-only'):
            for route in ('bind','login','session','logout'):
                status,headers,body=self.request(variant,route=route,body=b'{}',headers={'Cookie':COOKIE,'X-CSRF-Token':CSRF})
                self.assertEqual(status,403); self.assertEqual(body,b'{"ok":false}')
                self.assertNotIn('Set-Cookie',headers); self.assertNotIn(b'FAKE-SECRET',body)
        for route in ('forum','feedback'):
            status,headers,body=self.request('trusted',route=route,body=b'{}',headers={'Cookie':COOKIE,'X-CSRF-Token':CSRF})
            self.assertEqual(status,403); self.assertEqual(body,b'{"ok":false}')
            self.assertNotIn('Set-Cookie',headers)

    def test_identity_success_json_is_normalized_before_forwarding(self):
        self.backend.mode='duplicate-json'
        for variant in ('trusted','login-only'):
            status,headers,body=self.request(variant)
            self.assertEqual(status,200); self.assertEqual(json.loads(body),{'ok':True,'csrf':CSRF})
            self.assertEqual(body.count(b'"ok"'),1); self.assertEqual(body.count(b'"csrf"'),1)
            self.assertIn('Set-Cookie',headers)

    def test_login_failure_preserves_status_without_cookie(self):
        self.backend.mode='failure'
        status,headers,body=self.request(); self.assertEqual(status,403); self.assertEqual(json.loads(body),{'ok':False}); self.assertNotIn('Set-Cookie',headers)

class LoginOnlySourceTest(unittest.TestCase):
    def test_login_bridge_defaults_disabled_and_is_restricted_version_of_private_bridge(self):
        source=SOURCE.read_text()
        removed=("elseif ($route === 'route=forum') { $path = '/api/forum/actions'; $maxBody = 24000; }\n"
                 "elseif ($route === 'route=feedback') { $path = '/api/feedback/actions'; $maxBody = 24000; }\n")
        self.assertEqual(source.count(removed),1)
        login=(ROOT/'web/reg-hosting/api-login-only.php').read_text()
        self.assertEqual(login,source.replace(removed,''))
        self.assertIn('const PRIVATE_BRIDGE_ENABLED = false;',login)
        self.assertNotIn('route=forum',login); self.assertNotIn('route=feedback',login)
        self.assertIn("if ($status !== 200) {", login)
        self.assertIn("? json_encode($data, JSON_UNESCAPED_SLASHES) : $response;", login)

if __name__=='__main__': unittest.main()
