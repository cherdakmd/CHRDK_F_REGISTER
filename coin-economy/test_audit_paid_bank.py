import copy
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from audit_paid_bank import compare
from test_audit_paid_actions import A, B, C, LINEAGE, OTHER, fixtures as source_fixtures


def fixtures():
    actions, charge = source_fixtures()
    bank = {'schema': 10, 'accounts': {A: {}, B: {}},
            'entitlementSources': {'teleports': LINEAGE},
            'entitlementCredits': {'teleports:' + A: {'owner': A, 'credited': 5, 'base': -1},
                                   'teleports:' + B: {'owner': B, 'credited': 0, 'base': -1}},
            'chargeSettlements': {}, 'chargeWitnesses': {}}
    return bank, actions, charge


def comparison(bank, actions, charge):
    return compare(json.dumps(bank), json.dumps(actions), json.dumps(charge))


def settlement(sequence):
    return {'source': 'teleports', 'lineage': LINEAGE, 'sequence': sequence,
            'transaction': C, 'payer': A}


def pending():
    return {'payment': {'source': 'teleports', 'lineage': LINEAGE, 'sequence': 4,
            'transaction': B, 'payer': A, 'price': 100, 'debit': 100, 'cash': 0, 'change': 0, 'minor': True}}


class PaidBankAuditTest(unittest.TestCase):
    def test_counts_do_not_interpret_receipt_amount_or_reveal_identity(self):
        bank, actions, charge = fixtures(); bank['chargeSettlements']['teleports'] = settlement(3)
        result = comparison(bank, actions, charge)
        self.assertEqual(result['bank_source_observation'], 'MATCHING_IDENTITIES_ONLY')
        self.assertEqual(result['bank_cursor_vs_charge_journal'], 'SAME_SEQUENCE')
        self.assertEqual(result['pending_vs_latest_bank_sequence'], 'NO_PENDING')
        self.assertEqual(result['refund_owners_with_receipt'], 1)
        self.assertEqual(result['refund_owners_without_receipt'], 0)
        self.assertEqual(result['receipts_without_refund_owner'], 1)
        self.assertEqual(result['refund_amount_comparison'], 'NOT_PERFORMED_RECEIPT_UNITS_UNPROVEN')
        self.assertEqual(result['report_version'], 2)
        self.assertEqual(result['action_amount_units'], 'UNPROVEN')
        self.assertIsNone(result['cumulative_refund_total_not_unpaid'])
        self.assertIsNone(result['ready_action_price_total'])
        self.assertIsNone(result['executing_action_price_total'])
        for secret in (A, B, C, LINEAGE, 'teleports', 'private', 'sensitive'):
            self.assertNotIn(secret, json.dumps(result))
        self.assertIn('NOT_MIGRATION_APPROVAL', result['status'])

    def test_missing_and_orphan_receipts_are_counted_not_declared_unpaid(self):
        bank, actions, charge = fixtures()
        del bank['entitlementCredits']['teleports:' + A]
        result = comparison(bank, actions, charge)
        self.assertEqual(result['refund_owners_without_receipt'], 1)
        self.assertEqual(result['receipts_without_refund_owner'], 1)
        self.assertNotIn('unpaid_refund_total', result)
        bank['entitlementCredits']['teleports:' + B]['base'] = 1
        self.assertEqual(comparison(bank, actions, charge)['receipts_with_nonnegative_base'], 1)

    def test_cursor_observations_do_not_decide_payment_outcome(self):
        bank, actions, charge = fixtures(); charge['pending'] = pending()
        cases = [(None, 'BANK_BEHIND', 'BANK_BEHIND_PENDING'),
                 (2, 'BANK_BEHIND', 'BANK_BEHIND_PENDING'),
                 (3, 'SAME_SEQUENCE', 'BANK_BEHIND_PENDING'),
                 (4, 'BANK_ONE_AHEAD', 'SAME_SEQUENCE_ONLY'),
                 (5, 'BANK_FAR_AHEAD', 'BANK_AHEAD_OF_PENDING')]
        for seq, cursor, observed in cases:
            b = copy.deepcopy(bank)
            if seq is not None: b['chargeSettlements']['teleports'] = settlement(seq)
            result = comparison(b, actions, charge)
            self.assertEqual(result['bank_cursor_vs_charge_journal'], cursor)
            self.assertEqual(result['pending_vs_latest_bank_sequence'], observed)
            self.assertTrue(result['receipt_payloads_and_witnesses_not_validated'])
        # Same sequence but DIFFERENT transaction: never classify as committed.
        b=copy.deepcopy(bank); b['chargeSettlements']['teleports']=settlement(4)
        self.assertNotEqual(b['chargeSettlements']['teleports']['transaction'], charge['pending']['payment']['transaction'])
        self.assertEqual(comparison(b, actions, charge)['pending_vs_latest_bank_sequence'], 'SAME_SEQUENCE_ONLY')

    def test_missing_or_mismatched_lineage_never_becomes_zero_credit(self):
        bank, actions, charge = fixtures()
        b=copy.deepcopy(bank); del b['entitlementSources']['teleports']; b['entitlementCredits']={}
        result=comparison(b,actions,charge)
        self.assertEqual(result['bank_source_observation'],'BANK_SOURCE_ABSENT')
        self.assertIsNone(result['refund_owners_without_receipt']); self.assertEqual(result['bank_cursor_vs_charge_journal'],'NOT_COMPARED')
        b=copy.deepcopy(bank); b['entitlementSources']['teleports']=OTHER
        result=comparison(b,actions,charge)
        self.assertEqual(result['bank_source_observation'],'BANK_SOURCE_LINEAGE_DIFFERS')
        self.assertIsNone(result['refund_owners_with_receipt'])
        j=copy.deepcopy(charge); j['lineage']=OTHER
        self.assertEqual(comparison(bank,actions,j)['bank_source_observation'],'JOURNAL_LINEAGE_DIFFERS')
        a=copy.deepcopy(actions); a.update(registered=False,actions={},refunds={},resolutions=[])
        self.assertEqual(comparison(bank,a,charge)['bank_source_observation'],'LOCAL_SOURCE_NOT_REGISTERED')

    def test_invalid_bank_and_receipt_identity_rejected(self):
        bank,actions,charge=fixtures(); cases=[]
        for key,value in [('schema',9),('currencyEpoch',None),('accounts',{}),('entitlementCredits',None),
                          ('chargeSettlements',[]),('chargeWitnesses',None)]:
            b=copy.deepcopy(bank); b[key]=value; cases.append(b)
        for key,value in [('owner', B),('credited',True),('credited',-1),('base',None)]:
            b=copy.deepcopy(bank); b['entitlementCredits']['teleports:'+A][key]=value; cases.append(b)
        b=copy.deepcopy(bank); b['entitlementCredits']['teleports:not-a-uuid']={'owner':A,'credited':0,'base':-1}; cases.append(b)
        b=copy.deepcopy(bank); b['chargeSettlements']['teleports']=settlement(0); cases.append(b)
        b=copy.deepcopy(bank); b['chargeSettlements']['teleports']=settlement(3); b['chargeSettlements']['teleports']['payer']=OTHER; cases.append(b)
        for b in cases:
            with self.subTest(), self.assertRaises(ValueError): comparison(b,actions,charge)
        with self.assertRaises(ValueError): compare('{"schema":10,"schema":10}',json.dumps(actions),json.dumps(charge))

    def test_cli_reads_only_and_errors_are_generic(self):
        bank,actions,charge=fixtures(); script=Path(__file__).with_name('audit_paid_bank.py')
        with tempfile.TemporaryDirectory() as tmp:
            paths=[Path(tmp)/name for name in ('bank','actions','charge')]
            for path, obj in zip(paths,(bank,actions,charge)): path.write_text(json.dumps(obj))
            original=[p.read_bytes() for p in paths]
            cmd=[sys.executable,str(script),'--bank-snapshot',str(paths[0]),'--actions-snapshot',str(paths[1]),'--charge-snapshot',str(paths[2])]
            proc=subprocess.run(cmd,capture_output=True,text=True,timeout=5)
            self.assertEqual(proc.returncode,0,proc.stderr); self.assertNotIn(A,proc.stdout)
            self.assertEqual(original,[p.read_bytes() for p in paths])
            paths[0].write_text('{"confidential-error"')
            proc=subprocess.run(cmd,capture_output=True,text=True,timeout=5)
            self.assertEqual(proc.returncode,2); self.assertEqual(proc.stdout,'')
            self.assertNotIn('confidential-error',proc.stderr); self.assertNotIn(tmp,proc.stderr)


if __name__ == '__main__': unittest.main()
