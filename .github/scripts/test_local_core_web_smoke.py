import hashlib
import json
import tempfile
import unittest
from pathlib import Path

from local_core_web_smoke import seed_synthetic_account


class LocalCoreWebSmokeTest(unittest.TestCase):
    def test_synthetic_account_preserves_other_data_and_checksum(self):
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp)/'data.json'
            path.write_text('{"accounts":{},"version":7}',encoding='utf-8')
            seed_synthetic_account(path)
            raw=path.read_bytes(); data=json.loads(raw)
            self.assertEqual(7,data['version'])
            self.assertEqual('Alice',data['accounts']['alice']['playerName'])
            self.assertTrue(data['accounts']['alice']['passwordHash'].startswith('pbkdf2_sha256$65536$'))
            self.assertEqual(hashlib.sha256(raw).hexdigest(),path.with_name('data.json.sha256').read_text())

    def test_refuses_nonempty_accounts(self):
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp)/'data.json'
            original='{"accounts":{"someone":{}}}'
            path.write_text(original,encoding='utf-8')
            with self.assertRaises(ValueError): seed_synthetic_account(path)
            self.assertEqual(original,path.read_text())
            self.assertFalse(path.with_name('data.json.sha256').exists())
