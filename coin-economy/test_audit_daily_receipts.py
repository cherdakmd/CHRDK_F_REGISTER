import copy
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from audit_daily_receipts import compare

A = 'aa000000-0000-0000-0000-000000000001'
B = 'bb000000-0000-0000-0000-000000000002'
LINEAGE = 'cccccccc-0000-0000-0000-000000000003'
SOURCE = 'daily-rewards-money'


def fixtures():
    bank = {'schema': 10, 'accounts': {A: {}, B: {}}, 'entitlementSources': {SOURCE: LINEAGE},
            'entitlementCredits': {SOURCE + ':' + A: {'owner': A, 'credited': 450, 'base': -1}}}
    daily = {'schema': 2, 'lineage': LINEAGE, 'moneyRegistered': True, 'players': {A: {}, B: {}},
             'moneyMinor': {A: 600, B: 200}, 'pending': {A: {'executing': True}}}
    return bank, daily


def report(bank, daily):
    return compare(json.dumps(bank), json.dumps(daily))


class DailyReceiptsTest(unittest.TestCase):
    def test_source_and_bank_comparison(self):
        bank, daily = fixtures()
        result = report(bank, daily)
        self.assertIsNone(result['potentially_unpaid_old_diamond_hundredths'])
        self.assertIsNone(result['bank_paid_old_diamond_hundredths'])
        self.assertIsNone(result['journal_behind_bank_receipts'])
        self.assertEqual(result['journal_owners_with_receipt'], 1)
        self.assertEqual(result['journal_owners_without_receipt'], 1)
        self.assertEqual(result['receipt_units'], 'UNPROVEN')
        self.assertEqual(result['receipt_amount_comparison'], 'NOT_PERFORMED')
        self.assertEqual(result['legacy_executing_count'], 1)
        self.assertNotIn(A, json.dumps(result))
        self.assertIn('NOT_MIGRATION_APPROVAL', result['status'])

    def test_no_numeric_inference_even_when_receipt_looks_ahead(self):
        bank, daily = fixtures()
        bank['entitlementCredits'][SOURCE + ':' + A]['credited'] = 601
        result = report(bank, daily)
        self.assertIsNone(result['journal_behind_bank_receipts'])
        self.assertIsNone(result['potentially_unpaid_old_diamond_hundredths'])
        self.assertIsNone(result['bank_paid_old_diamond_hundredths'])

    def test_legacy_whole_and_minor_receipts_are_never_compared(self):
        bank, daily = fixtures()
        daily['moneyMinor'][A] = 500
        results = []
        for amount in (5, 500, 501):
            bank['entitlementCredits'][SOURCE + ':' + A]['credited'] = amount
            results.append(report(bank, daily))
        # Same identities; an ambiguous stored number cannot establish a debt.
        self.assertEqual(results[0], results[1])
        self.assertEqual(results[1], results[2])
        for result in results:
            self.assertIsNone(result['journal_behind_bank_receipts'])
            self.assertIsNone(result['potentially_unpaid_old_diamond_hundredths'])

    def test_explicit_epoch_on_either_snapshot_is_refused(self):
        bank, daily = fixtures()
        for epoch in (None, 'diamonds-v0', 'coins-v1', '', 1, False):
            for which in ('bank', 'daily'):
                b, d = copy.deepcopy(bank), copy.deepcopy(daily)
                (b if which == 'bank' else d)['currencyEpoch'] = epoch
                with self.subTest(epoch=epoch, which=which), self.assertRaises(ValueError):
                    report(b, d)

    def test_orphan_receipt_flagged_even_if_zero(self):
        bank, daily = fixtures()
        del daily['moneyMinor'][A]
        bank['entitlementCredits'][SOURCE + ':' + A]['credited'] = 0
        self.assertEqual(report(bank, daily)['bank_receipts_without_source_owner'], 1)

    def test_identity_and_source_mismatch_refuse(self):
        bank, daily = fixtures()
        cases=[]
        b=copy.deepcopy(bank); b['entitlementSources'][SOURCE]=B; cases.append((b,daily))
        b=copy.deepcopy(bank); b['entitlementCredits'][SOURCE + ':' + A]['owner']=B; cases.append((b,daily))
        b=copy.deepcopy(bank); b['entitlementCredits'][SOURCE + ':' + A]['base']=0; cases.append((b,daily))
        b=copy.deepcopy(bank); del b['accounts'][A]; cases.append((b,daily))
        d=copy.deepcopy(daily); d['moneyRegistered']=False; cases.append((bank,d))
        d=copy.deepcopy(daily); d['moneyMinor'][A]=True; cases.append((bank,d))
        d=copy.deepcopy(daily); d['schema']=1; cases.append((bank,d))
        d=copy.deepcopy(daily); del d['players'][A]; cases.append((bank,d))
        for b,d in cases:
            with self.subTest(b=b,d=d), self.assertRaises(ValueError):
                report(b,d)

    def test_cli_rejects_tagged_snapshot_without_revealing_paths_or_writing(self):
        bank, daily = fixtures(); bank['currencyEpoch'] = 'coins-v1'
        with tempfile.TemporaryDirectory() as folder:
            paths = [Path(folder) / name for name in ('bank.json', 'daily.json')]
            for path, data in zip(paths, (bank, daily)): path.write_text(json.dumps(data))
            before = [p.read_bytes() for p in paths]
            result = subprocess.run([sys.executable, str(Path(__file__).with_name('audit_daily_receipts.py')),
                                     '--bank-snapshot', str(paths[0]), '--daily-snapshot', str(paths[1])],
                                    capture_output=True, text=True, timeout=5)
            self.assertEqual(result.returncode, 2)
            self.assertEqual(result.stdout, '')
            self.assertNotIn(folder, result.stderr)
            self.assertNotIn(A, result.stderr)
            self.assertEqual(before, [p.read_bytes() for p in paths])

    def test_duplicate_keys_fail_closed(self):
        bank, daily = fixtures()
        with self.assertRaises(ValueError):
            compare('{"schema":10,"schema":10}', json.dumps(daily))


if __name__ == '__main__':
    unittest.main()
