#!/usr/bin/env python3
"""Package the redesigned public read-only frontend, never credentials or PHP configuration.

This alone cannot enable live chat, login or forum writes; it must not be deployed
without checking the existing HTTPS bridge and backing up the current web root.
"""
from pathlib import Path
import argparse
import tempfile
import zipfile
from build_reg_https_frontend import build as build_https_switch

ROOT = Path(__file__).resolve().parents[2]
SITE = ROOT / 'web/src/main/resources/site'

def build(output: Path) -> None:
    with tempfile.TemporaryDirectory(prefix='chrdk-static-') as directory:
        switch=Path(directory)/'switch.zip'
        build_https_switch(switch)
        with zipfile.ZipFile(switch) as archive:
            files={name: archive.read(name) for name in ('index.html','app.js')}
    files.update({name:(SITE/name).read_bytes() for name in ('style.css','hero.png')})
    output.parent.mkdir(parents=True,exist_ok=True)
    with zipfile.ZipFile(output,'w',zipfile.ZIP_DEFLATED,compresslevel=9) as archive:
        for name,data in sorted(files.items()):
            info=zipfile.ZipInfo(name,(2020,1,1,0,0,0))
            info.compress_type=zipfile.ZIP_DEFLATED
            info.external_attr=0o100644 << 16
            archive.writestr(info,data)

if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--output',type=Path,required=True)
    build(parser.parse_args().output)
