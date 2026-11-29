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
