#!/usr/bin/env python3
"""Read-only site preview, not the Java addon and never suitable for production."""
import http.server
import json
import re
import socketserver
import threading
import time
import urllib.request
from urllib.parse import parse_qsl
from pathlib import Path

SITE = Path(__file__).resolve().parents[1] / 'src/main/resources/site'
URL = 'https://api.github.com/repos/cherdakmd/CHRDK_F_REGISTER/releases?per_page=10&page='
PREFIX = 'https://github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/'
FILES = {'/': ('index.html', 'text/html; charset=utf-8'), '/index.html': ('index.html', 'text/html; charset=utf-8'), '/style.css': ('style.css', 'text/css; charset=utf-8'), '/app.js': ('app.js', 'text/javascript; charset=utf-8'), '/hero.png': ('hero.png', 'image/png')}
latest = b'{"releases":[],"status":"loading"}'
forum_data = b'{"available":false,"topics":[]}'

def demo_forum():
    # Explicitly opt-in, local preview only. Never loaded by the Java plugin.
    categories=('DISCUSSION','QUESTIONS','IDEAS','BUILDS','COMPLAINTS')
    topics=[]
    for index in range(1, 14):
        topics.append({'title':f'Демонстрационная тема {index}', 'body':'Пример для просмотра интерфейса. Это не настоящая публикация.',
                       'author':'Demo', 'category':categories[(index-1)%len(categories)], 'pinned':index == 1,
                       'createdAt':f'2026-01-{index:02d}T12:00:00Z',
                       'replies':[{'author':'Demo','body':'Пример ответа, не настоящее сообщение.'}] if index == 2 else []})
    return json.dumps({'available':True,'demo':True,'totalTopics':len(topics),'topics':topics},ensure_ascii=False).encode()

def demo_forum_page(raw_query):
    if len(raw_query)>1200 or re.search(r'%(?![0-9A-Fa-f]{2})',raw_query): raise ValueError('bad query')
    pairs=parse_qsl(raw_query,keep_blank_values=True,strict_parsing=True,encoding='utf-8',errors='strict')
    values={}
    for key,value in pairs:
        if key not in ('q','category','sort','page') or key in values: raise ValueError('bad parameter')
        values[key]=value
    search=values.get('q','')
    if len(search.encode('utf-16-le'))//2 > 120 or any(ord(c)<32 or 0x7f<=ord(c)<=0x9f for c in search): raise ValueError('bad search')
    category=values.get('category',''); sort=values.get('sort','recent'); page=values.get('page','1')
    if category not in ('','DISCUSSION','QUESTIONS','IDEAS','BUILDS','COMPLAINTS') or sort not in ('recent','oldest','replies') or not re.fullmatch(r'[1-9][0-9]{0,2}',page) or int(page)>200: raise ValueError('bad query')
    topics=json.loads(demo_forum())['topics']; needle=search.strip().lower()
    def matches(topic):
        texts=[topic['title'],topic['body'],topic['author']]
        for reply in topic['replies']: texts.extend((reply['author'],reply['body']))
        return (not category or topic['category']==category) and (not needle or any(needle in text.lower() for text in texts))
    matches=[topic for topic in topics if matches(topic)]
    matches.reverse()
    matches.sort(key=lambda topic:topic['createdAt'],reverse=sort!='oldest')
    if sort=='replies': matches.sort(key=lambda topic:len(topic['replies']),reverse=True)
    matches.sort(key=lambda topic:topic['pinned'],reverse=True)
    pages=max(1,(len(matches)+9)//10); page=min(int(page),pages)
    return json.dumps({'available':True,'demo':True,'topics':matches[(page-1)*10:page*10],
                       'totalTopics':len(topics),'totalMatches':len(matches),'page':page,'pages':pages,'pageSize':10},ensure_ascii=False).encode()

def read_releases(opener):
    result=[]
    for page in range(1, 6):
        request = urllib.request.Request(URL + str(page), headers={'User-Agent':'CHRDK-Web-Preview', 'Accept':'application/vnd.github+json'})
        with opener.open(request, timeout=5) as response:
            body = response.read(1048577)
        if len(body) > 1048576: raise ValueError('too large')
        entries = json.loads(body)
        if not isinstance(entries, list): raise ValueError('unexpected release response')
        for item in entries:
            if not isinstance(item,dict) or item.get('draft') is not False or item.get('prerelease') is not False: continue
            tag=item.get('tag_name')
            if not isinstance(tag,str) or not re.fullmatch(r'[A-Za-z0-9._-]{1,100}',tag):continue
            name=item.get('name')
            title=(name if isinstance(name,str) and name.strip() else tag)[:150]
            date=item.get('published_at'); date=date if isinstance(date,str) and len(date)<=40 else ''
            result.append({'title':title,'url':PREFIX+tag,'publishedAt':date,'prerelease':False})
            if len(result)==3: break
        if len(result)==3 or len(entries)<10: break
    return json.dumps({'releases':result,'status':'ready'},ensure_ascii=False).encode()

def refresh_once(opener):
    global latest
    try: latest = read_releases(opener)
    except Exception:
        previous=json.loads(latest)
        state='stale' if previous.get('status') in ('ready','stale') else 'unavailable'
        latest=json.dumps({'releases':previous['releases'],'status':state},ensure_ascii=False).encode()

def refresh():
    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, req, fp, code, msg, headers, newurl): return None
    opener=urllib.request.build_opener(NoRedirect)
    while True:
        refresh_once(opener)
        time.sleep(600)

class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        path=self.path.split('?',1)[0]
        if path == '/api/news': body,mime=latest,'application/json; charset=utf-8'
        elif path == '/api/forum':
            try:
                body=demo_forum_page(self.path.split('?',1)[1]) if json.loads(forum_data).get('demo') and '?' in self.path else forum_data
            except (ValueError,UnicodeError): self.send_error(400); return
            mime='application/json; charset=utf-8'
        elif path in FILES:
            name,mime=FILES[path]; body=(SITE/name).read_bytes()
        else: self.send_error(404);return
        self.send_response(200)
        self.send_header('Content-Type',mime)
        self.send_header('Content-Length',str(len(body)))
        self.send_header('X-Content-Type-Options','nosniff')
        self.send_header('Content-Security-Policy',"default-src 'self'; img-src 'self'; style-src 'self'; script-src 'self'; object-src 'none'; base-uri 'none'")
        self.send_header('Cache-Control','no-store')
        self.end_headers();self.wfile.write(body)
    def do_POST(self): self.send_error(405)
    def log_message(self, format, *args):
        pass  # Search terms can be sensitive; do not log request targets in the preview.

if __name__ == '__main__':
    import argparse
    p=argparse.ArgumentParser();p.add_argument('--host',default='127.0.0.1');p.add_argument('--port',default=4173,type=int)
    p.add_argument('--demo-forum',action='store_true',help='show clearly labelled fictional forum topics in preview only');a=p.parse_args()
    if a.demo_forum: forum_data=demo_forum()
    threading.Thread(target=refresh,daemon=True).start()
    print('Read-only prototype; no login/forum/feedback. Never expose on a real host.',flush=True)
    if a.demo_forum: print('Forum topics are fictional preview examples.',flush=True)
    with http.server.ThreadingHTTPServer((a.host,a.port),Handler) as server: server.serve_forever()
