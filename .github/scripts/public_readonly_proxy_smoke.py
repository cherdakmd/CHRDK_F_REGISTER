"""Synthetic public read-only proxy check on a disposable Purpur server only."""
import http.client
import ipaddress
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


def non_loopback_ipv4():
    # connect() on a datagram socket selects a local interface without sending packets.
    with socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as probe:
        probe.connect(('192.0.2.1',9))
        address=probe.getsockname()[0]
    ip=ipaddress.ip_address(address)
    if ip.version!=4 or ip.is_loopback or ip.is_unspecified or ip.is_link_local:
        raise RuntimeError('Non-loopback interface required for public proxy test')
    return address


def exercise(port,server_cert,client_cert,client_key):
    php=shutil.which('php')
    if not php: raise RuntimeError('PHP/cURL required')
    address=non_loopback_ipv4()
    source=(ROOT/'web/reg-hosting/api-https.php').read_text(encoding='utf-8')
    def once(text,old,new):
        if text.count(old)!=1: raise RuntimeError('Unexpected public proxy fixture')
        return text.replace(old,new,1)
    source=once(source,'const PUBLIC_BRIDGE_MTLS = false;','const PUBLIC_BRIDGE_MTLS = true;')
    source=once(source,"const UPSTREAM = 'https://web-api.chrdk.space:18566';",f"const UPSTREAM = 'https://{HOST}:{port}';")
    source=once(source,'    CURLOPT_HTTPGET => true,',
                f"    CURLOPT_RESOLVE => ['{HOST}:{port}:{address}'],\n    CURLOPT_NOPROXY => '*',\n    CURLOPT_HTTPGET => true,")
    with tempfile.TemporaryDirectory(prefix='public-readonly-proxy-') as temp:
        front=Path(temp); (front/'public.php').write_text(source,encoding='utf-8')
        with socket.socket() as sock: sock.bind(('127.0.0.1',0)); php_port=sock.getsockname()[1]
        env=dict(os.environ,CHRDK_WEB_PROXY_CERT=str(client_cert),CHRDK_WEB_PROXY_KEY=str(client_key),
                 CHRDK_WEB_SERVER_CA=str(server_cert),NO_PROXY='*',no_proxy='*')
        process=subprocess.Popen([php,'-S',f'127.0.0.1:{php_port}','-t',str(front)],env=env,
                                 stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        try:
            for _ in range(100):
                if process.poll() is not None: raise RuntimeError('PHP failed to start')
                try:
                    with socket.create_connection(('127.0.0.1',php_port),timeout=.1): break
                except OSError: time.sleep(.05)
            else: raise RuntimeError('PHP did not start')
            def public_get(route):
                conn=http.client.HTTPConnection('127.0.0.1',php_port,timeout=10)
                try:
                    conn.request('GET',f'/public.php?route={route}',headers={'Cookie':'not-forwarded=secret','X-Chrdk-Client-IP':'203.0.113.99'})
                    response=conn.getresponse(); return response.status,json.loads(response.read())
                finally: conn.close()
            status,forum=public_get('forum&page=1')
            if status!=200 or 'Proxy synthetic topic' not in json.dumps(forum): raise RuntimeError(f'Public forum read failed: {status}')
            status,news=public_get('news')
            if status!=200 or news.get('status')!='disabled': raise RuntimeError(f'Public news read failed: {status}')
            if public_get('chat')[0]!=503: raise RuntimeError('Unconnected chat must remain unavailable')

            context=ssl.create_default_context(cafile=str(server_cert)); context.load_cert_chain(str(client_cert),str(client_key))
            def raw(ctx,request):
                with socket.create_connection((address,port),timeout=5) as sock:
                    with ctx.wrap_socket(sock,server_hostname=HOST) as tls:
                        tls.sendall(request); return tls.recv(1024)
            headers=b'Host: site.example.test\r\nX-Chrdk-Client-IP: 127.0.0.1\r\n\r\n'
            if not raw(context,b'GET / HTTP/1.1\r\n'+headers).startswith(b'HTTP/1.1 404'):
                raise RuntimeError('Public proxy unexpectedly served a website')
            if not raw(context,b'POST /api/auth/login HTTP/1.1\r\n'+headers).startswith(b'HTTP/1.1 405'):
                raise RuntimeError('Public proxy unexpectedly enabled login')
            if not raw(context,b'GET /api/news HTTP/1.1\r\nHost: site.example.test\r\n\r\n').startswith(b'HTTP/1.1 403'):
                raise RuntimeError('Proxy accepted a request without the authenticated visitor address')
            try:
                with socket.create_connection((address,port),timeout=5) as sock:
                    with context.wrap_socket(sock,server_hostname='wrong.example.test'):
                        raise RuntimeError('Incorrect server hostname was accepted')
            except ssl.SSLCertVerificationError:
                pass
            other_cert=front/'foreign.pem'; other_key=front/'foreign.key'
            subprocess.run(['openssl','req','-x509','-newkey','rsa:2048','-nodes',
                            '-keyout',str(other_key),'-out',str(other_cert),'-days','1',
                            '-subj','/CN=Foreign Synthetic Proxy','-addext','extendedKeyUsage=clientAuth'],
                           check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
            foreign=ssl.create_default_context(cafile=str(server_cert)); foreign.load_cert_chain(str(other_cert),str(other_key))
            try:
                result=raw(foreign,b'GET /api/news HTTP/1.1\r\n'+headers)
                if result.startswith(b'HTTP/'): raise RuntimeError('Foreign client certificate was accepted')
            except (ssl.SSLError,ConnectionError,OSError): pass
            refused=False
            try:
                no_client=ssl.create_default_context(cafile=str(server_cert))
                refused=not raw(no_client,b'GET /api/news HTTP/1.1\r\n'+headers).startswith(b'HTTP/')
            except (ssl.SSLError,ConnectionError,OSError): refused=True
            if not refused: raise RuntimeError('Connection without the pinned proxy certificate was accepted')
            refused=False
            try:
                with socket.create_connection((address,port),timeout=5) as raw_socket:
                    raw_socket.sendall(b'GET /api/news HTTP/1.1\r\n'+headers)
                    refused=not raw_socket.recv(256).startswith(b'HTTP/')
            except (ConnectionError,OSError): refused=True
            if not refused: raise RuntimeError('Plain HTTP unexpectedly worked')
        finally:
            process.terminate()
            try: process.wait(timeout=5)
            except subprocess.TimeoutExpired: process.kill(); process.wait(timeout=5)
