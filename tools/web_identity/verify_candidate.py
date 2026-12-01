#!/usr/bin/env python3
"""Check an OFFLINE migration candidate against copied Core and Web data.

Does not install, edit, back up, or prove that a server is stopped. In particular,
a failed or incomplete assessment must never be used to authorize installation.
"""
import argparse
import hashlib
import json
from pathlib import Path

from prepare_appeal_ids import MAX_BYTES, HASH, NAME, canonical_uuid, read_regular, unique_object


def load_json(raw):
    return json.loads(raw.decode('utf-8'), object_pairs_hook=unique_object,
                      parse_constant=lambda _: (_ for _ in ()).throw(ValueError('Invalid JSON number')))


def checksum(data):
    return hashlib.sha256(data).hexdigest()


def same_json(left, right):
    # Python equality considers true == 1 and 1 == 1.0; do not hide type changes.
    return json.dumps(left, sort_keys=True, ensure_ascii=True, separators=(',', ':')) == json.dumps(right, sort_keys=True, ensure_ascii=True, separators=(',', ':'))


def checked_snapshot(path):
    raw=read_regular(path,MAX_BYTES)
    digest=read_regular(Path(str(path)+'.sha256'),128).decode('ascii').strip()
    if not HASH.fullmatch(digest) or checksum(raw)!=digest:
        raise ValueError('Core snapshot checksum mismatch')
    obj=load_json(raw)
    if not isinstance(obj,dict) or type(obj.get('version')) is not int or obj['version'] not in (1,2,3,4) or not isinstance(obj.get('accounts'),dict):
        raise ValueError('Invalid Core snapshot')
    return raw,obj


def verify(source, candidate, web_dir):
    source=Path(source); candidate=Path(candidate); web_dir=Path(web_dir)
    if candidate.is_symlink() or not candidate.is_dir() or web_dir.is_symlink() or not web_dir.is_dir():
        raise ValueError('Expected existing, separate offline candidate and Web directories')
    if (source.parent/'local-web-state').exists() or (source.parent/'local-web-state').is_symlink():
        raise ValueError('Existing or interrupted Core web security state needs manual recovery')
    original,old=checked_snapshot(source)
    updated,new=checked_snapshot(candidate/'data.json')
    manifest=load_json(read_regular(candidate/'candidate-manifest.json',4096))
    keys={'format','source_sha256','candidate_sha256','new_ids','registered_accounts','installation'}
    if not isinstance(manifest,dict) or set(manifest)!=keys or manifest.get('format')!='chrdk-web-identity-candidate-1' or manifest.get('installation')!='NOT-INSTALLED':
        raise ValueError('Invalid candidate manifest')
    if manifest['source_sha256']!=checksum(original) or manifest['candidate_sha256']!=checksum(updated):
        raise ValueError('Candidate does not match this source')
    if set(old)!=set(new) or set(old['accounts'])!=set(new['accounts']):
        raise ValueError('Candidate changed Core structure')
    if not same_json({k:v for k,v in old.items() if k!='accounts'}, {k:v for k,v in new.items() if k!='accounts'}):
        raise ValueError('Candidate changed unrelated Core data')
    known,used=set(),set(); names={}; added=0
    for name, before in old['accounts'].items():
        after=new['accounts'][name]
        if not isinstance(name,str) or not NAME.fullmatch(name) or name!=name.lower() or not isinstance(before,dict) or not isinstance(after,dict):
            raise ValueError('Invalid account')
        password=before.get('passwordHash','')
        if not isinstance(password,str): raise ValueError('Invalid account')
        registered=bool(password.strip())
        if registered and (not isinstance(before.get('playerName'),str) or before['playerName'].lower()!=name or not NAME.fullmatch(before['playerName'])):
            raise ValueError('Invalid account name')
        prior=before.get('webAccountId','')
        if not registered:
            if prior not in ('',None) or not same_json(before,after): raise ValueError('Unregistered identity changed')
            continue
        ident=after.get('webAccountId')
        if not canonical_uuid(ident) or ident in used: raise ValueError('Invalid or duplicate identity')
        used.add(ident); names[ident]=name
        if prior:
            if prior!=ident or not same_json(before,after): raise ValueError('Existing account changed')
            known.add(ident)
        else:
            restored=dict(after)
            if 'webAccountId' in before: restored['webAccountId']=before['webAccountId']
            else: restored.pop('webAccountId',None)
            if not same_json(restored,before): raise ValueError('Candidate changed account data')
            added+=1
    if type(manifest['new_ids']) is not int or type(manifest['registered_accounts']) is not int or manifest['new_ids']!=added or manifest['registered_accounts']!=len(used):
        raise ValueError('Candidate manifest counts mismatch')
    community=web_dir/'community'
    if community.is_symlink(): raise ValueError('Unsafe community directory')
    feedback=0
    if community.exists():
        if not community.is_dir(): raise ValueError('Invalid community directory')
        marker=community/'community.initialized'; file=community/'community.json'
        if marker.exists() or marker.is_symlink():
            if read_regular(marker,128)!=b'CHRDK community storage 1\n': raise ValueError('Invalid community marker')
            if not file.exists(): raise ValueError('Community data missing')
        if file.exists() or file.is_symlink():
            obj=load_json(read_regular(file,4_000_000))
            if not isinstance(obj,dict) or type(obj.get('schema')) is not int or obj['schema'] not in (1,2,3,4,5) or not isinstance(obj.get('feedback'),list) or len(obj['feedback'])>2000:
                raise ValueError('Invalid community data')
            feedback=len(obj['feedback'])
            for ticket in obj['feedback']:
                if not isinstance(ticket,dict) or not isinstance(ticket.get('authorId'),str) or ticket['authorId'] not in known or not isinstance(ticket.get('author'),str) or ticket['author'].lower()!=names[ticket['authorId']]:
                    raise ValueError('Private ticket owner requires verified migration; automatic mapping refused')
    return {'registered_accounts':len(used),'new_ids':added,'existing_private_tickets':feedback}


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source',help='offline Core data.json and checksum')
    parser.add_argument('candidate',help='prepared candidate directory')
    parser.add_argument('web_dir',help='offline Web plugin data directory')
    args=parser.parse_args()
    try: result=verify(args.source,args.candidate,args.web_dir)
    except (OSError,ValueError,UnicodeError,json.JSONDecodeError) as error: parser.exit(1,f'Assessment refused: {error}\n')
    print('Offline candidate matches Core and known private-ticket owners; no files installed. '
          f"Accounts: {result['registered_accounts']}, new IDs: {result['new_ids']}, private tickets: {result['existing_private_tickets']}.")
    print('This does not validate all Web storage, prove server shutdown, or authorize deployment.')

if __name__=='__main__': main()
