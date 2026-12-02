"""Synthetic-only coordination experiment, not a migration tool or deployment procedure."""
import multiprocessing
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from guarded_server_launch import MARKER, acquire_lease
from rehearse_install_recovery import FILES, GUARD, make_fixture, prepare_and_install, recover, write_atomic, fsync_dir

SCRIPT=Path(__file__).with_name('guarded_server_launch.py').resolve()


def synthetic_interrupted_migration(server_dir, ready, proceed):
    """All paths and contents are disposable test fixtures, never real server data."""
    server=Path(server_dir); fixture=server/'fixture-data'
    with acquire_lease(server) as lease:
        lease.require_clear()
        # This additional marker models a gate shared with the test launcher.
        # It is established before even the toy transaction can start.
        write_atomic(server/'plugins'/MARKER,b'SYNTHETIC-ONLY\n')
        def interrupt(event):
            if event=='guard:durable':
                ready.set()
                if not proceed.wait(10): os._exit(88)
            if event=='target-1:durable': os._exit(87)
        prepare_and_install(fixture,interrupt)
        os._exit(89)  # The test should always interrupt before reaching here.


def synthetic_recovery(server):
    """The toy recovery does not establish production integrity or authorization."""
    marker=server/'plugins'/MARKER
    with acquire_lease(server) as lease:
        lease.check_paths()
        if marker.is_symlink() or not marker.is_file() or marker.read_bytes()!=b'SYNTHETIC-ONLY\n':
            raise ValueError('Synthetic gate missing or damaged')
        result=recover(server/'fixture-data')
        if result!='rolled-back':
            raise ValueError('Expected interrupted synthetic transaction')
        # Only the toy test removes its own marker, after successful toy recovery.
        marker.unlink(); fsync_dir(marker.parent)
        return result


@unittest.skipUnless(os.name=='posix','Experimental guard requires POSIX')
class LeaseRecoveryRehearsalTest(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        self.root=Path(self.tmp.name); (self.root/'plugins').mkdir(mode=0o700)
        self.fixture=self.root/'fixture-data'; self.fixture.mkdir(mode=0o700); make_fixture(self.fixture)
        self.old=tuple((self.fixture/name).read_bytes() for name in FILES)

    def launch(self):
        return subprocess.run([sys.executable,str(SCRIPT),'--experimental',str(self.root),'--',
                               sys.executable,'-c','from pathlib import Path; Path("ran").write_text("bad")'],
                              capture_output=True,text=True,timeout=10)

    def interrupt_install(self):
        ctx=multiprocessing.get_context('fork'); ready=ctx.Event(); proceed=ctx.Event()
        process=ctx.Process(target=synthetic_interrupted_migration,args=(str(self.root),ready,proceed)); process.start()
        try:
            self.assertTrue(ready.wait(10),'Synthetic migration did not reach its guard')
            self.assertTrue((self.root/'plugins'/MARKER).exists())
            with self.assertRaisesRegex(ValueError,'holds'):
                with acquire_lease(self.root): pass
            denied=self.launch(); self.assertNotEqual(0,denied.returncode); self.assertFalse((self.root/'ran').exists())
            with self.assertRaisesRegex(ValueError,'holds'): synthetic_recovery(self.root)
            proceed.set(); process.join(10)
            self.assertFalse(process.is_alive(),'Synthetic migration did not exit')
            self.assertEqual(87,process.exitcode)
        finally:
            if process.is_alive(): process.kill(); process.join(5)
        self.assertTrue((self.fixture/GUARD).exists())
        self.assertNotEqual(self.old,tuple((self.fixture/name).read_bytes() for name in FILES))
        denied=self.launch(); self.assertNotEqual(0,denied.returncode)
        self.assertIn('marker',denied.stderr); self.assertFalse((self.root/'ran').exists())

    def test_cooperating_launcher_blocks_during_transaction_and_until_recovery(self):
        self.interrupt_install()
        self.assertEqual('rolled-back',synthetic_recovery(self.root))
        self.assertEqual(self.old,tuple((self.fixture/name).read_bytes() for name in FILES))
        self.assertFalse((self.root/'plugins'/MARKER).exists())
        allowed=self.launch(); self.assertEqual(0,allowed.returncode,allowed.stderr)
        self.assertTrue((self.root/'ran').exists())

    def test_damaged_backup_leaves_launcher_blocked_and_does_not_restore(self):
        self.interrupt_install()
        (self.fixture/'rehearsal-transaction'/'old-1').write_bytes(b'damaged')
        before=tuple((self.fixture/name).read_bytes() for name in FILES)
        with self.assertRaisesRegex(ValueError,'damaged'): synthetic_recovery(self.root)
        self.assertEqual(before,tuple((self.fixture/name).read_bytes() for name in FILES))
        self.assertTrue((self.root/'plugins'/MARKER).exists())
        self.assertTrue((self.fixture/GUARD).exists())
        denied=self.launch(); self.assertNotEqual(0,denied.returncode)
        self.assertFalse((self.root/'ran').exists())


if __name__=='__main__': unittest.main()
