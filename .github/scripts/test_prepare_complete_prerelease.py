import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

from prepare_complete_prerelease import prepare


def fakejar(name,version):
    data=io.BytesIO()
    with zipfile.ZipFile(data,'w') as jar: jar.writestr('plugin.yml',f"name: {name}\nversion: '{version}'\n")
    return data.getvalue()

class CompletePrereleaseTest(unittest.TestCase):
    def test_contains_old_fishing_new_web_and_gameplay_without_vk(self):
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp); out=root/'out'; (root/'settings.gradle').write_text("include 'skills'\n")
            (root/'gradle.properties').write_text('archives_base_name=chrdk-core\n')
            for module,name,base in [('core','CHRDK_Core','chrdk-core'),('skills','CHRDK_Skills','chrdk-skills')]:
                src=root/('src/main/resources' if module=='core' else f'{module}/src/main/resources'); src.mkdir(parents=True)
                (src/'plugin.yml').write_text(f'name: {name}\n')
                if module!='core': (root/module/'build.gradle').write_text(f"archivesName = '{base}'\n")
                libs=root/('build/libs' if module=='core' else f'{module}/build/libs'); libs.mkdir(parents=True)
                (libs/(base+'-2.0.26-rc.64.jar')).write_bytes(fakejar(name,'2.0.26-rc.64'))
            fish=fakejar('CHRDK_Fishing','2.0.26-rc.63'); bundle=root/'bundle.zip'
            with zipfile.ZipFile(bundle,'w') as z: z.writestr('plugins/chrdk-fishing-2.0.26-rc.63.jar',fish)
            web=root/'web.jar'; web.write_bytes(fakejar('CHRDK_Web','0.3.4-dev'))
            with patch('mixed_bundle_diagnostic.BUNDLE_SHA256',hashlib.sha256(bundle.read_bytes()).hexdigest()), patch('prepare_complete_prerelease.FISHING_SHA',hashlib.sha256(fish).hexdigest()):
                result=prepare(root,out,'a'*40,bundle,web)
                with zipfile.ZipFile(result) as z:
                    names=set(z.namelist()); self.assertIn('chrdk-web-0.3.4-dev.jar',names)
                    self.assertEqual(z.read('chrdk-fishing-2.0.26-rc.63.jar'),fish)
                    self.assertFalse(any('vk' in n.lower() for n in names))
                manifest=json.loads((out/'manifest.json').read_text())
                self.assertEqual(manifest['fishing'],'unchanged-published-rc63')
                self.assertEqual(manifest['excluded'],['CHRDK_VK'])
                with self.assertRaises(ValueError): prepare(root,out,'a'*40,bundle,web)
                web.write_bytes(fakejar('CHRDK_Web','wrong'))
                with self.assertRaises(ValueError): prepare(root,root/'out2','a'*40,bundle,web)

if __name__=='__main__': unittest.main()
