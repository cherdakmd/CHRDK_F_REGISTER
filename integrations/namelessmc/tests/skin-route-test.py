#!/usr/bin/env python3
"""Exercise actual route HTTP semantics using isolated PHP stubs, no production server."""
import contextlib
import http.client
import os
from pathlib import Path
import socket
import subprocess
import sys
import time
import urllib.parse

root = Path(__file__).resolve().parent
with socket.socket() as sock:
    sock.bind(('127.0.0.1', 0))
    port = sock.getsockname()[1]
env = dict(os.environ, NAMELESS_TEST_ROOT=os.path.abspath(sys.argv[1]))
server = subprocess.Popen(['php', '-S', f'127.0.0.1:{port}', str(root / 'skin-route-fixture.php')],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, env=env)
try:
    for _ in range(100):
        try:
            with socket.create_connection(('127.0.0.1', port), .1): break
        except OSError:
            if server.poll() is not None: raise RuntimeError('PHP fixture server exited')
            time.sleep(.05)
    else: raise RuntimeError('PHP fixture server did not start')
    def request(method='GET', **params):
        defaults = {'u': '00112233445566778899aabbccddeeff', 'v': 'a' * 64, 'type': 'face', 's': '128'}
        defaults.update(params)
        conn = http.client.HTTPConnection('127.0.0.1', port, timeout=5)
        conn.request(method, '/chrdk-skin?' + urllib.parse.urlencode(defaults))
        res = conn.getresponse(); body = res.read(); headers = dict(res.getheaders()); status = res.status; conn.close()
        return status, headers, body
    status, headers, body = request()
    assert (status, body) == (200, b'mock-face-png') and headers['Content-Type'] == 'image/png' and headers['Cache-Control'] == 'no-store'
    status, headers, body = request('HEAD')
    assert status == 200 and body == b'' and headers['Content-Length'] == str(len(b'mock-face-png'))
    assert request('HEAD', fixture='head-miss')[0] == 302
    assert request('HEAD', type='skin', fixture='head-miss')[0] == 404
    assert request(type='skin')[2] == b'mock-skin-png'
    for params in ({'fixture':'failed'}, {'fixture':'unlinked'}, {'v':'b'*64}):
        status, headers, body = request(**params)
        assert status == 302 and headers['Location'] == 'https://old.example/00112233445566778899aabbccddeeff/128.png' and headers['Cache-Control'] == 'no-store'
    assert request(type='skin', fixture='failed')[0] == 404
    assert request(fixture='busy')[0] == 302
    status, headers, body = request(fixture='busy', retry='1')
    assert status == 503 and headers['Retry-After'] == '1' and headers['Cache-Control'] == 'no-store'
    assert request(fixture='failed', retry='1')[0] == 302
    assert request(type='skin', fixture='busy', retry='1')[0] == 503
    assert request(u='-'*80+'00112233445566778899aabbccddeeff')[0] == 404
    assert request(v='../evil')[0] == 404 and request('POST')[0] == 404
    print('Skin image handler GET, HEAD, fallback and binding rejection passed (stub fixture)')
finally:
    server.terminate()
    with contextlib.suppress(subprocess.TimeoutExpired): server.wait(timeout=5)
    if server.poll() is None:
        server.kill(); server.wait()
