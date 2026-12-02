"""Package safety and reproducibility without real credentials."""
import importlib.util
from pathlib import Path
import tempfile
import unittest
import zipfile

ROOT=Path(__file__).resolve().parents[3]
spec=importlib.util.spec_from_file_location('secure_builder',ROOT/'web/tools/build_secure_connection_package.py')
builder=importlib.util.module_from_spec(spec); spec.loader.exec_module(builder)

class SecureConnectionPackageTest(unittest.TestCase):
    def fixture(self, root):
        setup=root/'setup.zip'; jar=root/'web.jar'
        with zipfile.ZipFile(setup,'w') as z:
            for name in ('CHRDK-web-setup/START.bat','CHRDK-web-setup/runtime/bin/keytool.exe',
                         'CHRDK-web-setup/classes/ru/cherdakmd/chrdkweb/setup/WebCredentialSetup.class'):
                z.writestr(name,b'disposable')
        with zipfile.ZipFile(jar,'w') as z:
            z.writestr('plugin.yml','name: CHRDK_Web')
            z.writestr('config.yml','# disabled by default\nproxy-read-only:\n  enabled: false\n')
            z.writestr('ru/cherdakmd/chrdkweb/WebPlugin.class',b'fixture')
        return setup,jar
    def test_explicit_safe_inputs_and_deterministic_package(self):
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp); setup,jar=self.fixture(root); a=root/'a.zip'; b=root/'b.zip'
            builder.build(a,setup,jar); builder.build(b,setup,jar)
            self.assertEqual(a.read_bytes(),b.read_bytes())
            with zipfile.ZipFile(a) as z:
                self.assertEqual(set(z.namelist()),{'README-RU.txt','setup-Windows-x64.zip','server/chrdk-web-0.3.4-dev.jar','server/config.yml','website/api-secure-test.php'})
                php=z.read('website/api-secure-test.php').decode()
                self.assertIn('const PUBLIC_BRIDGE_MTLS = true;',php)
                self.assertIn("const UPSTREAM = 'https://web-api.chrdk.space:18566';",php)
                cfg=z.read('server/config.yml').decode()
                for expected in ('host: \'0.0.0.0\'','port: 18566','public-read-only: true',
                                 "hostname: 'web-api.chrdk.space'",'proxy-read-only:\n  enabled: true',
                                 'local-core-test:\n  enabled: false','  proxy-enabled: false'):
                    self.assertIn(expected,cfg)
    def test_refuses_packaged_secrets(self):
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp); setup,jar=self.fixture(root)
            with zipfile.ZipFile(setup,'a') as z: z.writestr('secret.key','no')
            with self.assertRaises(ValueError): builder.build(root/'out.zip',setup,jar)
