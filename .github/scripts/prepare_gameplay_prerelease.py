#!/usr/bin/env python3
"""Package the checked gameplay-only RC; never access or modify server data."""
from pathlib import Path
import hashlib
import json
import re
import shutil
import sys
import tempfile

from pack_release import pack
from release_spec import archive_name
from verify_release import expected_plugins

VERSION='2.0.26-rc.64'
ROOT=Path(__file__).resolve().parents[2]
MEMO='''CHRDK 2.0.26-rc.64 — предварительный выпуск игровых плагинов.
ВНИМАНИЕ: это RC, а не подтверждённый стабильный выпуск для production.
Проверены автоматические тесты и синтетический запуск на Purpur 26.3 build 2658.
Игровые действия, данные и конфигурация конкретного рабочего сервера не проверены.

В архиве Core и игровые модули; CHRDK_Fishing, CHRDK_Web и CHRDK_VK НЕ включены.
Уже установленную Fishing и её данные этот архив не заменяет. Старый Web остаётся
read-only и не добавляет вход, форумную запись или обращения. VK/MAX удалены.
При переходе старый JAR CHRDK_VK необходимо убрать из plugins при остановленном
сервере. Для каждого JAR из архива старый одноимённый плагин сначала вынести
из plugins в резервную копию, чтобы не было двух версий; данные не удалять. VK как второй фактор больше
не проверяется: аккаунты без TOTP останутся без второго фактора.

Со старой Fishing и Web Core выдаёт серьёзное предупреждение о смешанных версиях;
только запуск в синтетической среде проверен, совместимость игрового процесса
не доказана. Не считать этот архив инструкцией безопасной миграции или отката.
Возможны потеря данных и недоступность сервера. Перед любым изменением необходимы
согласованная проверенная резервная копия и отдельный план восстановления.
'''


def prepare(root,output,commit):
    root,output=Path(root),Path(output)
    if not re.fullmatch(r'[0-9a-f]{40}',commit): raise ValueError('Full commit SHA required')
    if output.exists() or output.is_symlink(): raise ValueError('Output must not exist')
    modules=re.findall(r"^include\s+['\"]([^'\"]+)['\"]",(root/'settings.gradle').read_text(),re.M)
    if len(set(modules))!=len(modules) or any(x in modules for x in ('fishing','vk','web')):
        raise ValueError('Unexpected gameplay module set')
    output.mkdir(parents=True)
    with tempfile.TemporaryDirectory(prefix='chrdk-package-') as tmp:
        plugins=Path(tmp)/'plugins'; plugins.mkdir()
        for module in ['core',*modules]:
            folder=root/('build/libs' if module=='core' else f'{module}/build/libs')
            jar=folder/(archive_name(root,module)+'-'+VERSION+'.jar')
            if jar.is_symlink() or not jar.is_file(): raise ValueError('Missing candidate JAR '+str(jar))
            shutil.copyfile(jar,plugins/jar.name)
        (plugins/'ОБНОВЛЕНИЕ.txt').write_text(MEMO,encoding='utf-8')
        hashes={p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(plugins.glob('*.jar'))}
        archive=output/('chrdk-gameplay-'+VERSION+'.zip')
        pack(plugins,VERSION,archive,expected_plugins(root))
        manifest={'kind':'gameplay-prerelease','version':VERSION,'commit':commit,'plugins':hashes,
                  'excluded':['CHRDK_Fishing','CHRDK_Web','CHRDK_VK'],'sha256':hashlib.sha256(archive.read_bytes()).hexdigest()}
        (output/'manifest.json').write_text(json.dumps(manifest,indent=2,sort_keys=True)+'\n',encoding='utf-8')
        (output/'SHA256SUMS.txt').write_text(''.join(hashlib.sha256(p.read_bytes()).hexdigest()+'  '+p.name+'\n' for p in (archive,output/'manifest.json')),encoding='ascii')
    return archive

if __name__=='__main__':
    if len(sys.argv)!=3: raise SystemExit('Usage: prepare_gameplay_prerelease.py <new-output-dir> <full-commit>')
    print(prepare(ROOT,Path(sys.argv[1]),sys.argv[2]))
