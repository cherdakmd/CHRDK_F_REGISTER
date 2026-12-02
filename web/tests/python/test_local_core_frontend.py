"""Ensure the checked-in loopback UI remains derived from the isolated legacy fixture."""
import importlib.util
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[3]
spec = importlib.util.spec_from_file_location('local_ui_builder', ROOT / 'web/tools/build_local_core_frontend.py')
builder = importlib.util.module_from_spec(spec)
spec.loader.exec_module(builder)

class LocalCoreFrontendTest(unittest.TestCase):
    def test_generated_files_match_the_legacy_test_fixture(self):
        for name, expected in builder.generate().items():
            self.assertEqual(expected, (builder.OUTPUT / name).read_text(encoding='utf-8'), name)
    def test_login_remains_loopback_test_only(self):
        config=(ROOT/'web/src/main/resources/config.yml').read_text(encoding='utf-8')
        plugin=(ROOT/'web/src/main/java/ru/cherdakmd/chrdkweb/WebPlugin.java').read_text(encoding='utf-8')
        self.assertIn('local-core-test:\n  enabled: false',config)
        self.assertIn('LocalWebPolicy.allows(host,useTls,hostname,port,origin)',plugin)
        self.assertIn('localRuntime!=null && localAssets.containsKey(path)',plugin)
        html=builder.generate()['forum.html']
        self.assertIn('только вымышленные',html)
        self.assertIn('Не вводите настоящие игровые пароли',html)
        self.assertIn('/local-test-start.js',html)

if __name__ == '__main__': unittest.main()
