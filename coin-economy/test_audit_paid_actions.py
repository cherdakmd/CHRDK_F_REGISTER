import copy
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from audit_paid_actions import census
from audit_balances import read_snapshot

A = 'aa000000-0000-0000-0000-000000000001'
B = 'bb000000-0000-0000-0000-000000000002'
C = 'cc000000-0000-0000-0000-000000000003'
LINEAGE = 'dd000000-0000-0000-0000-000000000004'
OTHER = 'ee000000-0000-0000-0000-000000000005'


def fixtures(schema=2):
    def action(identity, phase, amount):
        return {'id': identity, 'payer': A, 'actor': B, 'price': amount, 'kind': 'tpa',
                'payload': 'private world and coordinates', 'phase': phase}
    store = {'schema': schema, 'lineage': LINEAGE, 'registered': True, 'valuesInitialized': True,
             'values': {'guild-state': 'sensitive embedded domain'},
             'actions': {B: action(B, 'READY', 100), C: action(C, 'EXECUTING', 50)},
             'refunds': {A: 25}, 'resolutions': [{'operator': 'not printed'}]}
    journal = {'schema': 1, 'source': 'teleports', 'lineage': LINEAGE, 'sequence': 3}
    return store, journal


def report(store, journal):
    return census(json.dumps(store), json.dumps(journal))


class PaidActionsAuditTest(unittest.TestCase):
    def test_census_is_anonymous_and_refunds_are_cumulative(self):
        store, journal = fixtures()
        result = report(store, journal)
        self.assertEqual(result['report_version'], 2)
        self.assertEqual(result['action_amount_units'], 'UNPROVEN')
        self.assertEqual(result['ready_action_count'], 1)
        self.assertIsNone(result['ready_action_price_total'])
        self.assertEqual(result['executing_action_count_unknown_outcome'], 1)
        self.assertIsNone(result['executing_action_price_total'])
        self.assertIsNone(result['cumulative_refund_total_not_unpaid'])
        self.assertEqual(result['manual_resolution_count_not_validated'], 1)
        self.assertFalse(result['charge_pending']); self.assertIsNone(result['pending_charge_uses_minor_units'])
        self.assertTrue(result['lineage_matches_between_these_two_files'])
        for secret in (A, B, C, LINEAGE, 'private', 'sensitive', 'operator', 'teleports'):
            self.assertNotIn(secret, json.dumps(result))
        self.assertIn('NOT_MIGRATION_APPROVAL', result['status'])

    def test_action_amounts_are_never_inferred_even_when_schema_and_minor_look_legacy(self):
        store, journal = fixtures()
        journal['pending'] = {'payment': {'source': 'teleports', 'lineage': LINEAGE, 'sequence': 4,
            'transaction': C, 'payer': A, 'price': 100, 'debit': 100, 'cash': 0, 'change': 0, 'minor': True}}
        for schema in (1, 2):
            store['schema'] = schema
            for minor in (False, True):
                journal['pending']['payment']['minor'] = minor
                result = report(store, journal)
                self.assertEqual(result['action_amount_units'], 'UNPROVEN')
                self.assertEqual(result['pending_charge_amount_units'], 'UNPROVEN')
                self.assertEqual(result['pending_charge_uses_minor_units'], minor)
                for field in ('ready_action_price_total', 'executing_action_price_total', 'cumulative_refund_total_not_unpaid'):
                    self.assertIsNone(result[field])

    def test_old_units_are_separate_and_mismatched_lineage_is_reported(self):
        store, journal = fixtures(1); journal['lineage'] = OTHER
        result = report(store, journal)
        self.assertEqual(result['action_schema'], 1)
        self.assertEqual(result['action_amount_units'], 'UNPROVEN')
        self.assertFalse(result['lineage_matches_between_these_two_files'])
        self.assertIsNone(result['cumulative_refund_total_not_unpaid'])

    def test_pending_is_never_called_paid_or_unpaid(self):
        store, journal = fixtures()
        journal['pending'] = {'payment': {'source': 'teleports', 'lineage': LINEAGE, 'sequence': 4,
            'transaction': C, 'payer': A, 'price': 100, 'debit': 80, 'cash': 30, 'change': 10, 'minor': True}}
        result = report(store, journal)
        self.assertTrue(result['charge_pending']); self.assertTrue(result['pending_charge_uses_cash_items'])
        self.assertTrue(result['pending_charge_uses_minor_units'])
        self.assertEqual(result['pending_charge_amount_units'], 'UNPROVEN')
        self.assertNotIn('pending_charge_paid', result)
        self.assertNotIn('pending_charge_unpaid', result)
        del journal['pending']['payment']['minor']  # legacy JSON defaults to false in Gson
        self.assertFalse(report(store, journal)['pending_charge_uses_minor_units'])

    def test_invalid_or_ambiguous_inputs_are_rejected(self):
        store, journal = fixtures(); cases=[]
        for field, value in [('schema', 3), ('currencyEpoch', None), ('registered', False),
                             ('valuesInitialized', 1), ('actions', []), ('refunds', {A: True}),
                             ('refunds', {A: 0}), ('resolutions', [None]*101)]:
            s=copy.deepcopy(store); s[field]=value; cases.append((s,journal))
        for field, value in [('currencyEpoch', 'coins'), ('schema', 2), ('sequence', True),
                             ('source', 'INVALID'), ('lineage', 'bogus'), ('pending', False)]:
            j=copy.deepcopy(journal); j[field]=value; cases.append((store,j))
        for field, value in [('price', 1.5), ('phase', 'DONE'), ('id', A), ('payer', 'bad'), ('kind', '???')]:
            s=copy.deepcopy(store); s['actions'][B][field]=value; cases.append((s,journal))
        for s,j in cases:
            with self.subTest(), self.assertRaises(ValueError): report(s,j)

    def test_pending_identity_sequence_and_arithmetic(self):
        store,journal=fixtures()
        payment={'source':'teleports','lineage':LINEAGE,'sequence':4,'transaction':C,'payer':A,
                 'price':100,'debit':100,'cash':0,'change':0,'minor':True}
        journal['pending']={'payment':payment}
        self.assertTrue(report(store,journal)['charge_pending'])
        for field,value in [('source','guilds'),('lineage',OTHER),('sequence',3),('transaction','bad'),
                            ('price',101),('minor',1),('change',1)]:
            bad=copy.deepcopy(journal); bad['pending']['payment'][field]=value
            with self.subTest(field=field),self.assertRaises(ValueError): report(store,bad)

    def test_duplicate_keys_and_duplicate_normalized_uuid_rejected(self):
        store, journal=fixtures()
        with self.assertRaises(ValueError): census('{"schema":2,"schema":2}',json.dumps(journal))
        store['refunds'][A.upper()]=10
        with self.assertRaises(ValueError): report(store,journal)

    def test_cli_read_only_generic_errors_and_no_identifiers(self):
        store,journal=fixtures()
        script=Path(__file__).with_name('audit_paid_actions.py')
        with tempfile.TemporaryDirectory() as tmp:
            a=Path(tmp)/'actions.json'; b=Path(tmp)/'charge.json'
            a.write_text(json.dumps(store)); b.write_text(json.dumps(journal))
            before=(a.read_bytes(),b.read_bytes())
            cmd=[sys.executable,str(script),'--actions-snapshot',str(a),'--charge-snapshot',str(b)]
            result=subprocess.run(cmd,capture_output=True,text=True,timeout=5)
            self.assertEqual(result.returncode,0,result.stderr)
            self.assertNotIn(A,result.stdout); self.assertNotIn('private',result.stdout)
            self.assertEqual(before,(a.read_bytes(),b.read_bytes()))
            b.write_text('{"secret": "not-for-output"')
            result=subprocess.run(cmd,capture_output=True,text=True,timeout=5)
            self.assertEqual(result.returncode,2); self.assertEqual(result.stdout,'')
            self.assertNotIn('not-for-output',result.stderr); self.assertNotIn(tmp,result.stderr)

    @unittest.skipUnless(hasattr(os,'mkfifo') and hasattr(os,'O_NOFOLLOW') and hasattr(os,'O_NONBLOCK'), 'POSIX required')
    def test_fifo_and_final_symlink_are_rejected_without_blocking(self):
        with tempfile.TemporaryDirectory() as tmp:
            fifo=Path(tmp)/'fifo'; os.mkfifo(fifo)
            script=Path(__file__).with_name('audit_paid_actions.py')
            result=subprocess.run([sys.executable,str(script),'--actions-snapshot',str(fifo),
                                   '--charge-snapshot',str(fifo)],capture_output=True,text=True,timeout=5)
            self.assertEqual(result.returncode,2)
            target=Path(tmp)/'target'; target.write_text('{}')
            link=Path(tmp)/'link'; link.symlink_to(target)
            with self.assertRaises((ValueError,OSError)): read_snapshot(link)
            self.assertEqual(target.read_text(),'{}')


if __name__ == '__main__': unittest.main()
