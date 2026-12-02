"""Exercise the actual shipped runtime/launcher; all generated keys are synthetic."""
from pathlib import Path
import subprocess
import tempfile
import zipfile

archive=Path('web/build/CHRDK-web-setup-Windows-x64.zip').resolve()
with tempfile.TemporaryDirectory(prefix='CHRDK-console-') as temp:
    root=Path(temp)
    ascii_root=root/'CHRDK Folder with spaces'; unicode_root=root/'Папка Чердак с пробелами'
    ascii_root.mkdir(); unicode_root.mkdir()
    if not str(ascii_root).isascii(): raise RuntimeError('CI temporary directory must be ASCII for the ASCII path test')
    with zipfile.ZipFile(archive) as z:
        if z.testzip() is not None: raise RuntimeError('Broken archive')
        z.extractall(ascii_root); z.extractall(unicode_root)
    app=ascii_root/'CHRDK-web-setup'; java=app/'runtime/bin/java.exe'; classes=app/'classes'
    command=[str(java),f'-Dchrdk.setup.parent={app}','-cp',str(classes),'ru.cherdakmd.chrdkweb.setup.ConsoleCredentialSetup']
    for _ in range(2):
        proc=subprocess.run(command,input='\n',capture_output=True,encoding='utf-8',timeout=180)
        if proc.returncode!=0 or 'ГОТОВО!' not in proc.stdout or 'BEGIN PRIVATE KEY' in proc.stdout:
            raise RuntimeError(f'Bundled console failed: returncode={proc.returncode}, stdout={proc.stdout[-2000:]}, stderr={proc.stderr[-2000:]}')
        for i in range(1,5):
            if f'[{i}/4]' not in proc.stdout: raise RuntimeError('Progress stage missing')
    dirs=list(app.glob('CHRDK-keys-*'))
    if len(dirs)!=2: raise RuntimeError('Two unique output directories expected')
    for entry in dirs:
        out=entry/'CHRDK-web-credentials'
        for name in ('README.txt','server/web-tls.p12','server/web-tls-password.txt','server/web-proxy-client.pem',
                     'server/web-server-ca.pem','website-private/proxy-client.pem','website-private/proxy-client.key',
                     'website-private/web-server-ca.pem'):
            if not (out/name).is_file(): raise RuntimeError(f'Missing {name}')
        if (out/'temporary').exists(): raise RuntimeError('Temporary directory was not cleaned')
        if (out/'server/web-server-ca.pem').read_bytes()!=(out/'website-private/web-server-ca.pem').read_bytes():
            raise RuntimeError('Server certificates do not match')
        if (out/'server/web-proxy-client.pem').read_bytes()!=(out/'website-private/proxy-client.pem').read_bytes():
            raise RuntimeError('Client certificates do not match')
    if (dirs[0]/'CHRDK-web-credentials/server/web-tls.p12').read_bytes()==(dirs[1]/'CHRDK-web-credentials/server/web-tls.p12').read_bytes():
        raise RuntimeError('Independent runs produced identical keys')
    batch=subprocess.run(['cmd.exe','/c',str(app/'START.bat')],cwd=app,input='\n\n',capture_output=True,
                         encoding='utf-8',errors='replace',timeout=180)
    if batch.returncode!=0 or 'ГОТОВО!' not in batch.stdout or len(list(app.glob('CHRDK-keys-*')))!=3:
        raise RuntimeError(f'Bundled START.bat failed: returncode={batch.returncode}, stdout={batch.stdout[-2000:]}, stderr={batch.stderr[-2000:]}')
    failed=subprocess.run(command,input='https://wrong.example\n',capture_output=True,encoding='utf-8',timeout=30)
    if failed.returncode==0 or len(list(app.glob('CHRDK-keys-*')))!=3:
        raise RuntimeError('Invalid domain created files or was accepted')
    # On NTFS with 8.3 names enabled, Unicode installs run via a short ASCII path.
    # When unavailable the launcher must explain the ASCII fallback and create nothing.
    uapp=unicode_root/'CHRDK-web-setup'
    attempt=subprocess.run(['cmd.exe','/c',str(uapp/'START.bat')],cwd=uapp,input='\n\n',capture_output=True,
                           encoding='utf-8',errors='replace',timeout=180)
    made=list(uapp.glob('CHRDK-keys-*'))
    if attempt.returncode==0:
        if 'ГОТОВО!' not in attempt.stdout or len(made)!=1:
            raise RuntimeError(f'Unicode alias launch failed: {attempt.stdout[-2000:]} {attempt.stderr[-1000:]}')
    elif 'ASCII_PATH_REQUIRED' not in attempt.stdout or made:
        raise RuntimeError(f'Unicode fallback failed: {attempt.stdout[-2000:]} {attempt.stderr[-1000:]}')
print('Windows bundled console: complete independent outputs, START.bat, invalid input, Unicode path handling passed')
