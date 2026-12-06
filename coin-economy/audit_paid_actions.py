#!/usr/bin/env python3
"""Limited read-only census of one paid-actions source and its charge journal.

Use only deliberately chosen, quiescent offline copies. This is not the Java
loader, a bank reconciliation, integrity validation, or migration approval.
It does not print identifiers, payloads, embedded domain data, or paths.
"""
import argparse
import json
import re
import sys

from audit_balances import _integer, _reject_constant, _unique_pairs, read_snapshot
from audit_daily_receipts import _uuid, _uuid_map

MAX_LONG = 9_223_372_036_854_775_807


def _document(text):
    value = json.loads(text, object_pairs_hook=_unique_pairs, parse_constant=_reject_constant)
    if not isinstance(value, dict) or 'currencyEpoch' in value:
        raise ValueError('unsupported document')
    return value


def census(action_text, charge_text):
    actions_doc, charge = _document(action_text), _document(charge_text)
    schema = _integer(actions_doc.get('schema'), 1, 2)
    lineage = _uuid(actions_doc.get('lineage'))
    if type(actions_doc.get('registered')) is not bool or type(actions_doc.get('valuesInitialized')) is not bool:
        raise ValueError('invalid source flags')
    values = actions_doc.get('values')
    if not isinstance(values, dict) or any(not isinstance(v, str) for v in values.values()):
        raise ValueError('invalid source values')
    actions, refunds = _uuid_map(actions_doc.get('actions')), _uuid_map(actions_doc.get('refunds'))
    resolutions = actions_doc.get('resolutions')
    if not isinstance(resolutions, list) or len(resolutions) > 100:
        raise ValueError('invalid resolution list')
    if not actions_doc['registered'] and (actions or refunds or resolutions):
        raise ValueError('unregistered obligations')

    ready = executing = 0
    for key, action in actions.items():
        if not isinstance(action, dict) or _uuid(action.get('id')) != key:
            raise ValueError('invalid action')
        _uuid(action.get('payer')); _uuid(action.get('actor'))
        _integer(action.get('price'), 1, 100_000_000 if schema == 2 else 1_000_000)
        kind, payload, phase = action.get('kind'), action.get('payload'), action.get('phase')
        if not isinstance(kind, str) or not re.fullmatch(r'[a-z-]{1,32}', kind) or not isinstance(payload, str):
            raise ValueError('invalid action data')
        if phase == 'READY':
            ready += 1
        elif phase == 'EXECUTING':
            executing += 1
        else:
            raise ValueError('invalid action phase')
    for value in refunds.values():
        _integer(value, 1, MAX_LONG)

    _integer(charge.get('schema'), 1, 1)
    charge_lineage = _uuid(charge.get('lineage'))
    source = charge.get('source')
    if not isinstance(source, str) or not re.fullmatch(r'[a-z][a-z0-9-]{0,47}', source):
        raise ValueError('invalid source')
    sequence = _integer(charge.get('sequence'), 0, MAX_LONG - 1)
    pending = charge.get('pending')
    pending_cash = pending_minor = None
    if pending is not None:
        if not isinstance(pending, dict) or not isinstance(pending.get('payment'), dict):
            raise ValueError('invalid pending charge')
        payment = pending['payment']
        if payment.get('source') != source or _uuid(payment.get('lineage')) != charge_lineage:
            raise ValueError('pending source mismatch')
        if _integer(payment.get('sequence'), 1, MAX_LONG - 1) != sequence + 1:
            raise ValueError('pending sequence mismatch')
        _uuid(payment.get('transaction')); _uuid(payment.get('payer'))
        minor = payment.get('minor', False)
        if type(minor) is not bool:
            raise ValueError('invalid pending units')
        price = _integer(payment.get('price'), 1, 100_000_000 if minor else 1_000_000)
        debit = _integer(payment.get('debit'), 0, price)
        cash = _integer(payment.get('cash'), 0, MAX_LONG)
        change = _integer(payment.get('change'), 0, cash)
        if debit + cash - change != price:
            raise ValueError('invalid charge arithmetic')
        pending_cash, pending_minor = cash > 0, minor

    return {
        'status': 'LIMITED_CENSUS_ONLY_NOT_MIGRATION_APPROVAL',
        'report_version': 2,
        'action_schema': schema,
        # A legacy parser would interpret schema 1/2 differently, but an
        # untagged copy cannot establish its actual currency, units or origin.
        'action_amount_units': 'UNPROVEN',
        'source_registered': actions_doc['registered'],
        'lineage_matches_between_these_two_files': lineage == charge_lineage,
        'ready_action_count': ready,
        'ready_action_price_total': None,
        'executing_action_count_unknown_outcome': executing,
        'executing_action_price_total': None,
        'refund_owner_count': len(refunds),
        'cumulative_refund_total_not_unpaid': None,
        'manual_resolution_count_not_validated': len(resolutions),
        'charge_sequence': sequence,
        'charge_pending': pending is not None,
        'pending_charge_uses_cash_items': pending_cash,
        # This flag is a syntactic observation, not proof of denomination.
        'pending_charge_uses_minor_units': pending_minor,
        'pending_charge_amount_units': 'UNPROVEN' if pending is not None else None,
        'domain_values_not_examined': True,
        'bank_and_inventory_not_examined': True,
    }


def main():
    parser = argparse.ArgumentParser(description='Ограниченная сводка двух офлайн-копий платных действий; без записи.')
    parser.add_argument('--actions-snapshot', required=True)
    parser.add_argument('--charge-snapshot', required=True)
    args = parser.parse_args()
    try:
        report = census(read_snapshot(args.actions_snapshot), read_snapshot(args.charge_snapshot))
    except (OSError, ValueError, UnicodeError, RecursionError):
        print('Снимки недоступны или не подходят для ограниченной сводки. Данные не менялись.', file=sys.stderr)
        return 2
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
