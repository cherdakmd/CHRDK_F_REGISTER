#!/usr/bin/env python3
"""Build a reviewable Nameless 2.2.5 core compatibility candidate, never edit an installed site."""
import argparse
import hashlib
from pathlib import Path

ORIGINAL_SHA256 = 'ec54a8fa667754080e5ac1d807b7537570f5a159af64f56d4cab6c064cd0ffe2'
OLD_URL = '''            $url = self::getAvatarFromUUID($uuid, $size);
'''
NEW_URL = '''            $source = self::getActiveSource();
            $url = $source instanceof ChrdkSkinAvatarSource
                ? $source->getAvatarForUser($uuid, (int)($data->id ?? 0), self::getDefaultPerspective(), $size)
                : self::getAvatarFromUUID($uuid, $size);
'''
OLD = '''            if (self::validImageUrl($url)) {
                return $url;
            }
'''
NEW = '''            // A CHRDK URL was issued for a verified snapshot in this same request.
            // Never self-request it via HEAD: the image route has its own fallback.
            $source = self::getActiveSource();
            if (($source instanceof ChrdkSkinAvatarSource && $source->isIssuedUrl($url)) || self::validImageUrl($url)) {
                return $url;
            }
'''

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('original', type=Path)
    parser.add_argument('output', type=Path, help='new file outside an installed site')
    args = parser.parse_args()
    data = args.original.read_bytes()
    if hashlib.sha256(data).hexdigest() != ORIGINAL_SHA256:
        parser.error('Not the exact upstream NamelessMC 2.2.5 AvatarSource.php; refusing to patch')
    text = data.decode('utf-8')
    if text.count(OLD) != 1 or text.count(OLD_URL) != 1:
        parser.error('Unexpected upstream code')
    with args.output.open('x', encoding='utf-8', newline='\n') as f:
        f.write(text.replace(OLD_URL, NEW_URL).replace(OLD, NEW))
    print('Created candidate:', args.output)

if __name__ == '__main__':
    main()
