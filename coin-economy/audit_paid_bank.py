#!/usr/bin/env python3
"""Conservative snapshot comparison, never an authoritative bank or recovery decision.

Read three deliberately selected, offline copies of one paid-actions source and
its bank. Does not output identities or infer the unit of a bank receipt.
"""
import argparse
import json
import sys

from audit_balances import _integer, read_snapshot
from audit_daily_receipts import _uuid, _uuid_map
from audit_paid_actions import MAX_LONG, _document, census


def compare(bank_text, action_text, charge_text):
    # Existing census rejects bad basic source/intent fields and currency markers.
    result = census(action_text, charge_text)
    bank, actions, charge = _document(bank_text), _document(action_text), _document(charge_text)
    _integer(bank.get('schema'), 10, 10)
    sources, credits = bank.get('entitlementSources'), bank.get('entitlementCredits')
    settlements, witnesses = bank.get('chargeSettlements'), bank.get('chargeWitnesses')
    if not all(isinstance(x, dict) for x in (sources, credits, settlements, witnesses)):
        raise ValueError('missing bank tables')
    accounts = _uuid_map(bank.get('accounts'))
    if any(not isinstance(row, dict) for row in accounts.values()):
        raise ValueError('invalid bank account')
    source = charge['source']
    source_lineage = _uuid(actions['lineage'])
    journal_lineage = _uuid(charge['lineage'])
    registered = sources.get(source)
    if source not in sources:
        source_state = 'BANK_SOURCE_ABSENT'
        if source in settlements or any(k.startswith(source + ':') for k in credits):
            raise ValueError('bank rows without source')
    elif _uuid(registered) != source_lineage:
        source_state = 'BANK_SOURCE_LINEAGE_DIFFERS'
    elif journal_lineage != source_lineage:
        source_state = 'JOURNAL_LINEAGE_DIFFERS'
    elif not actions['registered']:
        source_state = 'LOCAL_SOURCE_NOT_REGISTERED'
    else:
        source_state = 'MATCHING_IDENTITIES_ONLY'

    result.pop('bank_and_inventory_not_examined')
    result.update({
        'bank_source_observation': source_state,
        'bank_cursor_vs_charge_journal': 'NOT_COMPARED',
        'pending_vs_latest_bank_sequence': 'NOT_COMPARED',
        'refund_owners_with_receipt': None,
        'refund_owners_without_receipt': None,
        'receipts_without_refund_owner': None,
        'receipts_with_nonnegative_base': None,
        'refund_amount_comparison': 'NOT_PERFORMED_RECEIPT_UNITS_UNPROVEN',
        'bank_entire_file_and_inventory_not_validated': True,
        'receipt_payloads_and_witnesses_not_validated': True,
    })
    if source_state != 'MATCHING_IDENTITIES_ONLY':
        return result

    refunds = _uuid_map(actions['refunds'])
    receipt_owners = set()
    nonnegative_base = 0
    for key, receipt in credits.items():
        if not key.startswith(source + ':'):
            continue
        raw_owner = key[len(source) + 1:]
        owner = _uuid(raw_owner)
        if raw_owner != owner or owner in receipt_owners or not isinstance(receipt, dict):
            raise ValueError('invalid receipt key')
        if _uuid(receipt.get('owner')) != owner or owner not in accounts:
            raise ValueError('invalid receipt owner')
        _integer(receipt.get('credited'), 0, MAX_LONG)
        base = _integer(receipt.get('base'), -1, 1_000_000_000)
        nonnegative_base += int(base >= 0)
        receipt_owners.add(owner)
    refund_owners = set(refunds)
    result['refund_owners_with_receipt'] = len(refund_owners & receipt_owners)
    result['refund_owners_without_receipt'] = len(refund_owners - receipt_owners)
    result['receipts_without_refund_owner'] = len(receipt_owners - refund_owners)
    result['receipts_with_nonnegative_base'] = nonnegative_base

    last = settlements.get(source)
    if source in settlements:
        if not isinstance(last, dict) or last.get('source') != source or _uuid(last.get('lineage')) != source_lineage:
            raise ValueError('invalid bank cursor identity')
        _uuid(last.get('transaction'))
        if _uuid(last.get('payer')) not in accounts:
            raise ValueError('bank cursor payer without account')
        bank_sequence = _integer(last.get('sequence'), 1, MAX_LONG - 1)
    else:
        bank_sequence = 0
    local = result['charge_sequence']
    result['bank_cursor_vs_charge_journal'] = (
        'SAME_SEQUENCE' if bank_sequence == local else
        'BANK_BEHIND' if bank_sequence < local else
        'BANK_ONE_AHEAD' if bank_sequence == local + 1 else 'BANK_FAR_AHEAD'
    )
    if result['charge_pending']:
        pending_sequence = charge['pending']['payment']['sequence']
        result['pending_vs_latest_bank_sequence'] = (
            'SAME_SEQUENCE_ONLY' if bank_sequence == pending_sequence else
            'BANK_BEHIND_PENDING' if bank_sequence < pending_sequence else 'BANK_AHEAD_OF_PENDING'
        )
    else:
        result['pending_vs_latest_bank_sequence'] = 'NO_PENDING'
    return result


def main():
    parser = argparse.ArgumentParser(description='Ограниченная сверка трёх офлайн-копий; без записи.')
    parser.add_argument('--bank-snapshot', required=True)
    parser.add_argument('--actions-snapshot', required=True)
    parser.add_argument('--charge-snapshot', required=True)
    args = parser.parse_args()
    try:
        report = compare(read_snapshot(args.bank_snapshot), read_snapshot(args.actions_snapshot),
                         read_snapshot(args.charge_snapshot))
    except (OSError, ValueError, UnicodeError, RecursionError):
        print('Снимки недоступны или не подходят для ограниченной сверки. Данные не менялись.', file=sys.stderr)
        return 2
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
