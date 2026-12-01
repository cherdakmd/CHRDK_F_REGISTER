"""Extract ONLY the pinned historical Core JAR for synthetic compatibility tests."""
import hashlib
import io
from pathlib import Path
import re
import sys
import zipfile

BUNDLE_SHA256='81dbe171d6c2b9a30aaa3eac78b09ea684ba04d09c65221e95cb19a85534d03d'
JAR='plugins/chrdk-core-2.0.26-rc.63.jar'


def extract(bundle,output,expected=BUNDLE_SHA256):
    bundle,output=Path(bundle),Path(output)
    if bundle.is_symlink() or not bundle.is_file() or bundle.stat().st_size>100_000_000:
        raise ValueError('Invalid historical bundle')
    if hashlib.sha256(bundle.read_bytes()).hexdigest()!=expected: raise ValueError('Historical bundle hash mismatch')
    with zipfile.ZipFile(bundle) as archive:
        matches=[entry for entry in archive.infolist() if entry.filename==JAR]
        if len(matches)!=1 or matches[0].file_size>30_000_000: raise ValueError('Expected exactly one historical Core JAR')
        raw=archive.read(matches[0])
    with zipfile.ZipFile(io.BytesIO(raw)) as jar:
        if jar.namelist().count('plugin.yml')!=1 or 'ru/cherdakmd/chrdkregister/RegistrationStore.class' not in jar.namelist():
            raise ValueError('Historical Core JAR missing expected files')
        plugin=jar.read('plugin.yml').decode('utf-8')
        if not re.search(r'(?m)^name:\s*CHRDK_Core\s*$',plugin) or not re.search(r"(?m)^version:\s*['\"]?2\.0\.26-rc\.63['\"]?\s*$",plugin):
            raise ValueError('Historical Core JAR version mismatch')
    with output.open('xb') as handle: handle.write(raw)
    return hashlib.sha256(raw).hexdigest()


if __name__=='__main__':
    if len(sys.argv)!=3: raise SystemExit('Expected pinned bundle and new output path')
    print('Synthetic compatibility reference Core SHA-256:',extract(sys.argv[1],sys.argv[2]))
