#!/usr/bin/env python3
"""Run a disposable local-only Purpur startup/restart smoke test, never deployment.

Requires explicit EULA acceptance by the caller. Uses fresh temporary data only;
never accepts a server directory or reads existing player, bank, or plugin data.
This checks loading, not gameplay, migrations, crashes or transaction correctness.
"""
from __future__ import annotations

import argparse
import os
import signal
from pathlib import Path
import queue
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time

from verify_release import expected_plugins, verify
from verify_fishing_bundle import verify_bundle

ANSI = re.compile(r"\x1b\[[0-9;]*m")
READY = re.compile(r'\bDone \([0-9.]+s\)!')
ENABLE = re.compile(r'\[(CHRDK_[A-Za-z0-9_]+)\] Enabling \1 v')
DISABLE = re.compile(r'\[(CHRDK_[A-Za-z0-9_]+)\] Disabling \1 v')
FATAL = re.compile(r'Error occurred while (?:enabling|loading)|Could not load (?:plugin|plugins)|Failed to load plugin|Unable to load plugin', re.I)


def assess(lines: list[str], expected: set[str]) -> list[str]:
    clean = [ANSI.sub('', line) for line in lines]
    problems = []
    if not any(READY.search(line) for line in clean):
        problems.append('server did not reach Done')
    enabled = {m.group(1) for line in clean if (m := ENABLE.search(line))}
    disabled = {m.group(1) for line in clean if (m := DISABLE.search(line))}
    if expected - enabled:
        problems.append('plugins not enabled: ' + ', '.join(sorted(expected - enabled)))
    if expected & disabled:
        problems.append('plugins disabled before stop: ' + ', '.join(sorted(expected & disabled)))
    if any(FATAL.search(line) for line in clean):
        problems.append('plugin loading/enabling error in server log')
    return problems


def run_once(work: Path, java: str, log_path: Path, expected: set[str], timeout: int, on_ready=None) -> None:
    command = [java, '-Xms512M', '-Xmx2G', '-jar', 'server.jar', '--nogui']
    process = subprocess.Popen(command, cwd=work, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT, text=True, encoding='utf-8', errors='replace',
                               bufsize=1, start_new_session=True)
    messages: queue.Queue[str | None] = queue.Queue(maxsize=50000)
    def read_output() -> None:
        try:
            for line in process.stdout:
                try: messages.put(line, timeout=10)
                except queue.Full: return
        finally:
            try: messages.put(None, timeout=10)
            except queue.Full: pass
    thread = threading.Thread(target=read_output, daemon=True); thread.start()
    lines: list[str] = []
    deadline = time.monotonic() + timeout
    ready_at: float | None = None
    eof = False
    try:
        with log_path.open('w', encoding='utf-8') as log:
            while time.monotonic() < deadline:
                if ready_at is not None and time.monotonic() - ready_at >= 8:
                    break
                try: line = messages.get(timeout=0.5)
                except queue.Empty:
                    if process.poll() is not None and not thread.is_alive(): break
                    continue
                if line is None: eof = True; break
                if len(lines) >= 50000: raise RuntimeError('server log limit reached')
                lines.append(line); log.write(line); log.flush()
                if ready_at is None and READY.search(ANSI.sub('', line)): ready_at = time.monotonic()
            problems = assess(lines, expected)
            if ready_at is None and time.monotonic() >= deadline: problems.append('startup timed out')
            if process.poll() is not None: problems.append(f'server exited before stop: {process.returncode}')
            if eof: problems.append('server log closed unexpectedly')
            if not problems and on_ready is not None:
                try: on_ready(lines)
                except Exception as error: problems.append(f'ready check failed: {error}')
            if process.poll() is None:
                process.stdin.write('stop\n'); process.stdin.flush()
                try: process.wait(timeout=90)
                except subprocess.TimeoutExpired:
                    problems.append('graceful shutdown timed out')
                # Remaining output is kept for diagnostics, but not used to flag normal disables.
                thread.join(timeout=5)
                while not messages.empty():
                    remaining=messages.get_nowait()
                    if remaining is not None: log.write(remaining)
            if process.poll() is None:
                os.killpg(process.pid, signal.SIGKILL); process.wait(timeout=10)
            if process.returncode != 0: problems.append(f'server exit code: {process.returncode}')
            if problems: raise RuntimeError('; '.join(problems))
    finally:
        if process.poll() is None:
            os.killpg(process.pid, signal.SIGKILL); process.wait(timeout=10)
        if process.stdin: process.stdin.close()
        if process.stdout: process.stdout.close()
        thread.join(timeout=5)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--server-jar', type=Path, required=True)
    parser.add_argument('--plugins', type=Path, required=True)
    parser.add_argument('--version', required=True)
    parser.add_argument('--logs', type=Path, required=True, help='new directory for synthetic server logs')
    parser.add_argument('--accept-eula', action='store_true', help='I have read and accept https://www.minecraft.net/eula')
    parser.add_argument('--timeout', type=int, default=600)
    args=parser.parse_args()
    if not args.accept_eula: parser.error('Minecraft EULA acceptance is required')
    if not 60 <= args.timeout <= 900: parser.error('timeout must be 60..900 seconds')
    server=args.server_jar.resolve(strict=True)
    if not server.is_file() or args.server_jar.is_symlink(): parser.error('server JAR must be a regular file')
    root=Path(__file__).resolve().parents[2]
    expected=expected_plugins(root) | {'CHRDK_Fishing'}
    verify(args.plugins,args.version,expected)
    verify_bundle(args.plugins,args.version)
    args.logs.mkdir(parents=True,exist_ok=False)
    with tempfile.TemporaryDirectory(prefix='chrdk-isolated-purpur-') as tmp:
        work=Path(tmp); (work/'plugins').mkdir()
        shutil.copyfile(server,work/'server.jar')
        for jar in args.plugins.glob('*.jar'):
            if jar.is_symlink(): raise ValueError('plugin JAR may not be a symlink')
            shutil.copyfile(jar,work/'plugins'/jar.name)
        (work/'eula.txt').write_text('eula=true\n', encoding='utf-8')
        (work/'server.properties').write_text(
            'server-ip=127.0.0.1\nserver-port=0\nonline-mode=true\nenable-rcon=false\nenable-query=false\n'
            'enable-status=false\nmax-players=1\nview-distance=3\nsimulation-distance=3\n'
            'spawn-protection=0\nlevel-name=smoke-world\nmotd=isolated-test-only\n', encoding='utf-8')
        java=os.environ.get('JAVA', 'java')
        for number in (1,2):
            print(f'Purpur isolated startup {number}/2', flush=True)
            run_once(work,java,args.logs/f'purpur-start-{number}.log',expected,args.timeout)
        print(f'Both startups loaded {len(expected)} plugins including Fishing; no gameplay or recovery tested.')


if __name__ == '__main__':
    try: main()
    except (OSError, ValueError, RuntimeError) as error:
        if os.environ.get('GITHUB_ACTIONS') == 'true':
            message=str(error).replace('%','%25').replace('\r','%0D').replace('\n','%0A')
            print(f'::error title=Purpur smoke test::{message}')
        raise SystemExit(f'Smoke test failed: {error}')
