#!/usr/bin/env python3
"""Prepare a separate Core snapshot with stable appeal IDs. Never modify a live server."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import uuid

MAX_BYTES = 64 * 1024 * 1024
NAME = re.compile(r'[A-Za-z0-9_]{1,16}\Z', re.ASCII)
HASH = re.compile(r'[0-9a-f]{64}\Z', re.ASCII)


def unique_object(pairs):
    value = {}
    for key, item in pairs:
        if key in value:
            raise ValueError('Duplicate JSON key')
        value[key] = item
    return value


def read_regular(path, limit):
    flags = os.O_RDONLY | getattr(os, 'O_NOFOLLOW', 0)
    fd = os.open(path, flags)
    try:
        import stat
        if not stat.S_ISREG(os.fstat(fd).st_mode):
            raise ValueError('Input is not a regular file')
        with os.fdopen(fd, 'rb', closefd=False) as handle:
            result = handle.read(limit + 1)
        if len(result) > limit:
            raise ValueError('Input too large')
        return result
    finally:
        os.close(fd)


def canonical_uuid(value):
    if not isinstance(value, str):
        return False
    try:
        parsed = uuid.UUID(value)
    except ValueError:
        return False
    return str(parsed) == value and parsed.version == 4


def prepare(source, output):
    source = Path(source).absolute()
    output = Path(output).absolute()
    # Do not write anywhere within the source's live plugin directory.
    source_parent = source.parent.resolve(strict=True)
    output_resolved = output.resolve(strict=False)
    if output_resolved == source_parent or source_parent in output_resolved.parents:
        raise ValueError('Output must be outside the source directory')
    raw = read_regular(source, MAX_BYTES)
    checksum = read_regular(Path(str(source) + '.sha256'), 128).decode('ascii').strip()
    if not HASH.fullmatch(checksum) or checksum != hashlib.sha256(raw).hexdigest():
        raise ValueError('Missing or incorrect source checksum')
    obj = json.loads(raw.decode('utf-8'), object_pairs_hook=unique_object,
                     parse_constant=lambda _: (_ for _ in ()).throw(ValueError('Invalid JSON number')))
    if not isinstance(obj, dict) or not isinstance(obj.get('accounts'), dict) or obj.get('version') not in (1, 2, 3, 4):
        raise ValueError('Invalid Core snapshot')
    accounts = obj['accounts']
    used = set()
    for key, account in accounts.items():
        if not isinstance(key, str) or not NAME.fullmatch(key) or key != key.lower() or not isinstance(account, dict):
            raise ValueError('Invalid account key')
        password = account.get('passwordHash', '')
        if not isinstance(password, str):
            raise ValueError('Invalid account credentials')
        if not password.strip():
            if account.get('webAccountId') not in (None, ''):
                raise ValueError('Unregistered account has an appeal ID')
            continue
        name = account.get('playerName')
        if not isinstance(name, str) or not NAME.fullmatch(name) or name.lower() != key:
            raise ValueError('Invalid account name')
        existing = account.get('webAccountId', '')
        if existing is not None and not isinstance(existing, str):
            raise ValueError('Invalid appeal ID')
        if existing:
            if not canonical_uuid(existing) or existing in used:
                raise ValueError('Invalid or duplicate appeal ID')
            used.add(existing)
    count = 0
    for account in accounts.values():
        if not account.get('passwordHash', '').strip() or account.get('webAccountId'):
            continue
        while True:
            new = str(uuid.uuid4())
            if new not in used:
                break
        used.add(new)
        account['webAccountId'] = new
        count += 1
    data = (json.dumps(obj, ensure_ascii=False, indent=2, allow_nan=False) + '\n').encode('utf-8')
    if len(data) > MAX_BYTES:
        raise ValueError('Output too large')
    # Must be a new directory: partial output never becomes a source of authority.
    output.mkdir(mode=0o700, parents=False, exist_ok=False)
    prepared_hash = hashlib.sha256(data).hexdigest()
    # The final manifest is a completion marker and a non-secret precondition for
    # an eventual offline install. It does not prove files came from a stopped
    # server, and is not an anti-rollback anchor.
    manifest = (json.dumps({'format': 'chrdk-web-identity-candidate-1',
                            'source_sha256': checksum, 'candidate_sha256': prepared_hash,
                            'new_ids': count, 'registered_accounts': len(used),
                            'installation': 'NOT-INSTALLED'}, sort_keys=True, indent=2) + '\n').encode('utf-8')
    for filename, content in (('data.json', data), ('data.json.sha256', prepared_hash.encode('ascii')),
                              ('candidate-manifest.json', manifest)):
        fd = os.open(output / filename, os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, 'O_NOFOLLOW', 0), 0o600)
        with os.fdopen(fd, 'wb') as handle:
            handle.write(content)
            handle.flush()
            os.fsync(handle.fileno())
    directory_fd = os.open(output, os.O_RDONLY)
    try:
        os.fsync(directory_fd)
    finally:
        os.close(directory_fd)
    parent_fd = os.open(output.parent, os.O_RDONLY)
    try:
        os.fsync(parent_fd)
    finally:
        os.close(parent_fd)
    return count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', help='offline copy of Core data.json, with data.json.sha256 beside it')
    parser.add_argument('output', help='new directory outside the source folder')
    args = parser.parse_args()
    try:
        count = prepare(args.source, args.output)
    except (OSError, ValueError, UnicodeError, json.JSONDecodeError) as error:
        parser.exit(1, f'Migration refused: {error}\n')
    print(f'Prepared {count} account IDs in a separate snapshot. Not installed or enabled.')


if __name__ == '__main__':
    main()
