#!/usr/bin/env bash
# Релиз «со всеми плагинами» CHRDK.
#
# Собирает ядро + все модули-плагины, пакует chrdk-plugins-<version>.zip,
# отдельный chrdk-vk-<version>.jar и чек-суммы SHA256, затем (при --publish)
# создаёт GitHub release с тегом v<version>.
#
# Требования: JDK 25, доступ к репозиториям зависимостей
# (mavenCentral, papermc, purpurmc, extendedclip, luckperms, jitpack),
# и — только для --publish — `gh` с авторизованным токеном.
#
# Использование:
#   ./scripts/release.sh                # собрать dist/ без publish
#   ./scripts/release.sh --publish      # собрать + создать GitHub release
#   ./scripts/release.sh --publish --prerelease --notes "текст"
#   SKIP_TESTS=1 ./scripts/release.sh   # без запуска тестов

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PUBLISH=0
PRERELEASE=0
NOTES="Авторелиз CHRDK: ядро + все плагины."
while [[ $# -gt 0 ]]; do
  case "$1" in
    --publish) PUBLISH=1; shift ;;
    --prerelease) PRERELEASE=1; shift ;;
    --notes) NOTES="$2"; shift 2 ;;
    *) echo "Неизвестный параметр: $1" >&2; exit 2 ;;
  esac
done

# --- версия ---
VERSION="$(grep -m1 '^plugin_version=' gradle.properties | cut -d= -f2 | tr -d '[:space:]')"
if [[ -z "$VERSION" ]]; then
  echo "Ошибка: plugin_version не найден в gradle.properties" >&2
  exit 1
fi
echo "== CHRDK релиз $VERSION =="

# --- сборка ---
GRADLE_ARGS=(build)
[[ "${SKIP_TESTS:-0}" == "1" ]] && GRADLE_ARGS+=(-x test)
echo "-- ./gradlew ${GRADLE_ARGS[*]} --"
./gradlew "${GRADLE_ARGS[@]}"

# --- сборка jars ---
DIST="$ROOT/dist"
rm -rf "$DIST"
mkdir -p "$DIST"

CORE="$ROOT/build/libs/chrdk-core-$VERSION.jar"
if [[ ! -f "$CORE" ]]; then
  echo "Ошибка: не найден ядро $CORE" >&2
  exit 1
fi

# Все плагины-аддоны (archivesName из build.gradle модуля).
MODULES=(
  diamond-shop daily-rewards teleports enchants artifacts achievements
  skills common-goals claims ranks cosmetics battlepass quests guilds
  disasters mobs generator anticheat
)
JARS=("$CORE")
for m in "${MODULES[@]}"; do
  name="$(grep -m1 'archivesName' "$m/build.gradle" | sed 's/.*= *//' | tr -d "'\"")"
  jar="$ROOT/$m/build/libs/${name}-${VERSION}.jar"
  if [[ ! -f "$jar" ]]; then
    echo "Ошибка: не найден $jar" >&2
    exit 1
  fi
  JARS+=("$jar")
  echo "  + $name"
done

# --- chrdk-plugins-<version>.zip (все плагины, плоский корень) ---
ZIP="$DIST/chrdk-plugins-${VERSION}.zip"
rm -f "$ZIP"
# Архивируем по относительному пути от корня репозитория (плоский корень в zip).
ZIP_ARGS=()
for jar in "${JARS[@]}"; do
  ZIP_ARGS+=("${jar#"$ROOT"/}")
done
(cd "$ROOT" && zip -q "$ZIP" "${ZIP_ARGS[@]}")

# --- отдельный vk-jar (по конвенции релизов: chrdk-vk-<version>.jar) ---
VK_NAME="$(grep -m1 'archivesName' vk/build.gradle | sed 's/.*= *//' | tr -d "'\"")"
VK_JAR="$ROOT/vk/build/libs/${VK_NAME}-${VERSION}.jar"
if [[ ! -f "$VK_JAR" ]]; then
  echo "Ошибка: не найден $VK_JAR" >&2
  exit 1
fi
cp "$VK_JAR" "$DIST/chrdk-vk-${VERSION}.jar"

# --- чек-суммы ---
SUMS="$DIST/chrdk-${VERSION}-SHA256SUMS.txt"
(cd "$DIST" && sha256sum "chrdk-plugins-${VERSION}.zip" "chrdk-vk-${VERSION}.jar" > "$SUMS")

echo "-- Артефакты готовы: $DIST -"
ls -la "$DIST"

if [[ "$PUBLISH" == "1" ]]; then
  TAG="v${VERSION}"
  echo "-- Публикация релиза $TAG --"
  if gh release view "$TAG" >/dev/null 2>&1; then
    echo "Релиз $TAG уже существует; upload:" >&2
    gh release upload "$TAG" "$ZIP" "$DIST/chrdk-vk-${VERSION}.jar" "$SUMS"
  else
    gh release create "$TAG" \
      --title "CHRDK $VERSION — все плагины" \
      --notes "$NOTES" \
      "$ZIP" "$DIST/chrdk-vk-${VERSION}.jar" "$SUMS"
  fi
  if [[ "$PRERELEASE" == "1" ]]; then
    # gh release create не имеет флага --prerelease; задаём через API-правку тега.
    gh api -X POST "repos/$(gh repo view --json nameWithOwner -q .nameWithOwner)/releases/tags/$TAG" \
      -f prerelease=true >/dev/null
    echo "Релиз отмечен pre-release."
  fi
fi

echo "Готово: chrdk-plugins-${VERSION}.zip + chrdk-vk-${VERSION}.jar + SHA256SUMS"
