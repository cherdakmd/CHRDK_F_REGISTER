import multiprocessing
import hashlib
import json
import uuid
import os
from pathlib import Path
import tempfile
import unittest

from rehearse_install_recovery import FILES, GUARD, make_fixture, prepare_and_install, proposed, recover
from prepare_appeal_ids import prepare as prepare_core
from prepare_ticket_reassignment import prepare as prepare_web, NOTICE


def die_at(event):
    def hook(point):
        if point==event: os._exit(87)
    return hook


def install_child(path,event): prepare_and_install(Path(path),die_at(event))
def recover_child(path,event): recover(Path(path),die_at(event))


class RehearsalRecoveryTest(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory(); self.addCleanup(self.temp.cleanup); self.root=Path(self.temp.name)
        make_fixture(self.root)
        self.old=tuple((self.root/name).read_bytes() for name in FILES); self.new=proposed()
    def contents(self): return tuple((self.root/name).read_bytes() for name in FILES)
    def child(self, function, event):
        process=multiprocessing.get_context('fork').Process(target=function,args=(str(self.root),event)); process.start(); process.join(15)
        if process.is_alive(): process.kill(); process.join(); self.fail('Rehearsal subprocess did not terminate')
        self.assertEqual(87,process.exitcode,event)
    def test_each_install_write_boundary_with_abrupt_process_exit(self):
        events=['transaction:created']
        for prefix in [*(f'backup-{i}' for i in range(3)),*(f'candidate-{i}' for i in range(3)),
                       'journal','guard',*(f'target-{i}' for i in range(3)),'commit']:
            events.extend(prefix+':'+suffix for suffix in ('staged','renamed','durable'))
        events+=['unguard:removed','unguard:durable']
        # Each case runs in its own fixture: no state survives into a later case.
        for index,event in enumerate(events):
            with self.subTest(event=event), tempfile.TemporaryDirectory() as folder:
                self.root=Path(folder); make_fixture(self.root); original=self.contents()
                self.child(install_child,event)
                guarded=(self.root/GUARD).exists()
                result=recover(self.root)
                actual=self.contents()
                self.assertIn(actual,(original,self.new),event)
                self.assertFalse((self.root/GUARD).exists())
                if result=='rolled-back': self.assertEqual(original,actual)
                if result=='committed': self.assertEqual(self.new,actual)
                if guarded: self.assertNotEqual('no-guard',result)
                self.assertEqual('no-guard',recover(self.root))
    def test_recovery_itself_can_be_interrupted_and_retried(self):
        events=[]
        for prefix in ('restore-0','restore-1','restore-2'):
            events.extend(prefix+':'+suffix for suffix in ('staged','renamed','durable'))
        events.extend(('recovery-unguard:removed','recovery-unguard:durable'))
        for event in events:
            with self.subTest(event=event), tempfile.TemporaryDirectory() as folder:
                self.root=Path(folder); make_fixture(self.root); original=self.contents()
                self.child(install_child,'target-2:durable')
                self.child(recover_child,event)
                recover(self.root); self.assertEqual(original,self.contents()); self.assertFalse((self.root/GUARD).exists())
    def test_unexpected_target_or_damaged_backup_blocks_recovery(self):
        self.child(install_child,'target-1:durable')
        target=self.root/FILES[0]; target.write_bytes(b'unexpected')
        with self.assertRaisesRegex(ValueError,'Unexpected target'): recover(self.root)
        self.assertTrue((self.root/GUARD).exists()); self.assertEqual(b'unexpected',target.read_bytes())
        target.write_bytes(self.new[0]); (self.root/'rehearsal-transaction/old-1').write_bytes(b'damaged')
        before=self.contents()
        with self.assertRaisesRegex(ValueError,'damaged'): recover(self.root)
        self.assertEqual(before,self.contents()); self.assertTrue((self.root/GUARD).exists())
    def test_committed_partial_data_and_bad_guard_are_not_accepted(self):
        self.child(install_child,'commit:durable')
        (self.root/FILES[1]).write_bytes(self.old[1])
        with self.assertRaisesRegex(ValueError,'Committed transaction'): recover(self.root)
        self.assertTrue((self.root/GUARD).exists())
        (self.root/GUARD).write_text('bad guard')
        with self.assertRaisesRegex(ValueError,'Guard/journal mismatch'): recover(self.root)
        self.assertTrue((self.root/GUARD).exists())
    def test_real_candidate_generators_can_be_rehearsed_on_synthetic_snapshots(self):
        def sha(data): return hashlib.sha256(data).hexdigest()
        legacy=str(uuid.uuid4()); ticket=str(uuid.uuid4())
        core=json.dumps({'version':4,'accounts':{'alice':{'playerName':'Alice','passwordHash':'fake-hash'}}}).encode()
        web=json.dumps({'schema':5,'topics':[],'feedback':[{'id':ticket,'authorId':legacy,'author':'Alice','body':'synthetic','messages':[]}],
                        'social':{'likes':[],'subscriptions':[],'notifications':[]},'moderation':[],'feedbackModeration':[]}).encode()
        (self.root/FILES[0]).write_bytes(core); (self.root/FILES[1]).write_bytes(sha(core).encode()); (self.root/FILES[2]).write_bytes(web)
        original=self.contents()
        with tempfile.TemporaryDirectory() as work:
            path=Path(work); candidate=path/'candidate'; webdir=path/'web/community'; webdir.mkdir(parents=True)
            (webdir/'community.json').write_bytes(web); (webdir/'community.initialized').write_text('CHRDK community storage 1\n')
            prepare_core(self.root/FILES[0],candidate)
            new_core=(candidate/'data.json').read_bytes(); account=json.loads(new_core)['accounts']['alice']['webAccountId']
            review=path/'review.json'; review.write_text(json.dumps({'format':'chrdk-ticket-reassignment-test-1',
                'review':NOTICE,'source_core_sha256':sha(core),'candidate_core_sha256':sha(new_core),
                'source_community_sha256':sha(web),'tickets':[{'ticket_id':ticket,'previous_author_id':legacy,'new_account_id':account}]}))
            output=path/'web-candidate'; prepare_web(self.root/FILES[0],candidate,path/'web',review,output)
            updates=(new_core,(candidate/'data.json.sha256').read_bytes(),(output/'community.json').read_bytes())
            def fail(event):
                if event=='target-1:durable': raise RuntimeError('synthetic interruption')
            with self.assertRaises(RuntimeError): prepare_and_install(self.root,fail,updates)
            self.assertEqual('rolled-back',recover(self.root)); self.assertEqual(original,self.contents())
        # This validates integration with the candidate generators, not their provenance.

    def test_never_overwrites_existing_guard_or_uses_unmarked_directory(self):
        (self.root/GUARD).write_text('blocked')
        with self.assertRaises(ValueError): prepare_and_install(self.root)
        self.assertEqual('blocked',(self.root/GUARD).read_text()); self.assertEqual(self.old,self.contents())
        (self.root/'fixture').unlink()
        with self.assertRaises(ValueError): prepare_and_install(self.root)

if __name__=='__main__': unittest.main()
