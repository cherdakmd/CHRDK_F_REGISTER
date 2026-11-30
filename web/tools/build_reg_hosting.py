#!/usr/bin/env python3
"""Build the separate, public-read-only shared-hosting preview; never publish it."""
from pathlib import Path
import argparse
import zipfile

ROOT = Path(__file__).resolve().parents[2]
SITE = ROOT / 'web/src/main/resources/site'

def build(destination: Path) -> None:
    script = (SITE / 'app.js').read_text(encoding='utf-8')
    substitutions = {"fetch('/api/news',": "fetch('/api.php?route=news',",
                     "fetch('/api/forum?' +": "fetch('/api.php?route=forum&' +",
                     "fetch('/api/chat',": "fetch('/api.php?route=chat',"}
    for old, new in substitutions.items():
        if script.count(old) != 1:
            raise ValueError(f'Unexpected frontend source: {old}')
        script = script.replace(old, new)
    files = {name: (SITE / name).read_bytes() for name in ('index.html','style.css','hero.png')}
    files['app.js'] = script.encode('utf-8')
    files['api.php'] = (ROOT / 'web/reg-hosting/api.php').read_bytes()
    files['README.txt'] = (ROOT / 'web/reg-hosting/README.txt').read_bytes()
    destination.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(destination, 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for name, data in sorted(files.items()):
            info = zipfile.ZipInfo(name, (2020,1,1,0,0,0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = 0o100644 << 16
            archive.writestr(info, data)

if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    build(args.output)
    print(args.output)
