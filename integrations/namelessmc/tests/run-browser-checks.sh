#!/usr/bin/env bash
set -euo pipefail
export CHROME_BIN="$(command -v google-chrome || command -v google-chrome-stable)"
curl --fail --silent --show-error --location -o /tmp/skinview3d.tgz https://registry.npmjs.org/skinview3d/-/skinview3d-3.0.0-alpha.1.tgz
echo '3dfc53a7d1866c4a6825c985648395dc9d10eb2be80d220c7fd9cb5e8be9178e  /tmp/skinview3d.tgz' | sha256sum -c -
tar -xzf /tmp/skinview3d.tgz -C /tmp package/bundles/skinview3d.bundle.js package/assets/minecraft.woff2
set -o pipefail
node integrations/namelessmc/tests/skin-browser.cjs /tmp/chrdk-skin-fixture /tmp/package/bundles/skinview3d.bundle.js /tmp/chrdk-skin-fixture.png /tmp/package/assets/minecraft.woff2 2>&1 | tee /tmp/chrdk-skin-browser.log || { echo "::error title=Skin browser fixture::$(tail -20 /tmp/chrdk-skin-browser.log | tr '\n' ' ')"; exit 1; }

node integrations/namelessmc/tests/skin-cold-browser.cjs /tmp/Nameless-2.2.5 /tmp/chrdk-skin-fixture.png 2>&1 | tee /tmp/chrdk-skin-cold.log || { echo "::error title=Cold avatars browser fixture::$(tail -20 /tmp/chrdk-skin-cold.log | tr '\n' ' ')"; exit 1; }
