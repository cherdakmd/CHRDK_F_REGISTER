#!/usr/bin/env bash
set -euo pipefail
for file in integrations/namelessmc/modules/ChrdkReleases/*.php; do php -l "$file"; done
php integrations/namelessmc/tests/release-feed.php
php integrations/namelessmc/tests/forum-news-parser.php
for file in integrations/namelessmc/modules/ChrdkProfile/*.php; do php -l "$file"; done
php integrations/namelessmc/tests/game-profile-widget.php /tmp/Nameless-2.2.5
php -l integrations/namelessmc/site-rewards/RewardPolicy.php
php -l integrations/namelessmc/site-rewards/RewardLedger.php
php integrations/namelessmc/site-rewards/test-reward-policy.php
CHRDK_DISPOSABLE_MYSQL=true php integrations/namelessmc/site-rewards/test-reward-ledger-mysql.php
CHRDK_DISPOSABLE_MYSQL=true php integrations/namelessmc/site-rewards/test-reward-concurrency-mysql.php
for file in integrations/namelessmc/modules/ChrdkSkins/*.php integrations/namelessmc/modules/ChrdkSkins/pages/*.php; do php -l "$file"; done
php integrations/namelessmc/tests/skin-snapshot.php /tmp/Nameless-2.2.5
php integrations/namelessmc/tests/skin-urls-upstream.php /tmp/Nameless-2.2.5
php integrations/namelessmc/tests/skin-image.php /tmp/chrdk-skin-fixture.png
php integrations/namelessmc/tests/skin-cache.php
php integrations/namelessmc/tests/skin-mojang-origin.php
bash integrations/namelessmc/tests/skin-site-diagnostic.sh
python3 integrations/namelessmc/game-profile/patch_avatar_source.py /tmp/Nameless-2.2.5/core/classes/Avatars/AvatarSource.php /tmp/CHRDK-AvatarSource.php
php -l /tmp/CHRDK-AvatarSource.php
php integrations/namelessmc/tests/skin-avatar-upstream.php /tmp/Nameless-2.2.5 /tmp/CHRDK-AvatarSource.php
php integrations/namelessmc/tests/skin-avatar-disabled.php /tmp/Nameless-2.2.5 /tmp/CHRDK-AvatarSource.php
python3 integrations/namelessmc/tests/skin-route-test.py /tmp/Nameless-2.2.5
python3 integrations/namelessmc/tests/skin-load-test.py /tmp/Nameless-2.2.5
CHRDK_DISPOSABLE_MYSQL=true php integrations/namelessmc/tests/mysql-skin-snapshot.php
CHRDK_DISPOSABLE_MYSQL=true php integrations/namelessmc/tests/mysql-skin-widget-upstream.php /tmp/Nameless-2.2.5 /tmp/smarty-4.5.5
php integrations/namelessmc/tests/game-profile-registration.php /tmp/Nameless-2.2.5
CHRDK_DISPOSABLE_MYSQL=true php integrations/namelessmc/tests/mysql-game-profile-settings.php
CHRDK_DISPOSABLE_MYSQL=true php integrations/namelessmc/tests/mysql-game-profile-widget.php /tmp/Nameless-2.2.5
set -o pipefail
CHRDK_DISPOSABLE_MYSQL=true php integrations/namelessmc/tests/mysql-game-profile-upstream.php /tmp/Nameless-2.2.5 2>&1 | tee /tmp/chrdk-profile-upstream-test.log || { echo "::error title=Nameless upstream fixture::$(tail -20 /tmp/chrdk-profile-upstream-test.log | tr '\n' ' ')"; exit 1; }
php integrations/namelessmc/tests/forum-news-runner.php
CHRDK_DISPOSABLE_MYSQL=true php integrations/namelessmc/tests/mysql-forum-news.php
CHRDK_DISPOSABLE_MYSQL=true php integrations/namelessmc/tests/mysql-forum-news-settings.php
CHRDK_DISPOSABLE_MYSQL=true php integrations/namelessmc/tests/mysql-forum-news-module.php /tmp/Nameless-2.2.5
php integrations/namelessmc/tests/nameless-contract.php /tmp/Nameless-2.2.5
php integrations/namelessmc/tests/widget-registration.php /tmp/Nameless-2.2.5
CHRDK_DISPOSABLE_MYSQL=true php integrations/namelessmc/tests/mysql-widget-registration.php /tmp/Nameless-2.2.5
