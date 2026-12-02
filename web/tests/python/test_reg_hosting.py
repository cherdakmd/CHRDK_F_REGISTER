import importlib.util
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT = Path(__file__).resolve().parents[3]
module_path = ROOT / 'web/tools/build_reg_hosting.py'
spec = importlib.util.spec_from_file_location('reg_hosting_builder', module_path)
builder = importlib.util.module_from_spec(spec)
spec.loader.exec_module(builder)

class PackageTest(unittest.TestCase):
    def test_package_is_reproducible_and_contains_only_public_preview(self):
        with tempfile.TemporaryDirectory() as folder:
            first, second = Path(folder)/'a.zip', Path(folder)/'b.zip'
            builder.build(first); builder.build(second)
            self.assertEqual(first.read_bytes(), second.read_bytes())
            with zipfile.ZipFile(first) as z:
                self.assertIsNone(z.testzip())
                self.assertEqual(set(z.namelist()), {'index.html','style.css','app.js','hero.png','api.php','README.txt'})
                app=z.read('app.js').decode()
                self.assertIn("fetch('/api.php?route=news',",app)
                self.assertIn("fetch('/api.php?route=forum&' +",app)
                self.assertNotIn("fetch('/api/news',",app)
                self.assertNotIn("fetch('/api/forum?' +",app)
                self.assertIn(b'only', z.read('api.php').lower())
                self.assertIn(b'mc.chrdk.space', z.read('index.html'))
                self.assertIn(b'mc.chrdk.space', z.read('app.js'))

    def test_frontend_update_contains_only_static_files_and_same_hosting_routes(self):
        import sys
        sys.path.insert(0,str(ROOT/'web/tools'))
        try:
            from build_reg_frontend_update import build_update
            with tempfile.TemporaryDirectory() as folder:
                first,second=Path(folder)/'update.zip',Path(folder)/'update2.zip'
                build_update(first); build_update(second)
                self.assertEqual(first.read_bytes(),second.read_bytes())
                with zipfile.ZipFile(first) as z:
                    self.assertEqual(set(z.namelist()),{'index.html','app.js'})
                    self.assertIn(b'mc.chrdk.space',z.read('index.html'))
                    self.assertIn(b'mc.chrdk.space',z.read('app.js'))
                    self.assertIn(b"/api.php?route=news",z.read('app.js'))
                    self.assertIn(b"/api.php?route=forum&",z.read('app.js'))
        finally: sys.path.pop(0)

    def test_https_frontend_switch_changes_only_bridge_routes(self):
        import sys
        sys.path.insert(0,str(ROOT/'web/tools'))
        try:
            from build_reg_https_frontend import build as build_switch
            with tempfile.TemporaryDirectory() as folder:
                folder=Path(folder); full,first,second=folder/'full.zip',folder/'update.zip',folder/'second.zip'
                builder.build(full); build_switch(first); build_switch(second)
                self.assertEqual(first.read_bytes(),second.read_bytes())
                with zipfile.ZipFile(full) as old, zipfile.ZipFile(first) as new:
                    self.assertEqual(new.namelist(),['app.js','index.html'])
                    self.assertEqual(new.read('index.html'),old.read('index.html'))
                    self.assertIn(b'mc.chrdk.space',new.read('index.html'))
                    before=old.read('app.js').decode('utf-8'); after=new.read('app.js').decode('utf-8')
                    self.assertEqual(after,before.replace('/api.php?route=news','/api-https.php?route=news').replace('/api.php?route=forum&','/api-https.php?route=forum&').replace('/api.php?route=chat','/api-https.php?route=chat'))
                    self.assertIn('/api-https.php?route=chat',after)
                    self.assertIn('mc.chrdk.space',after)
        finally: sys.path.pop(0)

    def test_redesigned_frontend_is_complete_and_never_contains_api_or_secrets(self):
        import sys
        sys.path.insert(0,str(ROOT/'web/tools'))
        try:
            from build_site_redesign import build
            with tempfile.TemporaryDirectory() as temp:
                a,b=Path(temp)/'first.zip',Path(temp)/'second.zip'
                build(a); build(b)
                self.assertEqual(a.read_bytes(),b.read_bytes())
                with zipfile.ZipFile(a) as z:
                    self.assertIsNone(z.testzip())
                    self.assertEqual(set(z.namelist()),{'index.html','app.js','style.css','hero.png'})
                    self.assertIn(b'/api-https.php?route=chat',z.read('app.js'))
                    self.assertIn(b'/api-https.php?route=forum&',z.read('app.js'))
                    self.assertIn(b'/api-https.php?route=news',z.read('app.js'))
                    self.assertIn(b'class="site-shell"',z.read('index.html'))
                    self.assertIn(b'class="chat-panel"',z.read('index.html'))
                    self.assertEqual(z.read('hero.png'),(ROOT/'web/src/main/resources/site/hero.png').read_bytes())
        finally: sys.path.pop(0)

class FakeUpstream(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.0'
    def do_GET(self):
        self.server.seen.append((self.path,dict(self.headers)))
        if self.server.mode == 'redirect':
            self.send_response(302); self.send_header('Location','http://example.org/'); self.end_headers(); return
        body=b'not-json' if self.server.mode == 'bad' else json.dumps({'path':self.path}).encode()
        self.send_response(200); self.send_header('Content-Type','application/json; charset=utf-8'); self.end_headers(); self.wfile.write(body)
    def log_message(self,*args): pass

class BridgeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        php=shutil.which('php')
        if not php:
            if os.getenv('REQUIRE_PHP') == '1': raise RuntimeError('PHP required')
            raise unittest.SkipTest('PHP unavailable')
        if subprocess.run([php,'-r',"exit(function_exists('curl_init') ? 0 : 1);"],check=False).returncode:
            if os.getenv('REQUIRE_PHP') == '1': raise RuntimeError('PHP curl required')
            raise unittest.SkipTest('PHP curl unavailable')
        cls.temp=tempfile.TemporaryDirectory()
        cls.backend=ThreadingHTTPServer(('127.0.0.1',0),FakeUpstream)
        cls.backend.mode='ok'; cls.backend.seen=[]
        cls.thread=threading.Thread(target=cls.backend.serve_forever,daemon=True); cls.thread.start()
        code=(ROOT/'web/reg-hosting/api.php').read_text()
        original="const UPSTREAM = 'http://chrdk.ru-mc.ru:18566';"
        assert code.count(original)==1
        code=code.replace(original,f"const UPSTREAM = 'http://127.0.0.1:{cls.backend.server_port}';")
        (Path(cls.temp.name)/'api.php').write_text(code)
        with socket.socket() as sock:
            sock.bind(('127.0.0.1',0)); port=sock.getsockname()[1]
        cls.base=f'http://127.0.0.1:{port}/api.php'
        cls.proc=subprocess.Popen([php,'-S',f'127.0.0.1:{port}','-t',cls.temp.name],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        for _ in range(100):
            if cls.proc.poll() is not None: raise RuntimeError('PHP failed to start')
            try:
                with socket.create_connection(('127.0.0.1',port),timeout=.1): break
            except OSError: time.sleep(.05)
        else: raise RuntimeError('PHP server did not start')
    @classmethod
    def tearDownClass(cls):
        cls.proc.terminate(); cls.proc.wait(timeout=5); cls.backend.shutdown(); cls.backend.server_close(); cls.thread.join(timeout=5); cls.temp.cleanup()
    def setUp(self): self.backend.mode='ok'; self.backend.seen.clear()
    def request(self,query,method='GET',headers=None):
        req=urllib.request.Request(self.base+'?'+query,method=method,headers=headers or {})
        try: response=urllib.request.urlopen(req,timeout=8)
        except urllib.error.HTTPError as error: response=error
        with response: return response.status, response.read(), dict(response.headers)
    def test_only_fixed_public_get_routes_and_no_forwarded_credentials(self):
        status,body,_=self.request('route=forum&page=2&q=test',headers={'Cookie':'private=secret','Authorization':'Bearer secret','X-Forwarded-For':'1.2.3.4'})
        self.assertEqual(status,200); self.assertEqual(json.loads(body)['path'],'/api/forum?page=2&q=test')
        headers={k.lower():v for k,v in self.backend.seen[-1][1].items()}
        self.assertNotIn('cookie',headers); self.assertNotIn('authorization',headers); self.assertNotIn('x-forwarded-for',headers)
        self.assertEqual(self.request('route=news')[0],200); self.assertEqual(self.backend.seen[-1][0],'/api/news')
    def test_bad_or_duplicate_arguments_and_non_get_never_reach_upstream(self):
        for query in ('route=news&route=forum','route=forum&url=http%3A%2F%2Fevil', 'route=news&q=x',
                      'route=forum&q=%zz','route=forum&q=%00','route=forum&q=%ff', 'route=forum&page=1&page=2',
                      'route=other', 'route=forum&x=a'):
            self.assertEqual(self.request(query)[0],400,query)
        status,_,headers=self.request('route=news',method='POST')
        self.assertEqual(status,405); self.assertEqual(headers.get('Allow'),'GET')
        self.assertEqual(self.backend.seen,[])
    def test_upstream_redirect_and_invalid_json_fail_closed(self):
        for mode in ('bad','redirect'):
            self.backend.mode=mode
            status,body,_=self.request('route=news')
            self.assertEqual(status,503); self.assertNotIn(b'not-json',body)
        self.assertEqual(len(self.backend.seen),2)

if __name__ == '__main__': unittest.main()
