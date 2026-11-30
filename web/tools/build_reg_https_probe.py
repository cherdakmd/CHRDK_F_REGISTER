#!/usr/bin/env python3
"""Package the separate public-only HTTPS bridge without replacing the current site."""
import argparse
from pathlib import Path
import zipfile

ROOT=Path(__file__).resolve().parents[2]

def build(destination: Path) -> None:
    source=ROOT/'web/reg-hosting/api-https.php'
    destination.parent.mkdir(parents=True,exist_ok=True)
    info=zipfile.ZipInfo('api-https.php',(2020,1,1,0,0,0))
    info.compress_type=zipfile.ZIP_DEFLATED
    info.external_attr=0o100644 << 16
    with zipfile.ZipFile(destination,'w',zipfile.ZIP_DEFLATED,compresslevel=9) as archive:
        archive.writestr(info,source.read_bytes())

if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--output',type=Path,required=True)
    build(parser.parse_args().output)
