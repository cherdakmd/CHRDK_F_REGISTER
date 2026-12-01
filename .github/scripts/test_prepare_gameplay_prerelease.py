import json
from pathlib import Path
import tempfile
import unittest
import zipfile

from prepare_gameplay_prerelease import prepare


class GameplayPrereleaseTest(unittest.TestCase):
    def test_gameplay_only_and_fail_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp); out=root/'output'
            (root/'settings.gradle').write_text("include 'skills'\n")
            (root/'gradle.properties').write_text('archives_base_name=chrdk-core\n')
            for module,name,archive in [('core','CHRDK_Core','chrdk-core'),('skills','CHRDK_Skills','chrdk-skills')]:
                src=root/('src/main/resources' if module=='core' else f'{module}/src/main/resources')
                src.mkdir(parents=True); (src/'plugin.yml').write_text(f'name: {name}\n')
                if module!='core': (root/module/'build.gradle').write_text(f"archivesName = '{archive}'\n")
                libs=root/('build/libs' if module=='core' else f'{module}/build/libs'); libs.mkdir(parents=True)
                with zipfile.ZipFile(libs/(archive+'-2.0.26-rc.64.jar'),'w') as jar:
                    jar.writestr('plugin.yml',f"name: {name}\nversion: '2.0.26-rc.64'\n")
            result=prepare(root,out,'a'*40)
            with zipfile.ZipFile(result) as packed:
                self.assertEqual(set(packed.namelist()),{'chrdk-core-2.0.26-rc.64.jar','chrdk-skills-2.0.26-rc.64.jar','ОБНОВЛЕНИЕ.txt'})
            manifest=json.loads((out/'manifest.json').read_text())
            self.assertEqual(manifest['excluded'],['CHRDK_Fishing','CHRDK_Web','CHRDK_VK'])
            self.assertEqual(manifest['kind'],'gameplay-prerelease')
            with self.assertRaises(ValueError): prepare(root,out,'a'*40)
            with self.assertRaises(ValueError): prepare(root,root/'out2','not-a-sha')
            (root/'settings.gradle').write_text("include 'skills'\ninclude 'fishing'\n")
            with self.assertRaises(ValueError): prepare(root,root/'out3','a'*40)


if __name__=='__main__': unittest.main()
