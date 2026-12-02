#!/usr/bin/env python3
"""Generate the legacy HTTPS loopback-only UI from its frozen test fixture.

Never use this to create a public bridge. The Java plugin serves these files only
when its explicit local Core test mode has passed the loopback/TLS policy.
"""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
STAGE = ROOT / 'web/staging'
LEGACY = STAGE / 'legacy-core'
OUTPUT = ROOT / 'web/src/main/resources/local-core-test-site'


def replace_once(text, before, after):
    if text.count(before) != 1:
        raise ValueError(f'Unexpected staging input: {before}')
    return text.replace(before, after, 1)


def generate():
    html = (LEGACY / 'forum.html').read_text(encoding='utf-8')
    for old, new in (
        ('<link rel="stylesheet" href="forum.css">', '<link rel="stylesheet" href="/local-test-forum.css">'),
        ('<script src="forum.js" defer></script>', '<script src="/local-test-forum.js" defer></script>\n  <script src="/local-test-start.js" defer></script>'),
        ('<strong>Отдельный стенд разработки, вход отключён.</strong> Не вводите игровые пароли или личные данные. Страница не подключена к рабочему сайту.', '<strong>Изолированный стенд: только вымышленные учётные записи.</strong> Не вводите настоящие игровые пароли или личные данные. Не открывайте этот стенд в интернет.'),
        ('Когда вход будет готов, понадобятся игровой ник, пароль и код, если включён TOTP.', 'Введите вымышленный ник и тестовый пароль. Если на тестовом аккаунте включён TOTP, укажите его код.'),
        ('Вход отключён на стенде разработки.', 'Загрузка тестового интерфейса…'),
        ('Загрузка отключена на стенде разработки.', 'Загрузка тестового форума…'),
    ):
        html = replace_once(html,old,new)
    js = (LEGACY / 'forum.js').read_text(encoding='utf-8')
    for old,new in (
        ("// Development-only UI. It never starts itself and is not included in the Web JAR.\n// The test harness injects a fake transport on staging.invalid; there is deliberately\n// no production activation switch and no default network transport.", "// Loopback-only development UI. Bootstrap is served only with the local Core test listener."),
        ("location.host !== 'staging.invalid'", "location.pathname !== '/local-test-forum'"),
        ("login:'/api-private.php?route=login',session:'/api-private.php?route=session',logout:'/api-private.php?route=logout',forum:'/api-private.php?route=forum',feedback:'/api-private.php?route=feedback'", "login:'/api/auth/login',session:'/api/auth/session',logout:'/api/auth/logout',forum:'/api/forum/actions',feedback:'/api/feedback/actions'"),
        ("{route:'forum',page:String(page),sort:'recent'", "{page:String(page),sort:'recent'"),
        ("send('/api-https.php?'+params.toString()", "send('/api/forum?'+params.toString()"),
    ):
        js=replace_once(js,old,new)
    js = '// GENERATED from web/staging/legacy-core/forum.js; run web/tools/build_local_core_frontend.py.\n' + js
    return {'forum.html':html, 'forum.js':js, 'forum.css':(STAGE / 'forum.css').read_text(encoding='utf-8')}


def main():
    OUTPUT.mkdir(parents=True,exist_ok=True)
    for name, content in generate().items():
        (OUTPUT / name).write_text(content,encoding='utf-8',newline='\n')


if __name__ == '__main__':
    main()
