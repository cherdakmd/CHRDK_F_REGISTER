import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from audit_balances import census, read_snapshot

A = 'aa000000-0000-0000-0000-000000000001'
B = 'bb000000-0000-0000-0000-000000000002'


class CensusTest(unittest.TestCase):
    def test_exact_fractional_conversion_and_hypothetical_limit(self):
        value = census(json.dumps({'schema': 10, 'accounts': {
            A: {'balance': 12, 'minor': 34, 'name': 'never displayed'},
            B: {'balance': 10_000_000, 'minor': 1},
        }}))
        self.assertEqual(value['accounts'], 2)
        self.assertEqual(value['new_total_coin_hundredths'], (1234 + 1_000_000_001) * 100)
        self.assertEqual(value['accounts_above_hypothetical_limit'], 1)
        self.assertNotIn('never displayed', json.dumps(value))
        self.assertNotIn(A, json.dumps(value))
        self.assertEqual(value['status'], 'LIMITED_CENSUS_ONLY_NOT_MIGRATION_APPROVAL')

    def test_any_explicit_currency_epoch_is_refused(self):
        for epoch in (None, 'diamonds-v0', 'coins-v1', '', 1, False):
            for schema in (9, 10):
                with self.subTest(epoch=epoch, schema=schema), self.assertRaises(ValueError):
                    census(json.dumps({'schema': schema, 'currencyEpoch': epoch, 'accounts': {A: {'balance': 5}}}))

    def test_missing_minor_warns(self):
        result = census(json.dumps({'schema': 9, 'accounts': {A: {'balance': 1}}}))
        self.assertEqual(result['accounts_without_minor_field_assumed_zero'], 1)
        self.assertEqual(result['new_total_coin_hundredths'], 10_000)

    def test_rejects_invalid_accounts(self):
        for row in ({'balance': -1}, {'balance': True}, {'balance': 1.1},
                    {'balance': 1, 'minor': 100}, {'balance': 1_000_000_001}, {}):
            with self.subTest(row=row), self.assertRaises(ValueError):
                census(json.dumps({'schema': 10, 'accounts': {A: row}}))
        with self.assertRaises(ValueError):
            census(json.dumps({'schema': 11, 'accounts': {}}))
        with self.assertRaises(ValueError):
            census(json.dumps({'schema': 10, 'accounts': {'bad': {'balance': 1}}}))
        with self.assertRaises(ValueError):
            census(json.dumps({'schema': 10, 'accounts': {A: {'balance': 1}, A.upper(): {'balance': 1}}}))
        with self.assertRaises(ValueError):
            census('{"schema":10,"accounts":{},"accounts":{}}')

    def test_cli_rejects_tagged_snapshot_without_leak_or_write(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / 'bank.json'
            path.write_text(json.dumps({'schema': 10, 'currencyEpoch': None,
                                        'accounts': {A: {'balance': 5}}}))
            before = path.read_bytes()
            result = subprocess.run([sys.executable, str(Path(__file__).with_name('audit_balances.py')),
                                     '--offline-snapshot', str(path)], capture_output=True, text=True, timeout=5)
            self.assertEqual(result.returncode, 2)
            self.assertEqual(result.stdout, '')
            self.assertNotIn(folder, result.stderr)
            self.assertNotIn(A, result.stderr)
            self.assertEqual(before, path.read_bytes())

    def test_offline_read_is_read_only_and_rejects_symlink(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / 'bank.json'
            content = json.dumps({'schema': 10, 'accounts': {A: {'balance': 3, 'minor': 21}}})
            path.write_text(content, encoding='utf8')
            before = path.read_bytes()
            self.assertEqual(census(read_snapshot(path))['accounts'], 1)
            self.assertEqual(path.read_bytes(), before)
            link = Path(folder) / 'link.json'
            os.symlink(path, link)
            with self.assertRaises(OSError):
                read_snapshot(link)


if __name__ == '__main__':
    unittest.main()
