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
