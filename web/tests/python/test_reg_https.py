"""Exercise the staged read-only HTTPS bridge with real PHP, cURL and a local TLS CA."""
import json
import importlib.util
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
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT=Path(__file__).resolve().parents[3]
SOURCE=ROOT/'web/reg-hosting/api-https.php'

class HttpsPackageTest(unittest.TestCase):
    def test_package_is_reproducible_and_only_contains_the_separate_bridge(self):
        spec=importlib.util.spec_from_file_location('https_probe_builder',ROOT/'web/tools/build_reg_https_probe.py')
        builder=importlib.util.module_from_spec(spec); spec.loader.exec_module(builder)
        with tempfile.TemporaryDirectory() as folder:
            a,b=Path(folder)/'a.zip',Path(folder)/'b.zip'
            builder.build(a); builder.build(b)
            self.assertEqual(a.read_bytes(),b.read_bytes())
            with zipfile.ZipFile(a) as archive:
                self.assertEqual(archive.namelist(),['api-https.php'])
                self.assertEqual(archive.read('api-https.php'),SOURCE.read_bytes())

class Upstream(BaseHTTPRequestHandler):
    protocol_version='HTTP/1.0'
    def do_GET(self):
        self.server.seen.append((self.path,dict(self.headers)))
        if self.server.redirect:
            self.send_response(302); self.send_header('Location','http://example.invalid/'); self.send_header('Content-Length','0'); self.end_headers(); return
        body=json.dumps({'path':self.path}).encode()
        self.send_response(200); self.send_header('Content-Type','application/json'); self.send_header('Content-Length',str(len(body))); self.end_headers(); self.wfile.write(body)
    def log_message(self,*args): pass

class QuietTestServer(ThreadingHTTPServer):
    def handle_error(self, request, client_address):
        # Failed TLS validation can close a socket before the HTTP handler reads it.
        pass

class HttpsBridgeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        php=shutil.which('php'); openssl=shutil.which('openssl')
        if not php or not openssl or subprocess.run([php,'-r',"exit(function_exists('curl_init') ? 0 : 1);"],check=False).returncode:
            if os.getenv('REQUIRE_PHP')=='1': raise RuntimeError('PHP/cURL and OpenSSL required')
            raise unittest.SkipTest('PHP/cURL or OpenSSL unavailable')
        cls.temp=tempfile.TemporaryDirectory(); root=Path(cls.temp.name)
        def cmd(*args): subprocess.run([openssl,*args],cwd=root,check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        cmd('req','-x509','-newkey','rsa:2048','-nodes','-keyout','ca.key','-out','ca.pem','-days','1','-subj','/CN=CHRDK Test CA',
            '-addext','basicConstraints=critical,CA:TRUE','-addext','keyUsage=critical,keyCertSign,cRLSign')
        cmd('req','-newkey','rsa:2048','-nodes','-keyout','server.key','-out','server.csr','-subj','/CN=127.0.0.1')
        (root/'ext.cnf').write_text('basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\nsubjectAltName=IP:127.0.0.1\n')
        cmd('x509','-req','-in','server.csr','-CA','ca.pem','-CAkey','ca.key','-CAcreateserial','-days','1','-out','server.pem','-extfile','ext.cnf')
        cls.backend=QuietTestServer(('127.0.0.1',0),Upstream); cls.backend.seen=[]; cls.backend.redirect=False
        ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER); ctx.load_cert_chain(root/'server.pem',root/'server.key')
        cls.backend.socket=ctx.wrap_socket(cls.backend.socket,server_side=True)
        cls.thread=threading.Thread(target=cls.backend.serve_forever,daemon=True); cls.thread.start()
        source=SOURCE.read_text(); orig="const UPSTREAM = 'https://web-api.chrdk.space:18566';"
        assert source.count(orig)==1
        assert 'CURLOPT_SSL_VERIFYPEER => true' in source and 'CURLOPT_SSL_VERIFYHOST => 2' in source
        assert 'CURLOPT_PROTOCOLS => CURLPROTO_HTTPS' in source
        port=cls.backend.server_port
        for name,upstream,trust in [
            ('trusted',f'https://127.0.0.1:{port}',True),
            ('wrong-host',f'https://localhost:{port}',True),
            ('untrusted',f'https://127.0.0.1:{port}',False),
            ('http',f'http://127.0.0.1:{port}',True),
        ]:
            code=source.replace(orig,f"const UPSTREAM = '{upstream}';")
            if trust: code=code.replace('    CURLOPT_HTTPGET => true,',f"    CURLOPT_CAINFO => '{root / 'ca.pem'}',\n    CURLOPT_HTTPGET => true,")
            # Test-only diagnostics; these values refer exclusively to the synthetic local server.
            code=code.replace('curl_close($ch);',f"file_put_contents('{root / (name+'.log')}', json_encode([curl_error($ch), $ok, $status, $contentType, $body]));\ncurl_close($ch);")
            (root/f'{name}.php').write_text(code)
        with socket.socket() as sock: sock.bind(('127.0.0.1',0)); php_port=sock.getsockname()[1]
        cls.base=f'http://127.0.0.1:{php_port}'
        env=dict(os.environ,NO_PROXY='127.0.0.1,localhost',no_proxy='127.0.0.1,localhost')
        cls.proc=subprocess.Popen([php,'-S',f'127.0.0.1:{php_port}','-t',str(root)],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,env=env)
        for _ in range(100):
            if cls.proc.poll() is not None: raise RuntimeError('PHP failed to start')
            try:
                with socket.create_connection(('127.0.0.1',php_port),timeout=.1): break
            except OSError: time.sleep(.05)
        else: raise RuntimeError('PHP server did not start')
    @classmethod
    def tearDownClass(cls):
        cls.proc.terminate(); cls.proc.wait(timeout=5); cls.backend.shutdown(); cls.backend.server_close(); cls.thread.join(timeout=5); cls.temp.cleanup()
    def setUp(self): self.backend.seen.clear(); self.backend.redirect=False
    def request(self,name,query='route=news',method='GET',headers=None):
        req=urllib.request.Request(f'{self.base}/{name}.php?{query}',method=method,headers=headers or {})
        try: response=urllib.request.urlopen(req,timeout=8)
        except urllib.error.HTTPError as error: response=error
        with response: return response.status,response.read()
    def test_trusted_tls_only_public_requests_and_no_credentials(self):
        status,body=self.request('trusted','route=forum&q=hello',headers={'Cookie':'secret=1','Authorization':'Bearer secret','X-Forwarded-For':'1.2.3.4'})
        debug=Path(self.temp.name)/'trusted.log'
        self.assertEqual(status,200,debug.read_text() if debug.exists() else 'no curl diagnostic'); self.assertEqual(json.loads(body)['path'],'/api/forum?q=hello')
        headers={key.lower():value for key,value in self.backend.seen[-1][1].items()}
        for header in ('cookie','authorization','x-forwarded-for'): self.assertNotIn(header,headers)
        self.assertEqual(self.request('trusted',method='POST')[0],405)
        self.assertEqual(self.request('trusted','route=news&route=forum')[0],400)
        self.assertEqual(len(self.backend.seen),1)
    def test_chat_route_is_read_only_and_rejects_extra_parameters(self):
        status,body=self.request('trusted','route=chat',headers={'Cookie':'secret=1','Authorization':'Bearer secret'})
        self.assertEqual(status,200)
        self.assertEqual(json.loads(body)['path'],'/api/chat')
        headers={key.lower():value for key,value in self.backend.seen[-1][1].items()}
        self.assertNotIn('cookie',headers)
        self.assertNotIn('authorization',headers)
        self.assertEqual(self.request('trusted','route=chat&q=private')[0],400)
        self.assertEqual(self.request('trusted','route=chat',method='POST')[0],405)
        self.assertEqual(len(self.backend.seen),1)
    def test_untrusted_certificate_wrong_name_and_http_fail_closed(self):
        for variant in ('untrusted','wrong-host','http'):
            status,body=self.request(variant)
            self.assertEqual(status,503,variant); self.assertEqual(json.loads(body),{'error':'unavailable'})
        self.assertEqual(self.backend.seen,[])
    def test_https_redirect_never_followed(self):
        self.backend.redirect=True
        self.assertEqual(self.request('trusted')[0],503)
        self.assertEqual(len(self.backend.seen),1)

if __name__=='__main__': unittest.main()
