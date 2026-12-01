#!/usr/bin/env python3
"""Package gameplay, current experimental Web and the unchanged RC63 Fishing reference."""
import hashlib
import json
from pathlib import Path
import shutil
import sys
import tempfile
import zipfile

from mixed_bundle_diagnostic import extract_old
from prepare_gameplay_prerelease import prepare as prepare_gameplay
from verify_release import scalar

ROOT=Path(__file__).resolve().parents[2]
VERSION='2.0.26-rc.64'
FISHING='chrdk-fishing-2.0.26-rc.63.jar'
FISHING_SHA='96151a5916339f5271200c1f0d880d38a3a91b6e7ca106957b5034a5ea80929a'
WEB='chrdk-web-0.3.4-dev.jar'
MEMO='''CHRDK 2.0.26-rc.64 — предварительный выпуск полного комплекта плагинов.
Core и игровые модули — RC.64. Fishing — точная копия из опубликованного RC.63,
не пересобрана и не изменена. Web — 0.3.4-dev. VK/MAX не включены.

Это предварительная версия: запуск на синтетических данных проверен, реальные
данные, конфигурация сервера и игровой процесс не проверены. Имена JAR на сервере
не подтверждают совпадение байтов с эталонами. Fishing оставьте установленной,
если работает; архив содержит эталонный JAR только для полноты комплекта.

Web остаётся экспериментальным: публичный вход и запись не готовы; включать
локальный тестовый режим на рабочем сервере нельзя. Новый Web может обновить
хранилище, которое старый JAR прочитать не сможет; до перехода и отката нужен
согласованный backup всех данных и отдельный план восстановления.

Core сообщает о смешанных версиях из-за версий Fishing и Web. Старый JAR VK
несовместим с новым Core и должен быть убран из plugins; папки данных не удалять.
VK как второй фактор больше не проверяется, у аккаунтов без TOTP его не будет.
Этот архив не доказывает совместимость с другими установленными плагинами и не
является готовой инструкцией безопасного обновления работающего сервера.
'''


def plugin_jar(path,name,version):
    if path.is_symlink() or not path.is_file() or path.stat().st_size>32*1024*1024: raise ValueError('Unsafe plugin JAR')
    with zipfile.ZipFile(path) as jar:
        if jar.testzip() or jar.namelist().count('plugin.yml')!=1: raise ValueError('Invalid plugin JAR')
        meta=jar.read('plugin.yml').decode('utf-8')
        if scalar(meta,'name')!=name or scalar(meta,'version')!=version: raise ValueError('Unexpected plugin identity')


def prepare(root,output,commit,bundle,web):
    root,output,bundle,web=map(Path,(root,output,bundle,web))
    if output.exists() or output.is_symlink(): raise ValueError('Output must not exist')
    plugin_jar(web,'CHRDK_Web','0.3.4-dev')
    with tempfile.TemporaryDirectory(prefix='chrdk-full-package-') as temp:
        tmp=Path(temp); mini=tmp/'gameplay'; plugin_dir=tmp/'plugins'; plugin_dir.mkdir()
        gameplay=prepare_gameplay(root,mini,commit)
        expected=json.loads((mini/'manifest.json').read_text())['plugins']
        with zipfile.ZipFile(gameplay) as archive:
            names=set(archive.namelist())
            if names!=set(expected)|{'ОБНОВЛЕНИЕ.txt'} or len(archive.namelist())!=len(names): raise ValueError('Unexpected gameplay bundle')
            for name,digest in expected.items():
                if '/' in name or '\\' in name: raise ValueError('Unsafe JAR name')
                raw=archive.read(name)
                if hashlib.sha256(raw).hexdigest()!=digest: raise ValueError('Gameplay JAR hash mismatch')
                (plugin_dir/name).write_bytes(raw)
        extract_old(bundle,plugin_dir)
        fish=plugin_dir/FISHING
        if hashlib.sha256(fish.read_bytes()).hexdigest()!=FISHING_SHA: raise ValueError('Historical Fishing hash mismatch')
        plugin_jar(fish,'CHRDK_Fishing','2.0.26-rc.63')
        shutil.copyfile(web,plugin_dir/WEB)
        (plugin_dir/'ОБНОВЛЕНИЕ.txt').write_text(MEMO,encoding='utf-8')
        output.mkdir(parents=True)
        archive=output/('chrdk-complete-'+VERSION+'.zip')
        files=sorted(plugin_dir.iterdir())
        with zipfile.ZipFile(archive,'x',zipfile.ZIP_DEFLATED,compresslevel=9) as zipped:
            for file in files: zipped.write(file,file.name)
        with zipfile.ZipFile(archive) as zipped:
            if zipped.testzip() or set(zipped.namelist())!={p.name for p in files}: raise ValueError('Corrupt archive')
        manifest={'kind':'complete-prerelease','version':VERSION,'commit':commit,
                  'plugins':{p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in files if p.suffix=='.jar'},
                  'excluded':['CHRDK_VK'],'fishing':'unchanged-published-rc63','web':'0.3.4-dev',
                  'sha256':hashlib.sha256(archive.read_bytes()).hexdigest()}
        (output/'manifest.json').write_text(json.dumps(manifest,indent=2,sort_keys=True)+'\n',encoding='utf-8')
        (output/'SHA256SUMS.txt').write_text(''.join(hashlib.sha256(p.read_bytes()).hexdigest()+'  '+p.name+'\n' for p in (archive,output/'manifest.json')),encoding='ascii')
    return archive

if __name__=='__main__':
    if len(sys.argv)!=5: raise SystemExit('Usage: prepare_complete_prerelease.py <output-dir> <commit> <old-bundle> <new-web-jar>')
    print(prepare(ROOT,sys.argv[1],sys.argv[2],sys.argv[3],sys.argv[4]))
