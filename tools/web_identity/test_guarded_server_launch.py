import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time
import unittest

from guarded_server_launch import LOCK, MARKER, acquire_lease

SCRIPT=Path(__file__).with_name('guarded_server_launch.py').resolve()


class GuardedServerLaunchTest(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        self.root=Path(self.tmp.name); self.plugins=self.root/'plugins'; self.plugins.mkdir(mode=0o700)
    def launch(self,*command):
        return subprocess.run([sys.executable,str(SCRIPT),'--experimental',str(self.root),'--',*command],
                              capture_output=True,text=True,timeout=10)
    def wait_for(self,path,process):
        deadline=time.monotonic()+10
        while time.monotonic()<deadline:
            if path.exists(): return
            if process.poll() is not None: self.fail('Synthetic child exited before startup')
            time.sleep(.02)
        self.fail('Synthetic child did not start')
    def test_launch_blocks_marker_before_executing_any_command(self):
        target=self.root/'ran'
        command=[sys.executable,'-c','from pathlib import Path; Path("ran").write_text("bad")']
        for kind in ('file','directory','dangling-link'):
            marker=self.plugins/MARKER
            if kind=='file': marker.write_text('partial')
            elif kind=='directory': marker.mkdir()
            else: marker.symlink_to(self.plugins/'missing')
            result=self.launch(*command)
            self.assertNotEqual(0,result.returncode); self.assertIn('marker',result.stderr); self.assertFalse(target.exists())
            if kind=='directory': marker.rmdir()
            else: marker.unlink()
        result=self.launch(*command); self.assertEqual(0,result.returncode,result.stderr); self.assertTrue(target.exists())
    def test_second_cooperating_lease_is_rejected_and_release_allows_it(self):
        with acquire_lease(self.root) as lease:
            lease.require_clear()
            with self.assertRaisesRegex(ValueError,'holds'):
                with acquire_lease(self.root): pass
            result=self.launch(sys.executable,'-c','raise SystemExit(0)')
            self.assertNotEqual(0,result.returncode); self.assertIn('holds',result.stderr)
        with acquire_lease(self.root) as lease: lease.require_clear()
    def test_file_and_directory_permissions_and_links_fail_closed(self):
        self.plugins.chmod(0o777)
        with self.assertRaises(ValueError):
            with acquire_lease(self.root): pass
        self.plugins.chmod(0o700); lock=self.plugins/LOCK
        lock.symlink_to(self.root/'missing')
        with self.assertRaises(OSError):
            with acquire_lease(self.root): pass
        lock.unlink(); lock.write_text(''); lock.chmod(0o666)
        with self.assertRaises(ValueError):
            with acquire_lease(self.root): pass
        lock.chmod(0o600); os.link(lock,self.plugins/'extra-link')
        with self.assertRaises(ValueError):
            with acquire_lease(self.root): pass
    def test_replaced_lock_inode_is_not_accepted(self):
        with acquire_lease(self.root) as lease:
            (self.plugins/LOCK).rename(self.plugins/'old-lock')
            (self.plugins/LOCK).write_text(''); (self.plugins/LOCK).chmod(0o600)
            with self.assertRaisesRegex(ValueError,'changed'): lease.require_clear()
    def test_wrapper_death_does_not_release_inherited_lock_from_live_child(self):
        ready=self.root/'ready'
        program='import os,time; from pathlib import Path; Path("ready").write_text(str(os.getpid())); time.sleep(60)'
        process=subprocess.Popen([sys.executable,str(SCRIPT),'--experimental',str(self.root),'--',sys.executable,'-c',program],
                                 stdin=subprocess.DEVNULL,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        child=None
        try:
            self.wait_for(ready,process); child=int(ready.read_text()); process.kill(); process.wait(timeout=10)
            with self.assertRaisesRegex(ValueError,'holds'):
                with acquire_lease(self.root): pass
        finally:
            if process.poll() is None: process.kill(); process.wait(timeout=5)
            if child:
                try: os.kill(child,signal.SIGKILL)
                except ProcessLookupError: pass
        # Wait briefly for the inherited descriptor to be closed after killing the child.
        deadline=time.monotonic()+5
        while True:
            try:
                with acquire_lease(self.root): break
            except ValueError:
                if time.monotonic()>deadline: self.fail('Lease stayed locked after child exit')
                time.sleep(.02)
    def test_termination_signal_is_forwarded_and_lock_released(self):
        ready=self.root/'ready'; stopped=self.root/'stopped'
        program=('import signal,time; from pathlib import Path; '
                 'signal.signal(signal.SIGTERM,lambda *a: (Path("stopped").write_text("ok"),exit(0))); '
                 'Path("ready").write_text("ready"); time.sleep(60)')
        process=subprocess.Popen([sys.executable,str(SCRIPT),'--experimental',str(self.root),'--',sys.executable,'-c',program],
                                 stdin=subprocess.DEVNULL,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        try:
            self.wait_for(ready,process); process.terminate(); self.assertEqual(0,process.wait(timeout=10)); self.assertTrue(stopped.exists())
            with acquire_lease(self.root): pass
        finally:
            if process.poll() is None: process.kill(); process.wait(timeout=5)
    def test_no_opt_in_or_missing_command_fails(self):
        result=subprocess.run([sys.executable,str(SCRIPT),str(self.root),'--',sys.executable,'-c','print(1)'],capture_output=True,text=True)
        self.assertNotEqual(0,result.returncode)
        self.assertNotEqual(0,self.launch().returncode)

if __name__=='__main__': unittest.main()
