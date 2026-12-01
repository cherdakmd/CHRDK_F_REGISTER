"""Run experimental process fence only on an already-disposable CI server."""
from pathlib import Path
import queue
import signal
import subprocess
import sys
import threading
import time
import os

REPO=Path(__file__).resolve().parents[2]
sys.path.insert(0,str(REPO/'tools/web_identity'))
from guarded_server_launch import acquire_lease, MARKER

LAUNCHER=REPO/'tools/web_identity/guarded_server_launch.py'


def exercise(work,java,logs):
    """Guard the server, kill the wrapper, and verify the JVM retains its lease."""
    marker=work/'plugins'/MARKER
    should_not_run=work/'blocked-command-ran'
    marker.write_text('synthetic unfinished migration\n')
    try:
        result=subprocess.run([sys.executable,str(LAUNCHER),'--experimental',str(work),'--',sys.executable,
                               '-c','from pathlib import Path; Path("blocked-command-ran").write_text("bad")'],
                              cwd=work,capture_output=True,text=True,timeout=20)
        if result.returncode==0 or should_not_run.exists(): raise RuntimeError('Launcher executed through migration block')
    finally: marker.unlink()  # isolated fixture only
    command=[sys.executable,str(LAUNCHER),'--experimental',str(work),'--',java,'-Xms512M','-Xmx2G','-jar','server.jar','--nogui']
    process=subprocess.Popen(command,cwd=work,stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,
                             text=True,encoding='utf-8',errors='replace',bufsize=1,start_new_session=True)
    messages=queue.Queue(maxsize=50000)
    def reader():
        try:
            for line in process.stdout: messages.put(line,timeout=10)
        finally: messages.put(None,timeout=10)
    thread=threading.Thread(target=reader,daemon=True); thread.start()
    try:
        with (logs/'guarded-server.log').open('w',encoding='utf-8') as log:
            deadline=time.monotonic()+300; ready=False; lines=0
            while time.monotonic()<deadline:
                try: line=messages.get(timeout=.5)
                except queue.Empty:
                    if process.poll() is not None: break
                    continue
                if line is None: break
                lines+=1
                if lines>50000: raise RuntimeError('Guarded server exceeded log limit')
                log.write(line); log.flush()
                if 'Done (' in line and 'For help' in line: ready=True; break
            if not ready or process.poll() is not None: raise RuntimeError('Guarded server did not start')
            # Kill only the wrapper, not the child. The JVM must keep the inherited
            # open file description until it exits, not merely while its parent waits.
            process.kill(); process.wait(timeout=10)
            try:
                with acquire_lease(work): pass
            except ValueError as error:
                if 'holds' not in str(error): raise
            else: raise RuntimeError('Live JVM did not retain migration lease after wrapper death')
            process.stdin.write('stop\n'); process.stdin.flush()
            deadline=time.monotonic()+120; eof=False; stopping=False
            while time.monotonic()<deadline:
                try: line=messages.get(timeout=.5)
                except queue.Empty: continue
                if line is None: eof=True; break
                lines+=1
                if lines>50000: raise RuntimeError('Guarded server exceeded log limit')
                log.write(line); log.flush()
                if 'Stopping server' in line: stopping=True
            if not eof or not stopping: raise RuntimeError('Guarded JVM did not stop cleanly')
            with acquire_lease(work): pass
    finally:
        # Process-group cleanup also reaches an orphaned JVM if the check fails.
        try: os.killpg(process.pid,signal.SIGKILL)
        except ProcessLookupError: pass
        if process.poll() is None: process.wait(timeout=10)
        if process.stdin: process.stdin.close()
        if process.stdout: process.stdout.close()
        thread.join(timeout=5)
