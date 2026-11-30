#!/usr/bin/env python3
"""Prepare only the static page and script for the existing read-only REG.RU site."""
from pathlib import Path
import argparse
import tempfile
import zipfile
from build_reg_hosting import build


def build_update(destination: Path) -> None:
    with tempfile.TemporaryDirectory() as folder:
        full=Path(folder)/'full.zip'
        build(full)
        with zipfile.ZipFile(full) as archive:
            contents={name: archive.read(name) for name in ('index.html','app.js')}
    destination.parent.mkdir(parents=True,exist_ok=True)
    with zipfile.ZipFile(destination,'w',zipfile.ZIP_DEFLATED,compresslevel=9) as archive:
        for name,data in sorted(contents.items()):
            info=zipfile.ZipInfo(name,(2020,1,1,0,0,0))
            info.compress_type=zipfile.ZIP_DEFLATED
            info.external_attr=0o100644 << 16
            archive.writestr(info,data)

if __name__ == '__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--output',type=Path,required=True)
    build_update(parser.parse_args().output)
