#!/usr/bin/env python3
"""Package the credential utility for Windows x64, not a site or a release."""
import argparse
import hashlib
import shutil
import urllib.request
import zipfile
from pathlib import Path

WEB=Path(__file__).resolve().parents[1]
URL='https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.5.1%2B2/OpenJDK25U-jre_x64_windows_hotspot_25.0.5.1_2.zip'
EXPECTED='3260a1b9899f30ac80d737daafc053042c525249f52d066101fbf81d78d73f25'

def build(output):
    classes=WEB/'build/classes/java/webSetup'
    if not all((classes/f'ru/cherdakmd/chrdkweb/setup/{name}.class').is_file() for name in ('WebCredentialSetup','ConsoleCredentialSetup')):
        raise RuntimeError('Compile the setup tool before packaging')
    wheel=WEB/'build/web-setup-windows-runtime.zip'; wheel.parent.mkdir(parents=True,exist_ok=True)
    with urllib.request.urlopen(URL,timeout=90) as src, wheel.open('wb') as dest: shutil.copyfileobj(src,dest)
    if hashlib.sha256(wheel.read_bytes()).hexdigest()!=EXPECTED: raise RuntimeError('Unexpected runtime digest')
    files={}
    with zipfile.ZipFile(wheel) as archive:
        roots=set()
        for name in archive.namelist():
            if '\\' in name or name.startswith('/') or '..' in name.split('/'):
                raise RuntimeError('Invalid runtime path')
            root,separator,relative=name.partition('/')
            if not separator or not root: raise RuntimeError('Invalid runtime root')
            roots.add(root)
            if relative and not name.endswith('/'):
                files['runtime/'+relative]=archive.read(name)
        if len(roots)!=1 or archive.testzip() is not None: raise RuntimeError('Invalid runtime archive')
    for file in classes.rglob('*.class'):
        if file.is_symlink(): raise RuntimeError('Unexpected symlink in classes')
        files['classes/'+file.relative_to(classes).as_posix()]=file.read_bytes()
    if not {'runtime/bin/java.exe','runtime/bin/java.dll','runtime/bin/keytool.exe','runtime/bin/server/jvm.dll','runtime/lib/modules','runtime/release'}.issubset(files) or not any(name.startswith('runtime/legal/') for name in files):
        raise RuntimeError('Runtime is incomplete')
    files['START.bat']=(b'@echo off\r\n'
        b'setlocal\r\n'
        b'chcp 65001 >nul\r\n'
        b'title CHRDK - certificates\r\n'
        b'set "CHRDK_BASE=%~dp0."\r\n'
        b"powershell.exe -NoProfile -NonInteractive -Command \"if ($env:CHRDK_BASE -match '[^\\x20-\\x7E]') { exit 11 }\"\r\n"
        b'if errorlevel 1 (\r\n'
        b'  echo ASCII_PATH_REQUIRED: Extract the ZIP to C:\\CHRDK and run START.bat again.\r\n'
        b'  pause\r\n'
        b'  exit /b 1\r\n'
        b')\r\n'
        b'"%CHRDK_BASE%\\runtime\\bin\\java.exe" "-Dchrdk.setup.parent=%CHRDK_BASE%\\." -cp "%CHRDK_BASE%\\classes" ru.cherdakmd.chrdkweb.setup.ConsoleCredentialSetup\r\n'
        b'set "CHRDK_EXIT=%ERRORLEVEL%"\r\n'
        b'echo.\r\n'
        b'pause\r\n'
        b'exit /b %CHRDK_EXIT%\r\n')
    files['README-RU.txt']=('CHRDK: создание ключей для защищённого соединения.\r\n'
        'Распакуйте весь архив в C:\\CHRDK и запустите START.bat. В окне нажмите Enter для домена web-api.chrdk.space.\r\n'
        'Если программа пишет ASCII_PATH_REQUIRED, переместите распакованную папку в C:\\CHRDK и попробуйте снова.\r\n'
        'Программа создаст новую папку CHRDK-keys-... рядом с собой и покажет точный путь.\r\n'
        'Дождитесь надписи ГОТОВО. При ошибке частичные файлы использовать нельзя.\r\n'
        'Ключи секретны: не публикуйте их и не отправляйте в чат. Программа не устанавливает сайт.\r\n'
        'В комплект включён Eclipse Temurin 25; его лицензии находятся в runtime/legal.\r\n').encode('utf-8-sig')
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
