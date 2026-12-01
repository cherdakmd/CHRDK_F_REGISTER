import hashlib
import io
from pathlib import Path
import tempfile
import unittest
import zipfile
from extract_legacy_core import JAR,extract


def jar(version='2.0.26-rc.63'):
    out=io.BytesIO()
    with zipfile.ZipFile(out,'w') as archive:
        archive.writestr('plugin.yml',f"name: CHRDK_Core\nversion: '{version}'\n")
        archive.writestr('ru/cherdakmd/chrdkregister/RegistrationStore.class',b'test')
    return out.getvalue()

class ExtractLegacyCoreTest(unittest.TestCase):
    def test_hash_version_duplicate_and_no_overwrite(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder); source=root/'input.zip'; target=root/'output.jar'
            def write(data):
                with zipfile.ZipFile(source,'w') as archive: archive.writestr(JAR,data)
                return hashlib.sha256(source.read_bytes()).hexdigest()
            digest=write(jar()); extract(source,target,digest)
            with self.assertRaises(FileExistsError): extract(source,target,digest)
            target.unlink(); digest=write(jar('wrong'))
            with self.assertRaises(ValueError): extract(source,target,digest)
            with self.assertRaises(ValueError): extract(source,target,'0'*64)
            with zipfile.ZipFile(source,'w') as archive: archive.writestr('other.jar',jar())
            with self.assertRaises(ValueError): extract(source,target,hashlib.sha256(source.read_bytes()).hexdigest())
            self.assertFalse(target.exists())

if __name__=='__main__': unittest.main()
