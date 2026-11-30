import subprocess
import sys
import unittest
from pathlib import Path

from purpur_smoke import assess


class PurpurSmokeTest(unittest.TestCase):
    def test_requires_ready_and_every_plugin(self):
        expected={'CHRDK_Core','CHRDK_Skills','CHRDK_Fishing'}
        logs=['[INFO]: [CHRDK_Core] Enabling CHRDK_Core v1\n',
              '[INFO]: [CHRDK_Skills] Enabling CHRDK_Skills v1\n',
              '[INFO]: [CHRDK_Fishing] Enabling CHRDK_Fishing v1\n',
              '[INFO]: Done (12.34s)! For help, type "help"\n']
        self.assertEqual([],assess(logs,expected))
        self.assertTrue(any('CHRDK_Fishing' in x for x in assess(logs[:-2]+logs[-1:],expected)))
        self.assertIn('server did not reach Done',assess(logs[:-1],expected))

    def test_early_disable_and_enable_errors_are_failure(self):
        log=['[INFO]: [CHRDK_Fishing] Enabling CHRDK_Fishing v1',
             '[INFO]: Done (3.2s)!', '[INFO]: [CHRDK_Fishing] Disabling CHRDK_Fishing v1']
        self.assertTrue(any('disabled before stop' in x for x in assess(log,{'CHRDK_Fishing'})))
        self.assertTrue(any('loading/enabling error' in x for x in assess(log+['Error occurred while enabling other plugin'],{'CHRDK_Fishing'})))

    def test_ansi_colour_does_not_hide_enable_or_disable(self):
        log=['\x1b[32m[INFO]: [CHRDK_Core] Enabling CHRDK_Core v1\x1b[0m', '[INFO]: Done (1.0s)!']
        self.assertEqual([],assess(log,{'CHRDK_Core'}))
        log.append('\x1b[31m[INFO]: [CHRDK_Core] Disabling CHRDK_Core v1\x1b[0m')
        self.assertTrue(assess(log,{'CHRDK_Core'}))

    def test_no_eula_no_server_or_log_access(self):
        script=Path(__file__).with_name('purpur_smoke.py')
        result=subprocess.run([sys.executable,str(script),'--server-jar','missing-server.jar',
             '--plugins','missing-plugins','--version','2.0.26-rc.64','--logs','missing-logs'],
             capture_output=True,text=True)
        self.assertNotEqual(0,result.returncode)
        self.assertIn('EULA acceptance is required',result.stderr)
        self.assertFalse(Path('missing-logs').exists())


if __name__=='__main__': unittest.main()
