#!/usr/bin/env python3
"""Cold burst with PHP workers, real route and cache; mocked bindings and texture origin."""
import concurrent.futures
import contextlib
import http.client
import os
from pathlib import Path
import signal
import socket
import subprocess
import sys
import tempfile
import time
import urllib.parse

fixture = Path(__file__).resolve().with_name('skin-load-fixture.php')
with tempfile.TemporaryDirectory(prefix='chrdk-skin-load-') as tmp:
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        port = sock.getsockname()[1]
    env = dict(os.environ, NAMELESS_TEST_ROOT=os.path.abspath(sys.argv[1]), CHRDK_FIXTURE_DIR=tmp, PHP_CLI_SERVER_WORKERS='4')
    server = subprocess.Popen(['php', '-S', f'127.0.0.1:{port}', str(fixture)], env=env,
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)
    try:
        for _ in range(100):
            try:
                with socket.create_connection(('127.0.0.1', port), .1): break
            except OSError:
                if server.poll() is not None: raise RuntimeError('fixture server exited')
                time.sleep(.05)
        else: raise RuntimeError('fixture server not ready')
        def request(i, method='GET'):
            params = {'u':'00112233445566778899aabbccddeeff', 'v':f'{i:064x}', 'type':'face', 's':'64'}
            conn=http.client.HTTPConnection('127.0.0.1',port,timeout=5)
            conn.request(method,'/chrdk-skin?'+urllib.parse.urlencode(params))
            response=conn.getresponse(); status=response.status; response.read(); conn.close()
            return i,status
        with concurrent.futures.ThreadPoolExecutor(max_workers=20) as pool:
            results=list(pool.map(request, range(1,21)))
        success=[i for i,status in results if status==200]
        fallbacks=[i for i,status in results if status==302]
        assert success and len(success)+len(fallbacks)==20, results
        events=(Path(tmp)/'loader-events.log').read_text().splitlines()
        active=maximum=0
        for event in events:
            active += 1 if event=='start' else -1
            maximum=max(maximum,active)
            assert 0 <= active <= 1, events
        assert maximum==1 and active==0, events
        before=len(events)
        with concurrent.futures.ThreadPoolExecutor(max_workers=20) as pool:
            warmed=list(pool.map(request, [success[0]] * 20))
        assert all(status==200 for _,status in warmed), warmed
        assert len((Path(tmp)/'loader-events.log').read_text().splitlines()) == before
        print(f'Cold concurrent fixture: {len(success)} skins and {len(fallbacks)} fallbacks; warmed 20/20; max simultaneous origin fetches {maximum}')
        print(f'::notice title=Concurrent skin fixture::cold={len(success)} fallback={len(fallbacks)}, warm=20/20, origin-concurrency={maximum}; simulated origin, not production')
    finally:
        with contextlib.suppress(ProcessLookupError): os.killpg(server.pid, signal.SIGTERM)
        with contextlib.suppress(subprocess.TimeoutExpired): server.wait(timeout=5)
        if server.poll() is None:
            with contextlib.suppress(ProcessLookupError): os.killpg(server.pid, signal.SIGKILL)
            server.wait()
