#!/usr/bin/env python3
"""Read-only comparison of one DailyRewards money source and one bank snapshot.

This limited tool does not validate all state, infer receipt units or snapshot
freshness, perform currency conversion or authorize migration. Both files must
be offline copies.
"""
import argparse
import json
import sys
import uuid
from audit_balances import _integer, _unique_pairs, _reject_constant, read_snapshot

SOURCE = 'daily-rewards-money'
MAX_LONG = 9_223_372_036_854_775_807


def _document(text):
    value = json.loads(text, object_pairs_hook=_unique_pairs, parse_constant=_reject_constant)
    # Reject every explicit epoch, including null: this tool only surveys
    # untagged legacy-shaped files, which still do NOT prove historic units.
    if not isinstance(value, dict) or 'currencyEpoch' in value:
        raise ValueError('invalid document or unsupported currency epoch')
    return value


def _uuid(value):
    if not isinstance(value, str):
        raise ValueError('invalid uuid')
    try:
        canonical = str(uuid.UUID(value))
    except (ValueError, AttributeError) as exc:
        raise ValueError('invalid uuid') from exc
    if value.lower() != canonical:
        raise ValueError('noncanonical uuid')
    return canonical


def _uuid_map(value):
    if not isinstance(value, dict):
        raise ValueError('invalid UUID map')
    result = {}
    for raw, data in value.items():
        key = _uuid(raw)
        if key in result:
            raise ValueError('duplicate UUID')
        result[key] = data
    return result


def compare(bank_text, daily_text):
    bank, daily = _document(bank_text), _document(daily_text)
    if _integer(bank.get('schema'), 10, 10) != 10 or _integer(daily.get('schema'), 2, 2) != 2:
        raise ValueError('unsupported schema')
    lineage = _uuid(daily.get('lineage'))
    if daily.get('moneyRegistered') is not True:
        raise ValueError('daily source is not registered')
    sources, receipts = bank.get('entitlementSources'), bank.get('entitlementCredits')
    if not isinstance(sources, dict) or not isinstance(receipts, dict) or _uuid(sources.get(SOURCE)) != lineage:
        raise ValueError('source mismatch')
    accounts = _uuid_map(bank.get('accounts'))
    players = _uuid_map(daily.get('players'))
    raw_totals = _uuid_map(daily.get('moneyMinor'))
    totals = {owner: _integer(total, 0, MAX_LONG) for owner, total in raw_totals.items()}
    if any(owner not in players for owner in totals):
        raise ValueError('source owner missing')
    paid = {}
    for name, row in receipts.items():
        if not isinstance(name, str):
            raise ValueError('invalid receipt key')
        if not name.startswith(SOURCE + ':'):
            continue
        key = _uuid(name[len(SOURCE) + 1:])
        if not isinstance(row, dict) or _uuid(row.get('owner')) != key or key not in accounts or key in paid:
            raise ValueError('invalid receipt owner')
        if _integer(row.get('base'), -1, -1) != -1:
            raise ValueError('unexpected legacy base')
        paid[key] = _integer(row.get('credited'), 0, MAX_LONG)
    pending_legacy = daily.get('pending')
    if not isinstance(pending_legacy, dict):
        raise ValueError('invalid legacy pending')
    pending_legacy = _uuid_map(pending_legacy)
    uncertain_legacy = 0
    for row in pending_legacy.values():
        if not isinstance(row, dict) or type(row.get('executing')) is not bool:
            raise ValueError('invalid legacy phase')
        uncertain_legacy += int(row['executing'])
    # schema 10's Entitlement.credited has no per-receipt unit marker. Even
    # base=-1 and the matching source/lineage do not rule out legacy whole-unit
    # writes or a partial restore. Never subtract or compare numeric amounts.
    receipt_owners, journal_owners = set(paid), set(totals)
    return {
        'status': 'LIMITED_COMPARISON_ONLY_NOT_MIGRATION_APPROVAL',
        'journal_money_owners': len(totals),
        'bank_money_receipts': len(paid),
        'bank_receipts_without_source_owner': len(receipt_owners - journal_owners),
        'journal_owners_with_receipt': len(journal_owners & receipt_owners),
        'journal_owners_without_receipt': len(journal_owners - receipt_owners),
        'receipt_units': 'UNPROVEN',
        'receipt_amount_comparison': 'NOT_PERFORMED',
        # Keep old fields explicitly unavailable, not misleading numeric zero.
        'journal_behind_bank_receipts': None,
        'journal_total_old_diamond_hundredths': None,
        'bank_paid_old_diamond_hundredths': None,
        'potentially_unpaid_old_diamond_hundredths': None,
        'legacy_pending_count': len(pending_legacy),
        'legacy_executing_count': uncertain_legacy,
    }


def main():
    parser = argparse.ArgumentParser(description='Ограниченная сверка офлайн-снимков bank.json и daily-data.json; без записи.')
    parser.add_argument('--bank-snapshot', required=True)
    parser.add_argument('--daily-snapshot', required=True)
    args = parser.parse_args()
    try:
        report = compare(read_snapshot(args.bank_snapshot), read_snapshot(args.daily_snapshot))
    except (OSError, ValueError, UnicodeError, RecursionError):
        print('Снимки недоступны или не подходят для безопасной ограниченной сверки. Данные не менялись.', file=sys.stderr)
        return 2
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
