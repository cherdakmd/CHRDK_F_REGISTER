#!/usr/bin/env bash
set -euo pipefail
python3 integrations/namelessmc/tests/theme-test.py /tmp/Nameless-2.2.5
python3 integrations/namelessmc/theme/build_theme.py /tmp/Nameless-2.2.5 /tmp/CHRDKDark
php -l /tmp/CHRDKDark/template.php
php -l /tmp/CHRDKDark/template_settings/settings.php
php integrations/namelessmc/tests/home-smarty.php /tmp/smarty-4.5.5 /tmp/chrdk-home-fixture.html
php integrations/namelessmc/tests/skin-smarty.php /tmp/smarty-4.5.5 /tmp/chrdk-skin-fixture
php integrations/namelessmc/tests/forum-news-smarty.php /tmp/smarty-4.5.5
