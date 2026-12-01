import hashlib
import json
from pathlib import Path
import tempfile
import unittest
import uuid
from prepare_appeal_ids import prepare
from verify_candidate import verify

class VerifyCandidateTest(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup); self.root=Path(self.tmp.name)
        self.core=self.root/'core'; self.core.mkdir(); self.web=self.root/'web'; self.web.mkdir()
        self.source=self.core/'data.json'; self.candidate=self.root/'candidate'
        self.old_id=str(uuid.uuid4()); self.data={'version':4,'accounts':{'alice':{'playerName':'Alice','passwordHash':'secret'},'bob':{'playerName':'Bob','passwordHash':'secret2','webAccountId':self.old_id}},'other':{'value':3}}
        self.write_core(self.data); prepare(self.source,self.candidate)
    def write_core(self,data):
        raw=json.dumps(data).encode(); self.source.write_bytes(raw); (self.core/'data.json.sha256').write_text(hashlib.sha256(raw).hexdigest())
    def community(self,feedback):
        path=self.web/'community'; path.mkdir(exist_ok=True)
        (path/'community.initialized').write_text('CHRDK community storage 1\n')
        (path/'community.json').write_text(json.dumps({'schema':5,'feedback':feedback}))
    def test_empty_web_and_known_ticket_pass_without_writes(self):
        original=self.source.read_bytes(); candidate=(self.candidate/'data.json').read_bytes()
        self.assertEqual(1,verify(self.source,self.candidate,self.web)['new_ids'])
        self.community([{'authorId':self.old_id,'author':'Bob'}])
        self.assertEqual(1,verify(self.source,self.candidate,self.web)['existing_private_tickets'])
        self.assertEqual(original,self.source.read_bytes()); self.assertEqual(candidate,(self.candidate/'data.json').read_bytes())
    def test_rejects_legacy_ticket_uuid_even_if_name_matches(self):
        self.community([{'authorId':str(uuid.uuid4()),'author':'Alice'}])
        with self.assertRaisesRegex(ValueError,'verified migration'): verify(self.source,self.candidate,self.web)
    def test_refuses_changed_source_or_candidate(self):
        self.data['other']['value']=4; self.write_core(self.data)
        with self.assertRaises(ValueError): verify(self.source,self.candidate,self.web)
        self.data['other']['value']=3; self.write_core(self.data)
        path=self.candidate/'data.json'; data=json.loads(path.read_text()); data['accounts']['alice']['passwordHash']='changed'
        raw=json.dumps(data).encode(); path.write_bytes(raw); (self.candidate/'data.json.sha256').write_text(hashlib.sha256(raw).hexdigest())
        manifest=self.candidate/'candidate-manifest.json'; m=json.loads(manifest.read_text()); m['candidate_sha256']=hashlib.sha256(raw).hexdigest(); manifest.write_text(json.dumps(m))
        with self.assertRaises(ValueError): verify(self.source,self.candidate,self.web)
    def test_rejects_type_changes_even_if_python_values_compare_equal(self):
        path=self.candidate/'data.json'; data=json.loads(path.read_text()); data['other']['value']=True
        raw=json.dumps(data).encode(); path.write_bytes(raw); (self.candidate/'data.json.sha256').write_text(hashlib.sha256(raw).hexdigest())
        manifest=self.candidate/'candidate-manifest.json'; m=json.loads(manifest.read_text()); m['candidate_sha256']=hashlib.sha256(raw).hexdigest(); manifest.write_text(json.dumps(m))
        # 1 and True are equal to Python, but not equivalent in a JSON snapshot.
        self.data['other']['value']=1; self.write_core(self.data)
        m['source_sha256']=hashlib.sha256(self.source.read_bytes()).hexdigest(); manifest.write_text(json.dumps(m))
        with self.assertRaisesRegex(ValueError,'unrelated'): verify(self.source,self.candidate,self.web)
    def test_refuses_missing_data_and_existing_security_state(self):
        (self.core/'local-web-state').mkdir()
        with self.assertRaises(ValueError): verify(self.source,self.candidate,self.web)
        (self.core/'local-web-state').rmdir(); (self.web/'community').mkdir(); (self.web/'community'/'community.initialized').write_text('CHRDK community storage 1\n')
        with self.assertRaises(ValueError): verify(self.source,self.candidate,self.web)
    def test_refuses_malformed_ticket_identity(self):
        self.community([{'authorId':[],'author':'Bob'}])
        with self.assertRaises(ValueError): verify(self.source,self.candidate,self.web)
    def test_refuses_ticket_for_new_identity_even_if_name_matches(self):
        candidate=json.loads((self.candidate/'data.json').read_text()); ident=candidate['accounts']['alice']['webAccountId']
        self.community([{'authorId':ident,'author':'Alice'}])
        with self.assertRaises(ValueError): verify(self.source,self.candidate,self.web)

if __name__=='__main__': unittest.main()
