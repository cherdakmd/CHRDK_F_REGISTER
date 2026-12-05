"""Packaging rehearsals must never be confused with production releases."""
from pathlib import Path
import json
import tempfile
import unittest
from zipfile import ZipFile

from prepare_combined_candidate import prepare
from verify_fishing_bundle import JARS


class CandidateTest(unittest.TestCase):
    VERSION = '2.0.26-rc.64'
    COMMIT = 'a' * 40

    def setUp(self):
        tmp = tempfile.TemporaryDirectory(); self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        (self.root / 'settings.gradle').write_text("include 'skills'\n")
        (self.root / 'gradle.properties').write_text('archives_base_name=chrdk-core\n')
        (self.root / 'skills').mkdir()
        (self.root / 'skills/build.gradle').write_text("archivesName = 'chrdk-skills'\n")
        for module, prefix, plugin, kind in [('core','chrdk-core','CHRDK_Core','core'),
                                           ('skills','chrdk-skills','CHRDK_Skills','skills'),
                                           ('fishing','chrdk-fishing','CHRDK_Fishing','fishing')]:
            base = self.root / ('src/main/resources' if module == 'core' else f'{module}/src/main/resources')
            base.mkdir(parents=True, exist_ok=True)
            if module != 'fishing': (base / 'plugin.yml').write_text(f'name: {plugin}\n')
            folder = self.root / ('build/libs' if module == 'core' else f'{module}/build/libs')
            folder.mkdir(parents=True, exist_ok=True)
            with ZipFile(folder / f'{prefix}-{self.VERSION}.jar', 'w') as z:
                descriptor = f"name: {plugin}\nversion: {self.VERSION}\napi-version: '26.3'\n"
                if module == 'fishing': descriptor += 'depend: [CHRDK_Core, CHRDK_Skills]\n'
                z.writestr('plugin.yml', descriptor)
                for entry in JARS[kind][2]: z.writestr(entry, b'test')
        self.output = self.root / 'out'

    def test_verified_rehearsal_contains_only_expected_plugins_and_warns(self):
        archive = prepare(self.root,self.output,self.VERSION,self.COMMIT)
        manifest=json.loads((self.output/'manifest.json').read_text())
        self.assertEqual('experimental-not-release',manifest['kind'])
        self.assertEqual('not-included-not-ready',manifest['forum'])
        self.assertEqual(self.COMMIT,manifest['commit'])
        self.assertEqual(3,len(manifest['plugins']))
        with ZipFile(archive) as z:
            self.assertEqual(4,len(z.namelist()))
            self.assertIn('НЕ РЕЛИЗ',z.read('ОБНОВЛЕНИЕ.txt').decode())
            self.assertFalse(any('web' in x or 'vk-' in x for x in z.namelist()))
        with self.assertRaises(ValueError): prepare(self.root,self.output,self.VERSION,self.COMMIT)

    def test_independent_profile_is_not_required_or_packaged(self):
        (self.root/'settings.gradle').write_text("include 'skills'\ninclude 'profile'\n")
        profile = self.root/'profile/build/libs'
        profile.mkdir(parents=True)
        # Even an equal-version bridge must not leak into the rehearsal archive.
        with ZipFile(profile/f'chrdk-profile-{self.VERSION}.jar', 'w') as z:
            z.writestr('plugin.yml', f'name: ChrdkProfileBridge\nversion: {self.VERSION}\n')
        archive = prepare(self.root,self.output,self.VERSION,self.COMMIT)
        with ZipFile(archive) as z:
            self.assertEqual(4,len(z.namelist()))
            self.assertFalse(any('profile' in name for name in z.namelist()))
        self.assertEqual(3,len(json.loads((self.output/'manifest.json').read_text())['plugins']))

    def test_stable_bad_sha_and_missing_module_are_rejected_without_output(self):
        for version, sha in [('2.0.26',self.COMMIT),(self.VERSION,'bad')]:
            with self.assertRaises(ValueError): prepare(self.root,self.output,version,sha)
        (self.root / 'skills/build/libs' / f'chrdk-skills-{self.VERSION}.jar').unlink()
        with self.assertRaises(ValueError): prepare(self.root,self.output,self.VERSION,self.COMMIT)
        self.assertFalse(self.output.exists())

    def test_incompatible_or_shaded_fishing_never_publishes_output(self):
        jar=self.root/'fishing/build/libs'/f'chrdk-fishing-{self.VERSION}.jar'
        with ZipFile(jar,'a') as z: z.writestr('ru/cherdakmd/chrdkskills/FishingCatchBonus.class',b'wrong')
        with self.assertRaises(ValueError): prepare(self.root,self.output,self.VERSION,self.COMMIT)
        self.assertFalse(self.output.exists())

    def test_removed_module_cannot_enter_candidate(self):
        (self.root/'settings.gradle').write_text("include 'skills'\ninclude 'vk'\n")
        with self.assertRaises(ValueError): prepare(self.root,self.output,self.VERSION,self.COMMIT)
        self.assertFalse(self.output.exists())


if __name__ == '__main__': unittest.main()
