#!/usr/bin/env python3
"""Generate a separate CHRDK theme from the official NamelessMC 2.2.5 template.
Never modifies the original and refuses to overwrite an existing destination.
"""
import argparse
import shutil
from pathlib import Path

HERE = Path(__file__).resolve().parent

def main():
    p = argparse.ArgumentParser()
    p.add_argument('nameless_root', type=Path, help='Extracted official NamelessMC 2.2.5 distribution')
    p.add_argument('output', type=Path, help='New directory for the generated CHRDKDark theme')
    args = p.parse_args()
    source = (args.nameless_root / 'custom/templates/DefaultRevamp').resolve()
    output = args.output.resolve()
    template = source / 'template.php'
    if not template.is_file() or "'version' => '2.2.5'" not in template.read_text(encoding='utf-8'):
        p.error('Expected the unmodified NamelessMC 2.2.5 DefaultRevamp template')
    if output.exists() or output == source or source in output.parents or output in source.parents:
        p.error('Destination must not exist or overlap the source template')
    if any(path.is_symlink() for path in source.rglob('*')):
        p.error('Symlinks in the source template are not supported')
    template_text = template.read_text(encoding='utf-8')
    if template_text.count('class DefaultRevamp_Template') != 1 or template_text.count('$smartyDarkMode = false;') != 1:
        p.error('Unexpected template; refusing to patch it')
    output.parent.mkdir(parents=True, exist_ok=True)
    shutil.copytree(source, output)
    try:
        for path in output.rglob('*'):
            if path.is_file() and path.suffix in ('.php', '.tpl'):
                contents = path.read_text(encoding='utf-8').replace('DefaultRevamp', 'CHRDKDark')
                if path.name == 'template.php' and path.parent == output:
                    contents = contents.replace('$smartyDarkMode = false;', '$smartyDarkMode = true;')
                path.write_text(contents, encoding='utf-8')
        # This version is intentionally dark-only, so do not offer the inherited light-mode switch.
        footer = output / 'footer.tpl'
        contents = footer.read_text(encoding='utf-8')
        start = contents.index('                    <span class="item" id="darkmode">')
        end = contents.index('                    </span>', start) + len('                    </span>')
        footer.write_text(contents[:start] + contents[end:], encoding='utf-8')
        with (output / 'css/custom.css').open('a', encoding='utf-8') as f:
            f.write('\n' + (HERE / 'chrdk.css').read_text(encoding='utf-8'))
        shutil.copyfile(HERE / 'widgets/minecraft_account.tpl', output / 'widgets/minecraft_account.tpl')
        shutil.copyfile(HERE / 'home/index.tpl', output / 'index.tpl')
        shutil.copyfile(HERE / 'home/chrdk-home.css', output / 'css/chrdk-home.css')
        shutil.copyfile(HERE / 'home/chrdk-home.js', output / 'js/chrdk-home.js')
        (output / 'img').mkdir(exist_ok=True)
        shutil.copyfile(HERE.parents[2] / 'web/src/main/resources/site/hero.png', output / 'img/chrdk-hero.png')
        shutil.copyfile(args.nameless_root / 'LICENSE.txt', output / 'LICENSE-NamelessMC.txt')
    except Exception:
        shutil.rmtree(output)
        raise
    print(f'Created {output}; original template was not modified.')

if __name__ == '__main__':
    main()
