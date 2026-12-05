#!/usr/bin/env python3
"""Read-only, limited balance census of an OFFLINE bank snapshot; never migrates data.

Not a BankStore validator: reports cannot authorize migration or detect stale copies,
missing journals, debt, pending transactions, or inconsistent external systems.
"""
import argparse
import json
import os
import stat
import sys
import uuid

MAX_BYTES = 32 * 1024 * 1024
OLD_WHOLE_LIMIT = 1_000_000_000
# Hypothetical target: 1 billion coins with hundredths. Actual target is undecided.
HYPOTHETICAL_TARGET_MINOR = 100_000_000_000


def _unique_pairs(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError('duplicate JSON key')
        result[key] = value
    return result


def _reject_constant(_):
    raise ValueError('invalid JSON number')


def _integer(value, low, high):
    if type(value) is not int or not low <= value <= high:
        raise ValueError('invalid numeric field')
    return value


def census(text):
    doc = json.loads(text, object_pairs_hook=_unique_pairs, parse_constant=_reject_constant)
    # All explicit epochs, even null/unknown, are outside this legacy census.
    # An absent marker is necessary but does not establish provenance or units.
    if not isinstance(doc, dict) or 'currencyEpoch' in doc:
        raise ValueError('unsupported root or currency epoch')
    schema = _integer(doc.get('schema'), 9, 10)
    accounts = doc.get('accounts')
    if not isinstance(accounts, dict):
        raise ValueError('invalid accounts')
    seen = set()
    missing_minor = 0
    above_hypothetical_limit = 0
    old_total_minor = 0
    highest_coin_minor = 0
    for owner, row in accounts.items():
        if not isinstance(owner, str) or not isinstance(row, dict):
            raise ValueError('invalid account')
        try:
            canonical = str(uuid.UUID(owner))
        except (ValueError, AttributeError) as exc:
            raise ValueError('invalid owner') from exc
        if owner.lower() != canonical or canonical in seen:
            raise ValueError('noncanonical or duplicate owner')
        seen.add(canonical)
        whole = _integer(row.get('balance'), 0, OLD_WHOLE_LIMIT)
        if 'minor' not in row:
            missing_minor += 1
        fraction = _integer(row.get('minor', 0), 0, 99)
        old_minor = whole * 100 + fraction
        # Old hundredths × 100 = new hundredths, exactly.
        new_minor = old_minor * 100
        old_total_minor += old_minor
        highest_coin_minor = max(highest_coin_minor, new_minor)
        if new_minor > HYPOTHETICAL_TARGET_MINOR:
            above_hypothetical_limit += 1
    return {
        'status': 'LIMITED_CENSUS_ONLY_NOT_MIGRATION_APPROVAL',
        'schema': schema,
        'accounts': len(seen),
        'accounts_without_minor_field_assumed_zero': missing_minor,
        'old_total_diamond_hundredths': old_total_minor,
        'new_total_coin_hundredths': old_total_minor * 100,
        'largest_balance_coin_hundredths': highest_coin_minor,
        'hypothetical_limit_coin_hundredths': HYPOTHETICAL_TARGET_MINOR,
        'accounts_above_hypothetical_limit': above_hypothetical_limit,
    }


def read_snapshot(path):
    # Do not follow a symlink or read a device; no writes, locks or backups.
    if not hasattr(os, 'O_NOFOLLOW') or not hasattr(os, 'O_NONBLOCK'):
        raise ValueError('safe no-follow nonblocking reading unsupported')
    # O_NONBLOCK prevents opening a FIFO from hanging before fstat can reject it.
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | getattr(os, 'O_CLOEXEC', 0))
    with os.fdopen(fd, 'rb') as stream:
        before = os.fstat(stream.fileno())
        if not stat.S_ISREG(before.st_mode) or before.st_size > MAX_BYTES:
            raise ValueError('invalid file')
        data = stream.read(MAX_BYTES + 1)
        after = os.fstat(stream.fileno())
        if len(data) > MAX_BYTES or len(data) != before.st_size or (before.st_size, before.st_mtime_ns, before.st_ctime_ns) != (after.st_size, after.st_mtime_ns, after.st_ctime_ns):
            raise ValueError('snapshot changed during read')
    return data.decode('utf-8')


def main():
    parser = argparse.ArgumentParser(description='Ограниченный подсчёт балансов в ОТКЛЮЧЁННОЙ копии bank.json; ничего не изменяет.')
    parser.add_argument('--offline-snapshot', required=True, help='Путь к уже имеющейся согласованной офлайн-копии bank.json')
    args = parser.parse_args()
    try:
        report = census(read_snapshot(args.offline_snapshot))
    except (OSError, ValueError, UnicodeError, RecursionError):
        print('Не удалось безопасно прочитать снимок или неподдерживаемый/некорректный формат. Данные не менялись.', file=sys.stderr)
        return 2
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
