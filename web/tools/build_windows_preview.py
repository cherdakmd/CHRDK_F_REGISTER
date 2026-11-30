#!/usr/bin/env python3
"""Package the fictional local-only forum preview for Windows x64 (not production)."""
import hashlib
import shutil
import urllib.request
import zipfile
from pathlib import Path

root = Path(__file__).resolve().parents[1]
stage = root / 'build' / 'windows-forum'
out = root / 'build' / 'CHRDK-test-forum-Windows-x64.zip'
wheel = root / 'build' / 'jdk4py-win.whl'
url = 'https://files.pythonhosted.org/packages/ca/14/4baef08289d39b90bf31229b194b517c46e4b50dc5037ce54fa23db5fbb6/jdk4py-25.0.5.1-py3-none-win_amd64.whl'
expected = 'faeb2e188e003a67c0b91a17a00f95ae0cf0e2f0803892d1e44c410eca0a08db'
if stage.exists(): shutil.rmtree(stage)
stage.mkdir(parents=True)
with urllib.request.urlopen(url, timeout=90) as response, wheel.open('wb') as dest:
    shutil.copyfileobj(response, dest)
if hashlib.sha256(wheel.read_bytes()).hexdigest() != expected:
    raise SystemExit('Unexpected Windows Java runtime digest')
with zipfile.ZipFile(wheel) as z:
    for name in z.namelist():
        if name.startswith('jdk4py/java-runtime/') and not name.endswith('/'):
            relative = Path(name.removeprefix('jdk4py/java-runtime/'))
            if relative.is_absolute() or '..' in relative.parts: raise SystemExit('Invalid wheel path')
            dest = stage / 'runtime' / relative
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(z.read(name))
        if name.endswith('.dist-info/licenses/LICENSE'):
            dest = stage / 'licenses/jdk4py-LICENSE'
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(z.read(name))
shutil.copytree(root/'build/classes/java/forumPreview', stage/'classes', ignore=shutil.ignore_patterns('ForumDevServerTest.class'))
shutil.copytree(root/'src/main/resources/site', stage/'site')
(stage/'lib').mkdir()
jars=list((root/'build/preview-dependencies').glob('gson-*.jar'))
if len(jars)!=1: raise SystemExit('Expected exactly one Gson JAR')
shutil.copyfile(jars[0],stage/'lib/gson.jar')
shutil.copyfile(root/'tools/licenses/GSON-LICENSE.txt',stage/'licenses/GSON-LICENSE.txt')
(stage/'START-FORUM.bat').write_bytes(b'@echo off\r\ncd /d "%~dp0"\r\n"%~dp0runtime\\bin\\java.exe" -cp "%~dp0classes;%~dp0lib\\gson.jar" ru.cherdakmd.chrdkweb.WindowsPreviewLauncher\r\necho.\r\necho The preview stopped or could not start.\r\npause\r\n')
(stage/'README-RU.txt').write_text('''ТЕСТОВЫЙ ФОРУМ ДЛЯ WINDOWS (64-бит)\n\n1. Распакуйте ВЕСЬ архив в отдельную папку. Не запускайте файл внутри ZIP.\n2. Дважды щёлкните START-FORUM.bat.\n3. Браузер должен открыться автоматически. Если не открылся, введите: http://127.0.0.1:4175/\n4. Перейдите к разделу «Форум». Держите чёрное окно открытым; для остановки закройте его.\n\nЕсли запуск не удался, пришлите скриншот чёрного окна. Если порт 4175 занят, остановите другую программу, которая его использует.\n\nЭто отдельный тестовый стенд на вашем компьютере, НЕ действующий сайт и НЕ игровой вход. Имена Demo, Alice и Bob вымышлены. Не вводите настоящие пароли, жалобы или личные данные. Форум доступен только на вашем компьютере; темы сохраняются в папке data. Удаление папки data удалит записи.\n\nВключён Java runtime из jdk4py 25.0.5.1 и Gson; лицензии в runtime/legal и licenses. Запуск на Windows ещё не проверялся.\n''',encoding='utf-8-sig')
with zipfile.ZipFile(out,'w',compression=zipfile.ZIP_DEFLATED,compresslevel=6) as z:
    for path in sorted(stage.rglob('*')):
        if path.is_file(): z.write(path,'CHRDK-test-forum/'+path.relative_to(stage).as_posix())
with zipfile.ZipFile(out) as z:
    assert z.testzip() is None
    assert 'CHRDK-test-forum/runtime/bin/java.exe' in z.namelist()
    assert not any(n.startswith('CHRDK-test-forum/data/') for n in z.namelist())
print(out, hashlib.sha256(out.read_bytes()).hexdigest())
