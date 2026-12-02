#!/usr/bin/env python3
"""Verify an offline panel ZIP and a separately saved receipt; never extract or restore.

A receipt detects later byte changes; it does not prove completeness, source,
confidentiality, a stopped server, recency, or safety of any restore.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import sys
import unicodedata
import zipfile
import zlib

MAX_ENTRIES = 200_000
MAX_TOTAL = 256 * 1024**3
CHUNK = 1024 * 1024
FORMAT = 'chrdk-panel-zip-receipt-1'


def inspect(path: Path) -> dict:
    # One open descriptor across hashing and decompression; no extraction or write.
    if path.is_symlink() or not path.is_file():
        raise ValueError('Archive must be a regular, non-symlink file')
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        if not stat.S_ISREG(before.st_mode):
            raise ValueError('Archive must be a regular file')
        digest = hashlib.sha256()
        while chunk := stream.read(CHUNK):
            digest.update(chunk)
        stream.seek(0)
        count = 0
        total = 0
        names = set()
        with zipfile.ZipFile(stream) as archive:
            infos = archive.infolist()
            if not infos or len(infos) > MAX_ENTRIES:
                raise ValueError('ZIP entry count out of range')
            for info in infos:
                # zipfile normalizes backslashes on Windows and truncates NULs;
                # inspect the original central-directory name before normalization.
                name = info.orig_filename
                parts = name.rstrip('/').split('/')
                if (not name or name.startswith('/') or '\\' in name or ':' in name
                        or any(part in ('', '.', '..') for part in parts)
                        or any(ord(ch) < 32 for ch in name)):
                    raise ValueError('Invalid ZIP entry path')
                normalized = unicodedata.normalize('NFC', name.rstrip('/')).casefold()
                if normalized in names:
                    raise ValueError('Ambiguous ZIP entry names')
                names.add(normalized)
                mode = info.external_attr >> 16 if info.create_system == 3 else 0
                kind = stat.S_IFMT(mode)
                if kind not in (0, stat.S_IFREG, stat.S_IFDIR):
                    raise ValueError('ZIP contains a special file or symlink')
                if info.flag_bits & 1:
                    raise ValueError('Encrypted ZIP entries cannot be checked')
                if info.is_dir():
                    if kind == stat.S_IFREG or info.file_size != 0:
                        raise ValueError('Invalid directory entry')
                    continue
                if kind == stat.S_IFDIR:
                    raise ValueError('Invalid file entry')
                total += info.file_size
                if total > MAX_TOTAL:
                    raise ValueError('ZIP expanded size exceeds limit')
                read = 0
                with archive.open(info, 'r') as member:
                    while chunk := member.read(CHUNK):
                        read += len(chunk)
                        if read > info.file_size:
                            raise ValueError('ZIP entry size mismatch')
                if read != info.file_size:
                    raise ValueError('ZIP entry size mismatch')
                count += 1
        if count == 0:
            raise ValueError('ZIP contains no files')
        after = os.fstat(stream.fileno())
        if (before.st_size, before.st_mtime_ns, before.st_ctime_ns) != (after.st_size, after.st_mtime_ns, after.st_ctime_ns):
            raise ValueError('Archive changed during verification')
        return {'format': FORMAT, 'sha256': digest.hexdigest(), 'bytes': before.st_size,
                'files': count, 'expanded_bytes': total}


def _unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError('Duplicate receipt field')
        result[key] = value
    return result


def read_receipt(path: Path) -> dict:
    if path.is_symlink() or not path.is_file() or path.stat().st_size > 4096:
        raise ValueError('Receipt unavailable')
    with path.open('rb') as stream:
        raw = stream.read(4097)
    if len(raw) > 4096:
        raise ValueError('Receipt too large')
    obj = json.loads(raw, object_pairs_hook=_unique_object)
    if not isinstance(obj, dict) or set(obj) != {'format', 'sha256', 'bytes', 'files', 'expanded_bytes'}:
        raise ValueError('Invalid receipt')
    if obj['format'] != FORMAT or not isinstance(obj['sha256'], str) or not re.fullmatch('[0-9a-f]{64}', obj['sha256']):
        raise ValueError('Invalid receipt')
    if any(type(obj[k]) is not int or obj[k] < 0 for k in ('bytes', 'files', 'expanded_bytes')):
        raise ValueError('Invalid receipt')
    return obj


def seal(archive: Path, receipt: Path) -> dict:
    result = inspect(archive)
    data = (json.dumps(result, sort_keys=True, separators=(',', ':')) + '\n').encode('ascii')
    # Exclusive create: never replace an old receipt or follow a pre-existing link.
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, 'O_BINARY', 0)
    fd = os.open(receipt, flags, 0o600)
    # A partial receipt after an error is intentionally retained for review.
    with os.fdopen(fd, 'wb') as output:
        output.write(data)
        output.flush()
        os.fsync(output.fileno())
    return result


def verify(archive: Path, receipt: Path) -> dict:
    expected = read_receipt(receipt)
    actual = inspect(archive)
    if actual != expected:
        raise ValueError('Archive differs from receipt')
    return actual


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description='Offline ZIP check; does not extract or restore.')
    parser.add_argument('operation', choices=('seal', 'verify'))
    parser.add_argument('archive', type=Path)
    parser.add_argument('receipt', type=Path)
    args = parser.parse_args(argv)
    try:
        result = seal(args.archive, args.receipt) if args.operation == 'seal' else verify(args.archive, args.receipt)
    except (OSError, ValueError, zipfile.BadZipFile, NotImplementedError, EOFError, RuntimeError, zlib.error):
        # ZIP entry names can be sensitive. Do not print exception contents or paths.
        print('Verification failed; no restore was performed.', file=sys.stderr)
        return 1
    print('ZIP checked:', result['files'], 'files; SHA-256:', result['sha256'])
    print('This does not verify backup completeness, freshness, confidentiality, or restore safety.')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
