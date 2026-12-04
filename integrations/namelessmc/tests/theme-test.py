#!/usr/bin/env python3
import subprocess
import sys
import tempfile
from pathlib import Path

base = Path(__file__).resolve().parents[1]
source = Path(sys.argv[1]).resolve()
original = source / 'custom/templates/DefaultRevamp/template.php'
before = original.read_bytes()
with tempfile.TemporaryDirectory() as tmp:
    theme = Path(tmp) / 'CHRDKDark'
    command = [sys.executable, str(base / 'theme/build_theme.py'), str(source), str(theme)]
    subprocess.run(command, check=True)
    template = (theme / 'template.php').read_text()
    assert 'class CHRDKDark_Template' in template
    assert "'name' => 'CHRDKDark'" in template
    assert '$smartyDarkMode = true;' in template
    assert '/custom/templates/CHRDKDark/template_settings/settings.php' in template
    assert 'DefaultRevamp_Template' not in template
    assert 'id="darkmode"' not in (theme / 'footer.tpl').read_text()
    assert 'CHRDK dark Minecraft theme' in (theme / 'css/custom.css').read_text()
    assert (theme / 'widgets/minecraft_account.tpl').read_bytes() == (base / 'theme/widgets/minecraft_account.tpl').read_bytes()
    assert (theme / 'index.tpl').read_bytes() == (base / 'theme/home/index.tpl').read_bytes()
    assert (theme / 'css/chrdk-home.css').read_bytes() == (base / 'theme/home/chrdk-home.css').read_bytes()
    assert (theme / 'js/chrdk-home.js').read_bytes() == (base / 'theme/home/chrdk-home.js').read_bytes()
    assert (theme / 'img/chrdk-hero.png').is_file()
    assert (theme / 'LICENSE-NamelessMC.txt').is_file()
    assert original.read_bytes() == before
    assert subprocess.run(command, capture_output=True).returncode != 0
    assert (theme / 'template.php').read_text() == template
    assert original.read_bytes() == before
print('Theme build and non-overwrite checks passed')
