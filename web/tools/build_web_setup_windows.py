#!/usr/bin/env python3
"""Package the credential utility for Windows x64, not a site or a release."""
import argparse
import hashlib
import shutil
import urllib.request
import zipfile
from pathlib import Path

WEB=Path(__file__).resolve().parents[1]
URL='https://files.pythonhosted.org/packages/ca/14/4baef08289d39b90bf31229b194b517c46e4b50dc5037ce54fa23db5fbb6/jdk4py-25.0.5.1-py3-none-win_amd64.whl'
EXPECTED='faeb2e188e003a67c0b91a17a00f95ae0cf0e2f0803892d1e44c410eca0a08db'

def build(output):
    classes=WEB/'build/classes/java/webSetup'
    if not all((classes/f'ru/cherdakmd/chrdkweb/setup/{name}.class').is_file() for name in ('WebCredentialSetup','ConsoleCredentialSetup')):
        raise RuntimeError('Compile the setup tool before packaging')
    wheel=WEB/'build/web-setup-windows-runtime.whl'; wheel.parent.mkdir(parents=True,exist_ok=True)
    with urllib.request.urlopen(URL,timeout=90) as src, wheel.open('wb') as dest: shutil.copyfileobj(src,dest)
    if hashlib.sha256(wheel.read_bytes()).hexdigest()!=EXPECTED: raise RuntimeError('Unexpected runtime digest')
    files={}
    with zipfile.ZipFile(wheel) as archive:
        for name in archive.namelist():
            prefix='jdk4py/java-runtime/'
            if name.startswith(prefix) and not name.endswith('/'):
                relative=Path(name.removeprefix(prefix))
                if relative.is_absolute() or '..' in relative.parts or '\\' in name: raise RuntimeError('Invalid runtime path')
                files['runtime/'+relative.as_posix()]=archive.read(name)
            elif name.endswith('.dist-info/licenses/LICENSE'):
                files['licenses/jdk4py-LICENSE']=archive.read(name)
    for file in classes.rglob('*.class'):
        if file.is_symlink(): raise RuntimeError('Unexpected symlink in classes')
        files['classes/'+file.relative_to(classes).as_posix()]=file.read_bytes()
    if not {'runtime/bin/java.exe','runtime/bin/keytool.exe','licenses/jdk4py-LICENSE'}.issubset(files):
        raise RuntimeError('Runtime is incomplete')
    files['START.bat']=(b'@echo off\r\n'
        b'chcp 65001 >nul\r\n'
        b'title CHRDK - certificates\r\n'
        b'"%~dp0runtime\\bin\\java.exe" "-Dchrdk.setup.parent=%~dp0." -cp "%~dp0classes" ru.cherdakmd.chrdkweb.setup.ConsoleCredentialSetup\r\n'
        b'echo.\r\n'
        b'pause\r\n')
    files['README-RU.txt']=('CHRDK: создание ключей для защищённого соединения.\r\n'
        'Распакуйте весь архив и запустите START.bat. В консольном окне нажмите Enter для домена web-api.chrdk.space.\r\n'
        'Программа создаст новую папку CHRDK-keys-... рядом с собой и покажет точный путь.\r\n'
        'Дождитесь надписи ГОТОВО. При ошибке частичные файлы использовать нельзя.\r\n'
        'Ключи секретны: не публикуйте их и не отправляйте в чат. Программа не устанавливает сайт.\r\n').encode('utf-8-sig')
    if any(name.endswith(('.p12','.pem','.key')) or 'web-tls-password' in name for name in files):
        raise RuntimeError('Credential material must never be packaged')
    output.parent.mkdir(parents=True,exist_ok=True)
    with zipfile.ZipFile(output,'w',zipfile.ZIP_DEFLATED,compresslevel=6) as z:
        for name,data in sorted(files.items()):
            info=zipfile.ZipInfo('CHRDK-web-setup/'+name,(2020,1,1,0,0,0)); info.compress_type=zipfile.ZIP_DEFLATED; info.external_attr=0o100644<<16
            z.writestr(info,data)
    with zipfile.ZipFile(output) as z:
        if z.testzip() is not None: raise RuntimeError('Package verification failed')

if __name__=='__main__':
    parser=argparse.ArgumentParser(); parser.add_argument('--output',type=Path,required=True); args=parser.parse_args(); build(args.output)
