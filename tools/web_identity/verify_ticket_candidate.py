#!/usr/bin/env python3
"""Recompute and compare a synthetic Web ticket candidate, without installation.

The review document is an unverified assertion, not proof of ownership or a
permit to deploy; Core/Web provenance and server shutdown are not established.
"""
import argparse
import json
from pathlib import Path
from prepare_appeal_ids import read_regular
from prepare_ticket_reassignment import build_candidate


def verify(source, candidate, web, review, result):
    result=Path(result)
    if result.is_symlink() or not result.is_dir(): raise ValueError('Invalid test candidate directory')
    expected,manifest,count=build_candidate(source,candidate,web,review)
    if read_regular(result/'community.json',4_000_000)!=expected:
        raise ValueError('Web candidate differs from recomputed review')
    if read_regular(result/'candidate-manifest.json',4096)!=manifest:
        raise ValueError('Web candidate manifest differs from recomputed review')
    return count


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source'); parser.add_argument('candidate'); parser.add_argument('web')
    parser.add_argument('review'); parser.add_argument('result')
    args=parser.parse_args()
    try: count=verify(args.source,args.candidate,args.web,args.review,args.result)
    except (OSError,ValueError,UnicodeError,json.JSONDecodeError) as error: parser.exit(1,f'Verification refused: {error}\n')
    print(f'Recomputed {count} reviewed synthetic ticket changes; files match. Nothing installed.')
    print('This does not prove ownership, snapshot provenance, server shutdown, or permit deployment.')

if __name__=='__main__': main()
