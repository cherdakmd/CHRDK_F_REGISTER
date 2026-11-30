import importlib.util
import json
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location('preview', Path(__file__).resolve().parents[2] / 'tools' / 'preview.py')
preview = importlib.util.module_from_spec(spec)
spec.loader.exec_module(preview)

class Response:
    def __init__(self, value): self.body = json.dumps(value).encode()
    def __enter__(self): return self
    def __exit__(self, *_): pass
    def read(self, limit): return self.body[:limit]

class PreviewFeedTests(unittest.TestCase):
    def setUp(self):
        preview.latest=b'{"releases":[],"status":"loading"}'
        preview.forum_data=b'{"available":false,"topics":[]}'
        preview.interactive_topics=None

    def test_demo_forum_is_explicitly_labelled_and_opt_in(self):
        self.assertFalse(json.loads(preview.forum_data)['available'])
        demo=json.loads(preview.demo_forum())
        self.assertTrue(demo['demo'])
        self.assertEqual(demo['totalTopics'],len(demo['topics']))
        self.assertTrue(all('Демонстрационная тема' in item['title'] for item in demo['topics']))
        self.assertGreater(len(demo['topics']),10)

    def test_demo_page_search_sort_and_bounds(self):
        first=json.loads(preview.demo_forum_page('page=1&sort=recent&category=&q='))
        self.assertEqual(first['totalTopics'],13)
        self.assertEqual(len(first['topics']),10)
        self.assertEqual(first['pages'],2)
        self.assertTrue(first['topics'][0]['pinned'])
        second=json.loads(preview.demo_forum_page('page=2&sort=recent&category=&q='))
        self.assertEqual(len(second['topics']),3)
        found=json.loads(preview.demo_forum_page('page=1&q=%D0%BE%D1%82%D0%B2%D0%B5%D1%82'))
        self.assertEqual(found['totalMatches'],1)
        self.assertIn('2',found['topics'][0]['title'])
        for query in ('page=0','page=201','page=1&page=2','q=%zz','category=BOGUS'):
            with self.assertRaises(ValueError): preview.demo_forum_page(query)

    def test_interactive_forum_create_reply_edit_like_delete_and_reset(self):
        with self.assertRaises(ValueError): preview.demo_mutate({'action':'create','actor':'Alice','title':'T','body':'B','category':'IDEAS'})
        preview.enable_interactive_forum()
        preview.demo_mutate({'action':'create','actor':'Alice','title':'Тема','body':'<img>','category':'IDEAS'})
        page=json.loads(preview.demo_forum_page('page=1&q=%D0%A2%D0%B5%D0%BC%D0%B0'))
        self.assertTrue(page['interactiveDemo'])
        topic=next(t for t in page['topics'] if t['title']=='Тема')
        ident=topic['id']; self.assertEqual(topic['body'],'<img>')
        preview.demo_mutate({'action':'reply','actor':'Bob','id':ident,'body':'Ответ'})
        preview.demo_mutate({'action':'like','actor':'Bob','id':ident})
        with self.assertRaises(ValueError): preview.demo_mutate({'action':'edit','actor':'Bob','id':ident,'title':'wrong','body':'wrong'})
        with self.assertRaises(ValueError): preview.demo_mutate({'action':'delete','actor':'Bob','id':ident})
        with self.assertRaises(ValueError): preview.demo_mutate({'action':'edit','actor':'Alice','id':ident,'title':'oops','body':''})
        page=json.loads(preview.demo_forum_page('q=%D0%A2%D0%B5%D0%BC%D0%B0'))
        topic=next(t for t in page['topics'] if t['id']==ident)
        self.assertEqual(topic['title'],'Тема'); self.assertEqual(topic['likes'],1); self.assertEqual(topic['replies'][0]['author'],'Bob')
        preview.demo_mutate({'action':'edit','actor':'Alice','id':ident,'title':'Новая','body':'Текст'})
        preview.demo_mutate({'action':'delete','actor':'Alice','id':ident})
        self.assertEqual(json.loads(preview.demo_forum_page('q=%D0%9D%D0%BE%D0%B2%D0%B0%D1%8F'))['totalMatches'],0)
        preview.enable_interactive_forum()  # No persistence, unlike real community data.
        self.assertEqual(json.loads(preview.demo_forum_page('page=1'))['totalTopics'],13)

    def test_demo_http_is_opt_in_origin_checked_and_never_accepts_unknown_data(self):
        import http.server, threading, urllib.error, urllib.request
        server=http.server.ThreadingHTTPServer(('127.0.0.1',0),preview.Handler)
        thread=threading.Thread(target=server.serve_forever,daemon=True); thread.start()
        url=f'http://127.0.0.1:{server.server_port}'
        payload=json.dumps({'action':'create','actor':'Alice','title':'T','body':'B','category':'IDEAS'}).encode()
        def send(origin, body=payload):
            req=urllib.request.Request(url+'/api/forum-demo',data=body,headers={'Origin':origin,'Content-Type':'application/json'})
            try:
                with urllib.request.urlopen(req,timeout=3) as result: return result.status
            except urllib.error.HTTPError as error: return error.code
        try:
            self.assertEqual(send(url),405)
            preview.enable_interactive_forum()
            self.assertEqual(send('https://evil.invalid'),403)
            self.assertEqual(send(url,b'{"actor":"Alice","password":"secret"}'),400)
            self.assertEqual(send(url),200)
            self.assertEqual(json.loads(preview.demo_forum_page('q=T'))['totalMatches'],1)
        finally: server.shutdown(); server.server_close(); thread.join(timeout=3)

    def test_failure_and_recovery_keep_last_complete_snapshot(self):
        class Offline:
            def open(self, request, timeout): raise OSError('offline')
        class Online:
            def open(self, request, timeout):
                return Response([{'tag_name':'v1','draft':False,'prerelease':False}])
        preview.refresh_once(Offline())
        self.assertEqual(json.loads(preview.latest)['status'],'unavailable')
        preview.refresh_once(Online())
        ready=json.loads(preview.latest)
        self.assertEqual(ready['status'],'ready')
        preview.refresh_once(Offline())
        stale=json.loads(preview.latest)
        self.assertEqual(stale['status'],'stale')
        self.assertEqual(stale['releases'],ready['releases'])
        preview.refresh_once(Online())
        self.assertEqual(json.loads(preview.latest)['status'],'ready')

    def test_searches_further_pages_and_filters_prereleases(self):
        class Opener:
            calls=0
            def open(self, request, timeout):
                self.calls += 1
                if self.calls == 1:
                    return Response([{'tag_name': f'rc{i}', 'draft': False, 'prerelease': True} for i in range(10)])
                return Response([{'tag_name':'stable', 'name':'Стабильный', 'draft':False, 'prerelease':False, 'html_url':'https://evil.invalid'}])
        opener=Opener(); result=json.loads(preview.read_releases(opener))
        self.assertEqual(opener.calls,2)
        self.assertEqual(result['releases'][0]['url'],preview.PREFIX+'stable')
        self.assertFalse(result['releases'][0]['prerelease'])
        self.assertNotIn('evil.invalid',json.dumps(result))
    def test_rejects_invalid_response(self):
        class Opener:
            def open(self, request, timeout): return Response({'error':'bad'})
        with self.assertRaises(ValueError): preview.read_releases(Opener())

if __name__ == '__main__': unittest.main()
