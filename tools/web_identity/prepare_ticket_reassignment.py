#!/usr/bin/env python3
"""Prepare a NOT-INSTALLED community copy for explicitly reviewed test tickets.

This does not prove ownership, validate every CommunityStore invariant, or install
anything. Never use it as authorization to migrate a live server.
"""
import argparse
import copy
import json
import os
from pathlib import Path
import uuid

from prepare_appeal_ids import NAME, read_regular
from verify_candidate import assess_core, assess_community, checksum, load_json

NOTICE = 'REVIEWED-TEST-ONLY-NOT-INSTALLABLE'


def uuid_text(value):
    if not isinstance(value, str): return False
    try: return str(uuid.UUID(value)) == value
    except ValueError: return False


def build_candidate(source, candidate, web, approval_path):
    """Recompute exact test output from the inputs, without writing files."""
    source, candidate, web, approval_path = map(Path, (source, candidate, web, approval_path))
    if web.is_symlink() or not web.is_dir(): raise ValueError('Expected offline Web directory')
    community=web/'community'
    if community.is_symlink() or not community.is_dir(): raise ValueError('Community copy is missing or unsafe')
    marker=community/'community.initialized'
    if read_regular(marker,128)!=b'CHRDK community storage 1\n': raise ValueError('Invalid community marker')
    _,known,used,names=assess_core(source,candidate)
    original=read_regular(community/'community.json',4_000_000)
    snapshot=load_json(original)
    approval_raw=read_regular(approval_path,1_000_000)
    approval=load_json(approval_raw)
    keys={'format','review','source_community_sha256','source_core_sha256','candidate_core_sha256','tickets'}
    if not isinstance(approval,dict) or set(approval)!=keys or approval.get('format')!='chrdk-ticket-reassignment-test-1' or approval.get('review')!=NOTICE:
        raise ValueError('Invalid test review document')
    if (approval.get('source_community_sha256')!=checksum(original)
            or approval.get('source_core_sha256')!=checksum(read_regular(source,64*1024*1024))
            or approval.get('candidate_core_sha256')!=checksum(read_regular(candidate/'data.json',64*1024*1024))):
        raise ValueError('Review does not match all input snapshots')
    tickets=approval.get('tickets')
    if not isinstance(tickets,list) or not 1<=len(tickets)<=2000: raise ValueError('Invalid reviewed ticket list')
    approved={}; legacy_targets={}; target_legacy={}
    for entry in tickets:
        if not isinstance(entry,dict) or set(entry)!={'ticket_id','previous_author_id','new_account_id'}:
            raise ValueError('Invalid reviewed ticket')
        ticket, previous, target = (entry['ticket_id'],entry['previous_author_id'],entry['new_account_id'])
        if not all(uuid_text(v) for v in (ticket,previous,target)) or ticket in approved:
            raise ValueError('Invalid or duplicate reviewed ticket')
        if previous in used or target not in used or previous==target:
            raise ValueError('Conflicting reviewed identity')
        if (previous in legacy_targets and legacy_targets[previous]!=target) or (target in target_legacy and target_legacy[target]!=previous):
            raise ValueError('Ambiguous reviewed identities')
        legacy_targets[previous]=target; target_legacy[target]=previous
        approved[ticket]=(previous,target)
    seen=set(); matched=set()
    def ticket_owner(ticket, check_known):
        ident=ticket.get('id')
        if not uuid_text(ident) or ident in seen: raise ValueError('Invalid or duplicate ticket ID')
        seen.add(ident)
        if ident not in approved:
            check_known(ticket,'authorId','author')
            return
        previous,target=approved[ident]
        if ticket.get('authorId')!=previous:
            raise ValueError('Reviewed ticket does not match source')
        name=ticket.get('author')
        if not isinstance(name,str) or not NAME.fullmatch(name) or name.lower()!=names[target]:
            raise ValueError('Reviewed ticket name requires separate investigation')
        matched.add(ident)
    # Validate all other identity references with original, previously established IDs.
    # Only the explicit ticket-owner slots receive the special review treatment.
    assess_community(snapshot,known,names,ticket_owner)
    if matched!=set(approved): raise ValueError('Reviewed ticket missing from source')
    updated=copy.deepcopy(snapshot)
    for ticket in updated['feedback']:
        if ticket['id'] in approved: ticket['authorId']=approved[ticket['id']][1]
    # Updated ticket owners may be new candidate IDs. Other references were already
    # checked against the original known set before this broader assessment.
    assess_community(updated,known | {target for _,target in approved.values()},names)
    data=(json.dumps(updated,ensure_ascii=False,indent=2,allow_nan=False)+'\n').encode('utf-8')
    if len(data)>4_000_000: raise ValueError('Community output too large')
    manifest={'format':'chrdk-ticket-reassignment-test-candidate-1','installation':'NOT-INSTALLED',
              'source_community_sha256':checksum(original),'candidate_community_sha256':checksum(data),
              'source_core_sha256':approval['source_core_sha256'],'candidate_core_sha256':approval['candidate_core_sha256'],
              'review_sha256':checksum(approval_raw),'reassigned_tickets':len(matched)}
    manifest_raw=(json.dumps(manifest,sort_keys=True,indent=2)+'\n').encode('utf-8')
    return data, manifest_raw, len(matched)


def prepare(source, candidate, web, approval_path, output):
    source, candidate, web, approval_path, output = map(Path, (source, candidate, web, approval_path, output))
    # Output must be distinct from all copied plugin/candidate directories.
    destination=output.resolve(strict=False)
    for parent in (source.parent, candidate, web):
        protected=parent.resolve(strict=True)
        if destination==protected or protected in destination.parents:
            raise ValueError('Output must be outside all input directories')
    data,manifest_raw,count=build_candidate(source,candidate,web,approval_path)
    output.mkdir(mode=0o700,parents=False,exist_ok=False)
    for name,content in (('community.json',data),('candidate-manifest.json',manifest_raw)):
        fd=os.open(output/name,os.O_WRONLY|os.O_CREAT|os.O_EXCL|getattr(os,'O_NOFOLLOW',0),0o600)
        with os.fdopen(fd,'wb') as handle:
            handle.write(content); handle.flush(); os.fsync(handle.fileno())
    for directory in (output,output.parent):
        fd=os.open(directory,os.O_RDONLY)
        try: os.fsync(fd)
        finally: os.close(fd)
    return count


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source',help='offline Core data.json and checksum')
    parser.add_argument('candidate',help='offline Core identity candidate')
    parser.add_argument('web',help='offline Web plugin directory')
    parser.add_argument('review',help='explicit per-ticket test review JSON')
    parser.add_argument('output',help='new directory outside all input directories')
    args=parser.parse_args()
    try: count=prepare(args.source,args.candidate,args.web,args.review,args.output)
    except (OSError,ValueError,UnicodeError,json.JSONDecodeError) as error:
        parser.exit(1,f'Test preparation refused: {error}\n')
    print(f'Prepared {count} explicitly reviewed synthetic ticket owner changes in an isolated copy. NOT INSTALLED.')
    print('Review assertions do not prove ownership; this output does not authorize deployment.')

if __name__=='__main__': main()
