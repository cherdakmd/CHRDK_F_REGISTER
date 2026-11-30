#!/usr/bin/env python3
"""Create a minimal frontend switch to the independently deployed read-only TLS bridge."""
import argparse
from pathlib import Path
import tempfile
import zipfile
from build_reg_hosting import build as build_full


def build(destination: Path) -> None:
    with tempfile.TemporaryDirectory() as folder:
        full=Path(folder)/'full.zip'
        build_full(full)
        with zipfile.ZipFile(full) as archive:
            script=archive.read('app.js').decode('utf-8')
            index=archive.read('index.html')
    for route in ('news','forum&','chat'):
        old=f'/api.php?route={route}'
        if script.count(old)!=1: raise ValueError(f'Unexpected hosting route: {old}')
        script=script.replace(old,f'/api-https.php?route={route}')
    destination.parent.mkdir(parents=True,exist_ok=True)
    with zipfile.ZipFile(destination,'w',zipfile.ZIP_DEFLATED,compresslevel=9) as archive:
        for name,data in (('app.js',script.encode('utf-8')),('index.html',index)):
            info=zipfile.ZipInfo(name,(2020,1,1,0,0,0))
            info.compress_type=zipfile.ZIP_DEFLATED
            info.external_attr=0o100644 << 16
            archive.writestr(info,data)

if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--output',type=Path,required=True)
    build(parser.parse_args().output)
