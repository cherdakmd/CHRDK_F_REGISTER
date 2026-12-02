import contextlib
import io
from pathlib import Path
import stat
import tempfile
import unittest
import zipfile

import verify_panel_zip as tool


class PanelZipTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.archive = self.root / 'backup.zip'
        self.receipt = self.root / 'receipt.json'

    def make_zip(self, files=None):
        if files is None:
            files = {'plugins/CHRDK_Core/data.json': b'synthetic core',
                     'plugins/CHRDK_Web/community/community.json': b'synthetic forum'}
        with zipfile.ZipFile(self.archive, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
            for name, data in files.items():
                archive.writestr(name, data)

    def test_seal_and_verify_never_extract(self):
        self.make_zip()
        sealed = tool.seal(self.archive, self.receipt)
        self.assertEqual(2, sealed['files'])
        self.assertEqual(sealed, tool.verify(self.archive, self.receipt))
        self.assertEqual({'backup.zip', 'receipt.json'}, {p.name for p in self.root.iterdir()})
        self.assertNotIn('synthetic', self.receipt.read_text())
        self.assertNotIn('CHRDK_Core', self.receipt.read_text())
        with self.assertRaises(FileExistsError):
            tool.seal(self.archive, self.receipt)

    def test_changed_or_damaged_zip_fails(self):
        self.make_zip()
        tool.seal(self.archive, self.receipt)
        self.make_zip({'plugins/CHRDK_Core/data.json': b'new synthetic state'})
        with self.assertRaises(ValueError):
            tool.verify(self.archive, self.receipt)
        self.archive.write_bytes(b'not a zip')
        with self.assertRaises(zipfile.BadZipFile):
            tool.verify(self.archive, self.receipt)

    def test_bad_crc_fails_before_receipt(self):
        with zipfile.ZipFile(self.archive, 'w', compression=zipfile.ZIP_STORED) as archive:
            archive.writestr('file', b'synthetic data')
        data = self.archive.read_bytes().replace(b'synthetic data', b'Synthetic data', 1)
        self.archive.write_bytes(data)
        with self.assertRaises(zipfile.BadZipFile):
            tool.seal(self.archive, self.receipt)
        self.assertFalse(self.receipt.exists())

    def test_unsafe_and_case_colliding_paths_rejected(self):
        for files in ({'../escape': b'x'}, {'C:/foo': b'x'},
                      {'Folder/X': b'x', 'folder/x': b'y'}, {'a//b': b'x'}):
            with self.subTest(files=files):
                self.make_zip(files)
                with self.assertRaises(ValueError):
                    tool.inspect(self.archive)

    def test_zip_raw_backslash_path_rejected_on_all_platforms(self):
        # zipfile.writestr normalizes backslashes on Windows; change both ZIP
        # headers after creation to exercise the actual non-portable input.
        self.make_zip({'a/b': b'x'})
        raw = self.archive.read_bytes()
        self.assertEqual(2, raw.count(b'a/b'))
        self.archive.write_bytes(raw.replace(b'a/b', b'a\\b'))
        with self.assertRaises(ValueError):
            tool.inspect(self.archive)

    def test_zip_symlink_rejected_without_extraction(self):
        link = zipfile.ZipInfo('link')
        link.create_system = 3
        link.external_attr = (stat.S_IFLNK | 0o777) << 16
        with zipfile.ZipFile(self.archive, 'w') as archive:
            archive.writestr(link, '/etc/passwd')
        with self.assertRaises(ValueError):
            tool.inspect(self.archive)

    def test_empty_and_directory_only_are_rejected(self):
        for files in ({}, {'folder/': b''}):
            self.make_zip(files)
            with self.assertRaises(ValueError):
                tool.inspect(self.archive)

    def test_invalid_or_oversized_receipt_is_rejected(self):
        self.make_zip()
        for value in ('{}', '{"format":1,"format":2}', 'x'*4097):
            self.receipt.write_text(value)
            with self.assertRaises(ValueError):
                tool.verify(self.archive, self.receipt)

    def test_symlink_receipt_is_never_overwritten(self):
        self.make_zip()
        target = self.root / 'other'; target.write_text('do not replace')
        try:
            self.receipt.symlink_to(target)
        except (OSError, NotImplementedError):
            self.skipTest('OS does not support symlink creation')
        with self.assertRaises(FileExistsError):
            tool.seal(self.archive, self.receipt)
        with self.assertRaises(ValueError):
            tool.verify(self.archive, self.receipt)
        self.assertEqual('do not replace', target.read_text())

    def test_cli_does_not_print_sensitive_zip_entry_or_error(self):
        self.make_zip({'../PRIVATE_ACCOUNT': b'secret'})
        stderr = io.StringIO()
        with contextlib.redirect_stderr(stderr):
            self.assertEqual(1, tool.main(['seal', str(self.archive), str(self.receipt)]))
        self.assertNotIn('PRIVATE_ACCOUNT', stderr.getvalue())
        self.assertFalse(self.receipt.exists())


if __name__ == '__main__':
    unittest.main()
