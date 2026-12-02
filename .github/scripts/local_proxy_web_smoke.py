"""PHP/mTLS smoke for disposable Purpur only. Never access production or real accounts."""
import http.client
import json
import os
from pathlib import Path
import shutil
import socket
import ssl
import subprocess
import tempfile
import time

ROOT=Path(__file__).resolve().parents[2]
HOST='site.example.test'
ORIGIN='https://chrdk.space'


def prepare_proxy(web, work):
    cert, key = work/'proxy.pem', work/'proxy.key'
    openssl=shutil.which('openssl')
    if not openssl: raise RuntimeError('OpenSSL is required for the disposable test')
    subprocess.run([openssl,'req','-x509','-newkey','rsa:2048','-nodes','-keyout',str(key),'-out',str(cert),
                    '-days','1','-subj','/CN=Disposable Proxy','-addext','extendedKeyUsage=clientAuth'],
                   check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    os.chmod(key,0o600)
    shutil.copyfile(cert,web/'web-proxy-client.pem'); os.chmod(web/'web-proxy-client.pem',0o600)
    return cert,key


def exercise(port, server_cert, client_cert, client_key):
    """Starts a disposable local PHP endpoint with synthetic front TLS. No real data."""
    php=shutil.which('php')
    if not php: raise RuntimeError('PHP/cURL is required for the disposable test')
    source=(ROOT/'web/reg-hosting/api-private.php').read_text(encoding='utf-8')
    def once(text, old, new):
        if text.count(old)!=1: raise ValueError('Unexpected proxy fixture source')
        return text.replace(old,new,1)
    source=once(source,'const PRIVATE_BRIDGE_ENABLED = false;','const PRIVATE_BRIDGE_ENABLED = true;')
    source=once(source,'declare(strict_types=1);',"declare(strict_types=1);\n$_SERVER['HTTPS']='on'; // isolated test only")
    source=once(source,"const UPSTREAM = 'https://web-api.chrdk.space:18566';",f"const UPSTREAM = 'https://{HOST}:{port}';")
    source=once(source,'    CURLOPT_POST => true,',
        f"    CURLOPT_CAINFO => '{server_cert}',\n    CURLOPT_RESOLVE => ['{HOST}:{port}:127.0.0.1'],\n    CURLOPT_NOPROXY => '*',\n    CURLOPT_POST => true,")
    public=(ROOT/'web/reg-hosting/api-https.php').read_text(encoding='utf-8')
    public=once(public,'const PUBLIC_BRIDGE_MTLS = false;','const PUBLIC_BRIDGE_MTLS = true;')
    public=once(public,"const UPSTREAM = 'https://web-api.chrdk.space:18566';",f"const UPSTREAM = 'https://{HOST}:{port}';")
    public=once(public,'    CURLOPT_HTTPGET => true,',
        f"    CURLOPT_RESOLVE => ['{HOST}:{port}:127.0.0.1'],\n    CURLOPT_NOPROXY => '*',\n    CURLOPT_HTTPGET => true,")
    with tempfile.TemporaryDirectory(prefix='local-proxy-front-') as temp:
        front=Path(temp); (front/'private.php').write_text(source,encoding='utf-8')
        (front/'public.php').write_text(public,encoding='utf-8')
        with socket.socket() as sock: sock.bind(('127.0.0.1',0)); php_port=sock.getsockname()[1]
        env=dict(os.environ,CHRDK_WEB_PROXY_CERT=str(client_cert),CHRDK_WEB_PROXY_KEY=str(client_key),
                 CHRDK_WEB_SERVER_CA=str(server_cert),NO_PROXY='*',no_proxy='*')
        proc=subprocess.Popen([php,'-S',f'127.0.0.1:{php_port}','-t',str(front)],env=env,
                              stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        try:
            for _ in range(100):
                if proc.poll() is not None: raise RuntimeError('Disposable PHP server exited')
                try:
                    with socket.create_connection(('127.0.0.1',php_port),timeout=.1): break
                except OSError: time.sleep(.05)
            else: raise RuntimeError('Disposable PHP server did not start')
            def post(route, data, cookie=None, csrf=None):
                payload=json.dumps(data,separators=(',',':')).encode()
                headers={'Host':'chrdk.space','Origin':ORIGIN,'Content-Type':'application/json',
                         'X-Chrdk-Client-IP':'203.0.113.99'}  # spoofed input is ignored
                if cookie: headers['Cookie']=cookie
                if csrf: headers['X-CSRF-Token']=csrf
                conn=http.client.HTTPConnection('127.0.0.1',php_port,timeout=10)
                try:
                    conn.request('POST',f'/private.php?route={route}',payload,headers)
                    result=conn.getresponse(); body=result.read()
                    return result.status,dict(result.getheaders()),json.loads(body)
                finally: conn.close()
            status,headers,data=post('login',{'name':'Alice','password':'synthetic-secret','totp':'','remember':False})
            if status!=200 or not data.get('csrf') or 'Set-Cookie' not in headers: raise RuntimeError(f'Proxy login failed: {status}')
            cookie=headers['Set-Cookie'].split(';',1)[0]; csrf=data['csrf']
            status,_,_=post('forum',{'action':'create','category':'IDEAS','title':'Proxy synthetic topic','body':'Synthetic'},cookie,csrf)
            if status!=200: raise RuntimeError(f'Proxy topic failed: {status}')
            conn=http.client.HTTPConnection('127.0.0.1',php_port,timeout=10)
            try:
                conn.request('GET','/public.php?route=forum&page=1',headers={'Cookie':'not-forwarded=secret','X-Chrdk-Client-IP':'203.0.113.99'})
                response=conn.getresponse(); public_data=json.loads(response.read())
                if response.status!=200 or 'Proxy synthetic topic' not in json.dumps(public_data):
                    raise RuntimeError(f'Proxy public forum read failed: {response.status}')
            finally: conn.close()
            status,_,_=post('feedback',{'action':'create','body':'Proxy synthetic private appeal'},cookie,csrf)
            if status!=200: raise RuntimeError(f'Proxy appeal failed: {status}')
            status,_,data=post('feedback',{'action':'list'},cookie,csrf)
            if status!=200 or 'Proxy synthetic private appeal' not in json.dumps(data): raise RuntimeError('Proxy appeal not visible to its owner')
            if post('logout',{},cookie,csrf)[0]!=200 or post('feedback',{'action':'list'},cookie,csrf)[0]!=403:
                raise RuntimeError('Proxy session logout did not revoke access')
            # A direct TLS client without the pinned certificate cannot issue requests.
            context=ssl.create_default_context(cafile=str(server_cert))
            refused=False
            try:
                with socket.create_connection(('127.0.0.1',port),timeout=5) as raw:
                    with context.wrap_socket(raw,server_hostname=HOST) as tls:
                        tls.sendall(b'GET / HTTP/1.1\r\nHost: site.example.test\r\n\r\n')
                        refused=not tls.recv(64).startswith(b'HTTP/1.1 200')
            except (ssl.SSLError,ConnectionError,OSError): refused=True
            if not refused: raise RuntimeError('Uncertified direct client was accepted')
        finally:
            proc.terminate()
            try: proc.wait(timeout=5)
            except subprocess.TimeoutExpired: proc.kill(); proc.wait(timeout=5)
