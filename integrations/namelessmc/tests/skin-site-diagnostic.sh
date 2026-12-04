#!/usr/bin/env bash
set -euo pipefail
root="$(mktemp -d)"
trap 'rm -rf "$root"' EXIT
mkdir -p "$root/cache" "$root/core/classes/Avatars"
cp /tmp/Nameless-2.2.5/core/classes/Avatars/AvatarSource.php "$root/core/classes/Avatars/AvatarSource.php"
cp integrations/namelessmc/game-profile/site-skin-diagnostic.php "$root/probe.php"
output="$(php "$root/probe.php")"
printf '%s\n' "$output"
grep -Fx 'Nameless file: MATCH' <<< "$output"
grep -Fx 'Cache: OK' <<< "$output"
grep -Fx 'Mojang: OK (HTTP 200)' <<< "$output"
second="$(php "$root/probe.php")"
grep -Fx 'Mojang: OK (HTTP 200)' <<< "$second"
test "$(find "$root/cache" -type f | wc -l)" -eq 1
printf 'Diagnostic output, one-time marker, and public Mojang fetch passed in disposable fixture\n'
