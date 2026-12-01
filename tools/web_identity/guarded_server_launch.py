#!/usr/bin/env python3
"""Experimental POSIX server launch guard; not a production installer.

Requires *all* launchers and the future offline migrator to cooperate on one
advisory flock. It cannot identify an already-running uncooperative server,
prevent marker deletion, authenticate data, or recover a migration.
"""
import argparse
import contextlib
import os
from pathlib import Path
import signal
import stat
import subprocess
import sys

try:
    import fcntl
except ImportError:  # Windows must fail closed, never silently omit the lock.
    fcntl = None

MARKER = 'CHRDK-Core-Web-migration.blocked'
LOCK = '.chrdk-core-web-migration.lock'


def safe_directory(fd):
    info=os.fstat(fd)
    if not stat.S_ISDIR(info.st_mode) or info.st_uid!=os.geteuid() or info.st_mode & 0o022:
        raise ValueError('Server and plugins directories must be owned and not writable by group or others')


def same_inode(a,b): return (a.st_dev,a.st_ino)==(b.st_dev,b.st_ino)


class Lease:
    def __init__(self, root_fd, plugins_fd, lock_fd):
        self.root_fd=root_fd; self.plugins_fd=plugins_fd; self.lock_fd=lock_fd

    def check_paths(self):
        safe_directory(self.root_fd); safe_directory(self.plugins_fd)
        plugins=os.stat('plugins',dir_fd=self.root_fd,follow_symlinks=False)
        lock=os.stat(LOCK,dir_fd=self.plugins_fd,follow_symlinks=False)
        held=os.fstat(self.lock_fd)
        if (not stat.S_ISDIR(plugins.st_mode) or not same_inode(plugins,os.fstat(self.plugins_fd))
                or not stat.S_ISREG(lock.st_mode) or not same_inode(lock,held)
                or held.st_nlink!=1 or held.st_uid!=os.geteuid() or held.st_mode & 0o022):
            raise ValueError('Migration lock path changed or is unsafe')

    def require_clear(self):
        self.check_paths()
        try: os.stat(MARKER,dir_fd=self.plugins_fd,follow_symlinks=False)
        except FileNotFoundError: return
        raise ValueError('Unresolved Core/Web migration marker; launch refused')


@contextlib.contextmanager
def acquire_lease(server_dir):
    """Acquire a nonblocking exclusive lease. No claim about non-cooperating processes."""
    if (os.name!='posix' or fcntl is None or not hasattr(os,'O_NOFOLLOW')
            or not hasattr(os,'O_DIRECTORY')):
        raise ValueError('Experimental launcher requires POSIX flock and no-follow support')
    root_fd=plugins_fd=lock_fd=None
    try:
        flags=os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
        root_fd=os.open(os.fspath(server_dir),flags)
        safe_directory(root_fd)
        plugins_fd=os.open('plugins',flags,dir_fd=root_fd)
        safe_directory(plugins_fd)
        # O_NONBLOCK avoids hanging on a malicious FIFO; fstat below rejects it.
        lock_fd=os.open(LOCK,os.O_RDWR|os.O_CREAT|os.O_NOFOLLOW|os.O_NONBLOCK,0o600,dir_fd=plugins_fd)
        info=os.fstat(lock_fd)
        if not stat.S_ISREG(info.st_mode) or info.st_nlink!=1 or info.st_uid!=os.geteuid() or info.st_mode & 0o022:
            raise ValueError('Unsafe migration lock file')
        try: fcntl.flock(lock_fd,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except BlockingIOError as error: raise ValueError('A cooperating server or migrator holds the migration lock') from error
        lease=Lease(root_fd,plugins_fd,lock_fd)
        lease.check_paths()
        # Persist a newly created directory entry before allowing a process to start.
        os.fsync(lock_fd); os.fsync(plugins_fd)
        yield lease
    finally:
        for fd in (lock_fd,plugins_fd,root_fd):
            if fd is not None: os.close(fd)


def run(server_dir, command):
    if not command or not command[0]: raise ValueError('Server command is required')
    with acquire_lease(server_dir) as lease:
        lease.require_clear()
        # A changed cwd cannot redirect the child to another server directory.
        os.fchdir(lease.root_fd)
        child=None; pending=[]
        def forward(signum, _frame):
            if child is None: pending.append(signum)
            else:
                try: child.send_signal(signum)
                except ProcessLookupError: pass
        previous={}
        for sig in (signal.SIGINT,signal.SIGTERM,signal.SIGHUP):
            previous[sig]=signal.signal(sig,forward)
        try:
            # The parent holds the lease; pass the same open file description to
            # Java as well, so abrupt wrapper death need not immediately unlock it.
            lease.check_paths(); lease.require_clear()
            child=subprocess.Popen(command,pass_fds=(lease.lock_fd,))
            for sig in pending:
                try: child.send_signal(sig)
                except ProcessLookupError: pass
            code=child.wait()
            return 128-code if code<0 else code
        finally:
            for sig,handler in previous.items(): signal.signal(sig,handler)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--experimental',action='store_true',help='required acknowledgement; never deploy to production')
    parser.add_argument('server_dir',type=Path,help='existing isolated test server directory')
    parser.add_argument('command',nargs=argparse.REMAINDER,help='server command after --')
    args=parser.parse_args()
    if not args.experimental: parser.error('the launcher is experimental and requires --experimental')
    command=args.command[1:] if args.command and args.command[0]=='--' else args.command
    try: code=run(args.server_dir,command)
    except (OSError,ValueError) as error: parser.exit(1,f'Guarded launch refused: {error}\n')
    raise SystemExit(code)

if __name__=='__main__': main()
