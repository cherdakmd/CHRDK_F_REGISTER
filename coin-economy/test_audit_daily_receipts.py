import copy
import json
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
        self.assertEqual(result['potentially_unpaid_old_diamond_hundredths'], 350)
        self.assertEqual(result['bank_paid_old_diamond_hundredths'], 450)
        self.assertEqual(result['journal_behind_bank_receipts'], 0)
        self.assertEqual(result['legacy_executing_count'], 1)
        self.assertNotIn(A, json.dumps(result))
        self.assertIn('NOT_MIGRATION_APPROVAL', result['status'])

    def test_ahead_bank_is_not_turned_into_negative_unpaid_money(self):
        bank, daily = fixtures()
        bank['entitlementCredits'][SOURCE + ':' + A]['credited'] = 601
        result = report(bank, daily)
        self.assertEqual(result['journal_behind_bank_receipts'], 1)
        self.assertIsNone(result['potentially_unpaid_old_diamond_hundredths'])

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

    def test_duplicate_keys_fail_closed(self):
        bank, daily = fixtures()
        with self.assertRaises(ValueError):
            compare('{"schema":10,"schema":10}', json.dumps(daily))


if __name__ == '__main__':
    unittest.main()
