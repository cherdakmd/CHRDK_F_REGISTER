import copy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
import uuid

from prepare_appeal_ids import prepare as prepare_core
from prepare_ticket_reassignment import NOTICE, prepare
from verify_ticket_candidate import verify


def digest(data): return hashlib.sha256(data).hexdigest()
def uid(): return str(uuid.uuid4())

class TicketReassignmentTest(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup); self.root=Path(self.tmp.name)
        self.core=self.root/'core'; self.core.mkdir(); self.web=self.root/'web'; (self.web/'community').mkdir(parents=True)
        self.source=self.core/'data.json'; self.candidate=self.root/'candidate'; self.out=self.root/'output'; self.review=self.root/'review.json'
        data={'version':4,'accounts':{'alice':{'playerName':'Alice','passwordHash':'synthetic'},'bob':{'playerName':'Bob','passwordHash':'other','webAccountId':uid()}}}
        raw=json.dumps(data).encode(); self.source.write_bytes(raw); (self.core/'data.json.sha256').write_text(digest(raw))
        prepare_core(self.source,self.candidate)
        self.alice=json.loads((self.candidate/'data.json').read_text())['accounts']['alice']['webAccountId']; self.bob=data['accounts']['bob']['webAccountId']
        self.legacy=uid(); self.ticket=uid(); self.community_path=self.web/'community/community.json'
        self.obj={'schema':5,'topics':[], 'feedback':[{'id':self.ticket,'authorId':self.legacy,'author':'Alice','body':'private synthetic',
            'createdAt':'2026-01-01T00:00:00Z','status':'NEW','messages':[{'id':uid(),'authorId':self.bob,'author':'Bob','body':'private reply','createdAt':'2026-01-01T00:00:01Z'}]}],
            'social':{'likes':[],'subscriptions':[],'notifications':[]},'moderation':[],'feedbackModeration':[]}
        (self.web/'community/community.initialized').write_text('CHRDK community storage 1\n')
        self.write_community(); self.approval={'format':'chrdk-ticket-reassignment-test-1','review':NOTICE,
            'source_community_sha256':digest(self.community_path.read_bytes()),'source_core_sha256':digest(self.source.read_bytes()),
            'candidate_core_sha256':digest((self.candidate/'data.json').read_bytes()),
            'tickets':[{'ticket_id':self.ticket,'previous_author_id':self.legacy,'new_account_id':self.alice}]}
        self.write_review()
    def write_community(self): self.community_path.write_text(json.dumps(self.obj))
    def write_review(self): self.review.write_text(json.dumps(self.approval))
    def run_prepare(self): return prepare(self.source,self.candidate,self.web,self.review,self.out)
    def test_only_reviewed_owner_changed_and_inputs_untouched(self):
        paths=[self.source,self.core/'data.json.sha256',self.community_path,self.review,self.candidate/'data.json',self.candidate/'candidate-manifest.json']
        original=[p.read_bytes() for p in paths]
        self.assertEqual(1,self.run_prepare()); result=json.loads((self.out/'community.json').read_text())
        expected=copy.deepcopy(self.obj); expected['feedback'][0]['authorId']=self.alice
        self.assertEqual(expected,result); self.assertEqual(original,[p.read_bytes() for p in paths])
        self.assertEqual(0o600,(self.out/'community.json').stat().st_mode & 0o777)
        m=json.loads((self.out/'candidate-manifest.json').read_text()); self.assertEqual('NOT-INSTALLED',m['installation']); self.assertEqual(digest((self.out/'community.json').read_bytes()),m['candidate_community_sha256'])
        self.assertNotIn('private',json.dumps(m)); self.assertFalse((self.out/'community.initialized').exists())
        with self.assertRaises(FileExistsError): self.run_prepare()
    def test_recomputes_candidate_and_rejects_tampering_even_with_replaced_manifest_hash(self):
        self.run_prepare(); self.assertEqual(1,verify(self.source,self.candidate,self.web,self.review,self.out))
        data=self.out/'community.json'; before=data.read_bytes(); obj=json.loads(before)
        obj['feedback'][0]['body']='changed'; raw=json.dumps(obj).encode(); data.write_bytes(raw)
        manifest=self.out/'candidate-manifest.json'; m=json.loads(manifest.read_text()); m['candidate_community_sha256']=digest(raw)
        manifest.write_text(json.dumps(m))
        with self.assertRaisesRegex(ValueError,'differs'): verify(self.source,self.candidate,self.web,self.review,self.out)
        data.write_bytes(before)
        with self.assertRaisesRegex(ValueError,'manifest'): verify(self.source,self.candidate,self.web,self.review,self.out)
    def test_verification_rejects_changed_inputs_and_symlink_candidate(self):
        self.run_prepare(); self.approval['tickets'][0]['previous_author_id']=uid(); self.write_review()
        with self.assertRaises(ValueError): verify(self.source,self.candidate,self.web,self.review,self.out)
        self.approval['tickets'][0]['previous_author_id']=self.legacy; self.write_review()
        (self.out/'community.json').unlink(); (self.out/'community.json').symlink_to(self.source)
        with self.assertRaises(OSError): verify(self.source,self.candidate,self.web,self.review,self.out)

    def test_refuses_stale_review_and_wrong_ticket_or_target(self):
        changes=[('source_community_sha256','0'*64),('source_core_sha256','0'*64),('candidate_core_sha256','0'*64),('review','yes')]
        for field,value in changes:
            with self.subTest(field=field):
                old=self.approval[field]; self.approval[field]=value; self.write_review()
                with self.assertRaises(ValueError): self.run_prepare()
                self.approval[field]=old
        for field,value in [('ticket_id',uid()),('previous_author_id',uid()),('new_account_id',uid()),('new_account_id',self.bob)]:
            with self.subTest(field=field,value=value):
                old=self.approval['tickets'][0][field]; self.approval['tickets'][0][field]=value; self.write_review()
                with self.assertRaises(ValueError): self.run_prepare()
                self.approval['tickets'][0][field]=old
        self.assertFalse(self.out.exists())
    def test_rejects_duplicate_and_ambiguous_review(self):
        self.approval['tickets'].append(dict(self.approval['tickets'][0])); self.write_review()
        with self.assertRaises(ValueError): self.run_prepare()
        self.approval['tickets'][1]['ticket_id']=uid(); self.approval['tickets'][1]['new_account_id']=self.bob; self.write_review()
        with self.assertRaisesRegex(ValueError,'Ambiguous'): self.run_prepare()
        self.approval['tickets'][1]['previous_author_id']=uid(); self.approval['tickets'][1]['new_account_id']=self.alice; self.write_review()
        with self.assertRaisesRegex(ValueError,'Ambiguous'): self.run_prepare()
    def test_refuses_unreviewed_ticket_and_unknown_other_references(self):
        second=copy.deepcopy(self.obj['feedback'][0]); second['id']=uid(); self.obj['feedback'].append(second)
        self.write_community(); self.approval['source_community_sha256']=digest(self.community_path.read_bytes()); self.write_review()
        with self.assertRaises(ValueError): self.run_prepare()
        self.obj['feedback'].pop(); self.obj['feedback'][0]['messages'][0]['authorId']=self.legacy
        self.write_community(); self.approval['source_community_sha256']=digest(self.community_path.read_bytes()); self.write_review()
        with self.assertRaisesRegex(ValueError,'verified migration'): self.run_prepare()
    def test_refuses_mapping_already_known_account_or_new_id_present_in_original_other_reference(self):
        self.obj['feedback'][0]['authorId']=self.bob; self.approval['tickets'][0]['previous_author_id']=self.bob
        self.write_community(); self.approval['source_community_sha256']=digest(self.community_path.read_bytes()); self.write_review()
        with self.assertRaisesRegex(ValueError,'Conflicting'): self.run_prepare()
        self.obj['feedback'][0]['authorId']=self.legacy; self.approval['tickets'][0]['previous_author_id']=self.legacy
        self.obj['feedback'][0]['messages'][0]['authorId']=self.alice; self.obj['feedback'][0]['messages'][0]['author']='Alice'
        self.write_community(); self.approval['source_community_sha256']=digest(self.community_path.read_bytes()); self.write_review()
        with self.assertRaisesRegex(ValueError,'verified migration'): self.run_prepare()
    def test_refuses_unsafe_output_missing_marker_and_symlink(self):
        for out in (self.core/'out',self.web/'out',self.candidate/'out'):
            with self.assertRaises(ValueError): prepare(self.source,self.candidate,self.web,self.review,out)
        (self.web/'community/community.initialized').unlink()
        with self.assertRaises(OSError): self.run_prepare()
        (self.web/'community/community.initialized').write_text('CHRDK community storage 1\n')
        self.review.unlink(); self.review.symlink_to(self.source)
        with self.assertRaises(OSError): self.run_prepare()

if __name__=='__main__': unittest.main()
