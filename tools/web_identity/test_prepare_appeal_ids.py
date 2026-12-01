import hashlib
import json
from pathlib import Path
import tempfile
import unittest
import uuid

from prepare_appeal_ids import prepare


class PrepareAppealIdsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.source_dir = self.root / 'source'
        self.source_dir.mkdir()
        self.source = self.source_dir / 'data.json'
        self.output = self.root / 'candidate'

    def write(self, value):
        self.raw(json.dumps(value, ensure_ascii=False).encode())

    def raw(self, raw):
        self.source.write_bytes(raw)
        self.source.with_name('data.json.sha256').write_text(hashlib.sha256(raw).hexdigest())

    def snapshot(self):
        return {'version': 4, 'accounts': {
            'alice': {'playerName': 'Alice', 'uuid': 'untrusted-game-uuid', 'passwordHash': 'example-hash', 'totpSecret': 'do-not-print'},
            'bob': {'playerName': 'Bob', 'passwordHash': 'other-hash', 'webAccountId': str(uuid.uuid4())},
            'visitor': {'playerName': 'Visitor', 'passwordHash': ''}}, 'unrelated': {'value': 42}}

    def test_preserves_source_and_every_other_field_and_existing_identity(self):
        original = self.snapshot(); self.write(original)
        before = self.source.read_bytes(); sidecar = self.source.with_name('data.json.sha256').read_bytes()
        self.assertEqual(1, prepare(self.source, self.output))
        self.assertEqual(before, self.source.read_bytes()); self.assertEqual(sidecar, self.source.with_name('data.json.sha256').read_bytes())
        data = (self.output / 'data.json').read_bytes(); actual = json.loads(data)
        self.assertEqual(hashlib.sha256(data).hexdigest(), (self.output / 'data.json.sha256').read_text())
        manifest=json.loads((self.output / 'candidate-manifest.json').read_text())
        self.assertEqual(hashlib.sha256(before).hexdigest(),manifest['source_sha256'])
        self.assertEqual(hashlib.sha256(data).hexdigest(),manifest['candidate_sha256'])
        self.assertEqual(1,manifest['new_ids']); self.assertEqual(2,manifest['registered_accounts'])
        self.assertEqual('NOT-INSTALLED',manifest['installation'])
        self.assertNotIn('do-not-print',json.dumps(manifest))
        new = actual['accounts']['alice'].pop('webAccountId')
        self.assertEqual(uuid.UUID(new).version, 4)
        self.assertEqual(actual, original)
        self.assertEqual(0o600, (self.output / 'data.json').stat().st_mode & 0o777)
        with self.assertRaises(FileExistsError): prepare(self.source, self.output)

    def test_refuses_bad_checksum_missing_checksum_and_inside_source_directory(self):
        self.write(self.snapshot()); self.source.with_name('data.json.sha256').write_text('0' * 64)
        with self.assertRaises(ValueError): prepare(self.source, self.output)
        self.source.with_name('data.json.sha256').unlink()
        with self.assertRaises(OSError): prepare(self.source, self.output)
        self.write(self.snapshot())
        with self.assertRaises(ValueError): prepare(self.source, self.source_dir / 'candidate')
        self.assertFalse(self.output.exists())

    def test_refuses_ambiguous_ids_and_names_or_duplicate_json_keys(self):
        data = self.snapshot()
        data['accounts']['alice']['webAccountId'] = data['accounts']['bob']['webAccountId']
        self.write(data)
        with self.assertRaises(ValueError): prepare(self.source, self.output)
        data = self.snapshot(); data['accounts']['alice']['playerName'] = 'Mallory'; self.write(data)
        with self.assertRaises(ValueError): prepare(self.source, self.output)
        self.raw(b'{"version":4,"accounts":{},"accounts":{}}')
        with self.assertRaises(ValueError): prepare(self.source, self.output)
        self.assertFalse(self.output.exists())

    def test_refuses_unregistered_identity_and_symlink_input(self):
        data = self.snapshot(); data['accounts']['visitor']['webAccountId'] = str(uuid.uuid4()); self.write(data)
        with self.assertRaises(ValueError): prepare(self.source, self.output)
        self.source.unlink(); self.source.symlink_to(self.source.with_name('data.json.sha256'))
        with self.assertRaises(OSError): prepare(self.source, self.output)
        self.assertFalse(self.output.exists())


if __name__ == '__main__': unittest.main()
