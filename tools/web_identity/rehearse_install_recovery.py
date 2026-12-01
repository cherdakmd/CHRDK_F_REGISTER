#!/usr/bin/env python3
"""Synthetic-only filesystem transaction rehearsal; NOT an installer.

The command takes no paths and creates/discards its own temporary test data.
The gate modeled here is NOT connected to either real plugin. Nothing in this
module authorizes installation or detects concurrent server processes.
"""
import hashlib
import json
import os
from pathlib import Path
import tempfile

from prepare_appeal_ids import read_regular
from verify_candidate import load_json

FILES = ('core/data.json', 'core/data.json.sha256', 'web/community.json')
FIXTURE = b'CHRDK-SYNTHETIC-REHEARSAL-ONLY-1\n'
GUARD = 'migration.blocked'


def digest(data): return hashlib.sha256(data).hexdigest()


def fsync_dir(path):
    fd=os.open(path,os.O_RDONLY)
    try: os.fsync(fd)
    finally: os.close(fd)


def write_atomic(path, data, hook=lambda _: None, event='write'):
    fd, temp=tempfile.mkstemp(prefix='.rehearsal-',dir=path.parent)
    try:
        with os.fdopen(fd,'wb') as stream:
            os.fchmod(stream.fileno(),0o600)
            stream.write(data); stream.flush(); os.fsync(stream.fileno())
        hook(event+':staged')
        os.replace(temp,path)
        hook(event+':renamed')
        fsync_dir(path.parent)
        hook(event+':durable')
    finally:
        if os.path.exists(temp): os.unlink(temp)


def make_fixture(root):
    """Create fixed synthetic data only in a newly created empty directory."""
    root=Path(root)
    if root.is_symlink() or not root.is_dir() or any(root.iterdir()):
        raise ValueError('Rehearsal requires a new empty temporary directory')
    for name in ('core','web'): (root/name).mkdir(mode=0o700)
    data=b'{"synthetic":"old Core"}\n'
    for path,content in ((root/'fixture',FIXTURE),(root/FILES[0],data),
                         (root/FILES[1],digest(data).encode()),
                         (root/FILES[2],b'{"synthetic":"old Web"}\n')):
        write_atomic(path,content)
    fsync_dir(root)


def assert_fixture(root):
    root=Path(root)
    if root.is_symlink() or not root.is_dir(): raise ValueError('Not a synthetic rehearsal')
    try: marker=read_regular(root/'fixture',100)
    except OSError as error: raise ValueError('Not a synthetic rehearsal') from error
    if marker!=FIXTURE: raise ValueError('Not a synthetic rehearsal')
    for name in ('core','web'):
        if (root/name).is_symlink() or not (root/name).is_dir(): raise ValueError('Invalid rehearsal directory')


def proposed():
    data=b'{"synthetic":"new Core"}\n'
    return (data,digest(data).encode(),b'{"synthetic":"new Web"}\n')


def prepare_and_install(root, hook=lambda _: None, updates=None):
    """Model installation under an imaginary stop/start gate, never for servers."""
    root=Path(root); assert_fixture(root)
    if (root/GUARD).exists() or (root/GUARD).is_symlink(): raise ValueError('Existing rehearsal guard requires recovery')
    txn=root/'rehearsal-transaction'; txn.mkdir(mode=0o700)
    fsync_dir(root); hook('transaction:created')
    old=[read_regular(root/name,4_000_000) for name in FILES]; new=proposed() if updates is None else tuple(updates)
    if len(new)!=len(FILES) or not all(isinstance(value,bytes) and len(value)<=4_000_000 for value in new):
        raise ValueError('Invalid synthetic candidate')
    if old[1]!=digest(old[0]).encode() or new[1]!=digest(new[0]).encode():
        raise ValueError('Synthetic Core checksum mismatch')
    entries=[]
    for index,(before,after) in enumerate(zip(old,new)):
        write_atomic(txn/f'old-{index}',before,hook,f'backup-{index}')
        write_atomic(txn/f'new-{index}',after,hook,f'candidate-{index}')
        entries.append({'old':digest(before),'new':digest(after)})
    journal=json.dumps({'format':'synthetic-transaction-1','entries':entries},sort_keys=True,separators=(',',':')).encode()
    write_atomic(txn/'journal.json',journal,hook,'journal')
    # Guard becomes durable BEFORE any target can be replaced.
    guard=('SYNTHETIC-GUARD-1\n'+digest(journal)+'\n').encode()
    write_atomic(root/GUARD,guard,hook,'guard')
    for index,name in enumerate(FILES):
        if read_regular(root/name,4_000_000)!=old[index]: raise ValueError('Source changed during rehearsal')
        write_atomic(root/name,new[index],hook,f'target-{index}')
    if any(read_regular(root/name,4_000_000)!=new[i] for i,name in enumerate(FILES)):
        raise ValueError('Synthetic target verification failed')
    write_atomic(txn/'committed',('SYNTHETIC-COMMITTED-1\n'+digest(journal)+'\n').encode(),hook,'commit')
    os.unlink(root/GUARD); hook('unguard:removed'); fsync_dir(root); hook('unguard:durable')


def recover(root, hook=lambda _: None):
    """Rollback uncommitted replacements or finish a fully committed synthetic batch."""
    root=Path(root); assert_fixture(root); txn=root/'rehearsal-transaction'; guard=root/GUARD
    if not guard.exists() and not guard.is_symlink():
        # No changes can have started before the guard is present; absent gate is
        # only interpreted by the test harness, not by a real plugin.
        return 'no-guard'
    if txn.is_symlink() or not txn.is_dir(): raise ValueError('Transaction metadata unavailable')
    journal=read_regular(txn/'journal.json',4096); g=read_regular(guard,128)
    if g!=('SYNTHETIC-GUARD-1\n'+digest(journal)+'\n').encode(): raise ValueError('Guard/journal mismatch')
    obj=load_json(journal)
    if not isinstance(obj,dict) or set(obj)!={'format','entries'} or obj['format']!='synthetic-transaction-1' or not isinstance(obj['entries'],list) or len(obj['entries'])!=len(FILES):
        raise ValueError('Invalid transaction journal')
    old=[]; new=[]; actual=[]
    for i,(name,entry) in enumerate(zip(FILES,obj['entries'])):
        if not isinstance(entry,dict) or set(entry)!={'old','new'}: raise ValueError('Invalid transaction entry')
        before=read_regular(txn/f'old-{i}',4_000_000); after=read_regular(txn/f'new-{i}',4_000_000)
        if digest(before)!=entry['old'] or digest(after)!=entry['new']: raise ValueError('Backup or candidate is damaged')
        value=read_regular(root/name,4_000_000)
        if value!=before and value!=after: raise ValueError('Unexpected target contents; manual review required')
        old.append(before); new.append(after); actual.append(value)
    commit=txn/'committed'
    if commit.exists() or commit.is_symlink():
        if read_regular(commit,128)!=('SYNTHETIC-COMMITTED-1\n'+digest(journal)+'\n').encode() or actual!=new:
            raise ValueError('Committed transaction is inconsistent')
        result='committed'
    else:
        for i,name in enumerate(FILES):
            if actual[i]!=old[i]: write_atomic(root/name,old[i],hook,f'restore-{i}')
        if any(read_regular(root/name,4_000_000)!=old[i] for i,name in enumerate(FILES)):
            raise ValueError('Restore verification failed')
        result='rolled-back'
    os.unlink(guard); hook('recovery-unguard:removed'); fsync_dir(root); hook('recovery-unguard:durable')
    return result


def main():
    # No command-line path or input: only an auto-deleted synthetic fixture.
    import sys
    if len(sys.argv)!=1: raise SystemExit('This synthetic rehearsal takes no arguments')
    with tempfile.TemporaryDirectory(prefix='chrdk-migration-rehearsal-') as temp:
        root=Path(temp); make_fixture(root); prepare_and_install(root)
        assert recover(root)=='no-guard'
    print('Synthetic transaction rehearsal complete. No server files accessed or installed.')

if __name__=='__main__': main()
