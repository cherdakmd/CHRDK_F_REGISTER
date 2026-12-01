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


def assess_community(obj, known, names, ticket_owner_check=None):
    """Check every identity-bearing field understood by CommunityStore schemas 1-5.

    This is deliberately conservative, not a substitute for the Java store's
    complete validation or evidence of snapshot provenance.
    """
    def record(value, allowed):
        if not isinstance(value, dict) or not set(value).issubset(allowed):
            raise ValueError('Unsupported community record')
        return value

    def entries(value, limit):
        if not isinstance(value, list) or len(value) > limit:
            raise ValueError('Invalid community collection')
        return value

    def identity(value, id_field, name_field=None):
        ident=value.get(id_field)
        if not isinstance(ident,str) or ident not in known:
            raise ValueError('Community identity requires verified migration; automatic mapping refused')
        if name_field is not None:
            name=value.get(name_field)
            if not isinstance(name,str) or not NAME.fullmatch(name) or name.lower()!=names[ident]:
                raise ValueError('Community identity name requires verified migration')

    def author(value, allowed):
        record(value,allowed)
        identity(value,'authorId','author')

    def absent_or_empty(value, key):
        if key in value and value[key] is not None and value[key] != []:
            raise ValueError('Unexpected data in legacy community schema')

    record(obj,{'schema','topics','feedback','social','moderation','feedbackModeration'})
    schema=obj.get('schema')
    if type(schema) is not int or schema not in (1,2,3,4,5):
        raise ValueError('Unsupported community schema')
    if schema < 5 and obj.get('feedbackModeration') is not None:
        raise ValueError('Unexpected feedback audit in legacy community schema')
    if schema < 4 and obj.get('moderation') is not None:
        raise ValueError('Unexpected moderation audit in legacy community schema')
    if schema < 3 and obj.get('social') is not None:
        raise ValueError('Unexpected social data in legacy community schema')
    topics=entries(obj.get('topics'),2000); feedback=entries(obj.get('feedback'),2000)
    counts={'topics':len(topics),'replies':0,'existing_private_tickets':len(feedback),
            'ticket_messages':0,'likes':0,'subscriptions':0,'notifications':0,
            'moderation_events':0,'feedback_moderation_events':0}
    for topic in topics:
        author(topic,{'id','authorId','author','title','body','createdAt','replies','category','closed','pinned'})
        if schema == 1 and any(topic.get(key) is not None for key in ('category','closed','pinned')):
            raise ValueError('Unexpected topic data in legacy community schema')
        for reply in entries(topic.get('replies'),100):
            author(reply,{'id','authorId','author','body','createdAt'}); counts['replies']+=1
    for ticket in feedback:
        record(ticket,{'id','authorId','author','body','createdAt','status','messages'})
        if ticket_owner_check is None: identity(ticket,'authorId','author')
        else: ticket_owner_check(ticket, identity)
        if schema == 1:
            if ticket.get('status') is not None: raise ValueError('Unexpected ticket status in legacy community schema')
            absent_or_empty(ticket,'messages')
        else:
            for message in entries(ticket.get('messages'),100):
                author(message,{'id','authorId','author','body','createdAt'}); counts['ticket_messages']+=1
    if schema >= 3:
        social=record(obj.get('social'),{'likes','subscriptions','notifications'})
        for field,limit,target in (('likes',20000,'targetId'),('subscriptions',10000,'topicId'),('notifications',5000,'topicId')):
            for item in entries(social.get(field),limit):
                allowed={'accountId',target}
                if field=='notifications': allowed |= {'id','replyId','createdAt','read'}
                record(item,allowed); identity(item,'accountId'); counts[field]+=1
    for key,field in (('moderation','moderation_events'),('feedbackModeration','feedback_moderation_events')):
        if schema < (4 if key=='moderation' else 5): continue
        for event in entries(obj.get(key),5000):
            allowed=({'id','moderatorId','moderator','action','topicId','replyId','createdAt','category','closed','pinned'}
                     if key=='moderation' else {'id','moderatorId','moderator','action','ticketId','messageId','createdAt','status'})
            record(event,allowed); identity(event,'moderatorId','moderator'); counts[field]+=1
    return counts


def assess_core(source, candidate):
    source=Path(source); candidate=Path(candidate)
    if candidate.is_symlink() or not candidate.is_dir():
        raise ValueError('Expected existing offline candidate directory')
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
        if prior is not None and not isinstance(prior,str): raise ValueError('Invalid existing account identity')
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
    return {'registered_accounts':len(used),'new_ids':added}, known, used, names


def verify(source, candidate, web_dir):
    web_dir=Path(web_dir)
    if web_dir.is_symlink() or not web_dir.is_dir():
        raise ValueError('Expected offline Web directory')
    core,known,used,names=assess_core(source,candidate)
    community=web_dir/'community'
    if community.is_symlink(): raise ValueError('Unsafe community directory')
    counts={'topics':0,'replies':0,'existing_private_tickets':0,'ticket_messages':0,
            'likes':0,'subscriptions':0,'notifications':0,'moderation_events':0,'feedback_moderation_events':0}
    community_present=False
    if community.exists():
        if not community.is_dir(): raise ValueError('Invalid community directory')
        marker=community/'community.initialized'; file=community/'community.json'
        if marker.exists() or marker.is_symlink():
            if read_regular(marker,128)!=b'CHRDK community storage 1\n': raise ValueError('Invalid community marker')
            if not file.exists(): raise ValueError('Community data missing')
        if file.exists() or file.is_symlink():
            obj=load_json(read_regular(file,4_000_000))
            counts=assess_community(obj,known,names)
            community_present=True
    return {**core,'community_present':community_present,**counts}



def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source',help='offline Core data.json and checksum')
    parser.add_argument('candidate',help='prepared candidate directory')
    parser.add_argument('web_dir',help='offline Web plugin data directory')
    args=parser.parse_args()
    try: result=verify(args.source,args.candidate,args.web_dir)
    except (OSError,ValueError,UnicodeError,json.JSONDecodeError) as error: parser.exit(1,f'Assessment refused: {error}\n')
    print('Offline candidate and known community identity references assessed; no files installed.')
    print('Counts: '+', '.join(f'{key}={value}' for key,value in result.items()))
    if not result['community_present']:
        print('No community snapshot found; absence does not prove it never existed.')
    print('This does not validate all Web storage, prove snapshot provenance or shutdown, or authorize deployment.')

if __name__=='__main__': main()
