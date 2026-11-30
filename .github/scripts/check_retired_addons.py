#!/usr/bin/env python3
"""Остатки снятых аддонов: действующие исходники/ресурсы/вики, без стирания истории."""
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[2]
ALIASES = r"boss|bosses|bossy|bosss|bossadmin|bossesadmin|treasures|treasuresadmin|stream|streams|strimer|events|event|sobytiya|eventsadmin|queue|qjoin|ochered|lottery|lot|loto|lotteryadmin|lotadmin|party|pt|group|gruppa|pc|pchat|partychat|partyadmin|ref|referral|invite|refadmin|referraladmin|hunt|huntadmin|ohota|hunter|prof|profession|professions|professii|profadmin|professionsadmin|profsadmin|tier|tiers|tieradmin|tiersadmin|tiersmenu|kuznya"
PATTERNS = (
    re.compile(r"(?i)\bchrdk(?:ref|hunt|professions|tierforge)\.[a-z*][a-z0-9_.*-]*"),
    re.compile(r"(?iu)вход\s+без\s+очереди|queue\.(?:regular-limit|rank-priority)"),
    re.compile(r"(?i)chrdk[_-]?(?:bosses|treasures|streams|events|queue|lottery|party|referrals|hunt|professions|tier[_-]?forge)|ChrdkTreasureBookInfo|ChrdkTierApi|ForgeMaterialSource|ForgeMiningCompat"),
    re.compile(r"(?i)/(?:[a-z0-9_.-]+:)?(?:" + ALIASES + r")(?![a-z0-9_/-])"),
    re.compile(r"(?i)\b(?:bosses|treasures|streams|events|queue|lottery|party|referrals|hunt|professions|tierforge)\.html\b"),
    re.compile(r"(?i)(?:\bcommand|[\"']command[\"'])\s*:\s*[\"']?/?(?:[a-z0-9_.-]+:)?(?:"
               + ALIASES + r")(?![a-z0-9_/-])"),
)
RETIRED_PATHS = ("disasters", "wiki/disasters.md", "bosses", "treasures", "wiki/bosses.md", "wiki/treasures.md", "docs/TREASURES_ARSENAL.md", "streams", "wiki/streams.md", "events", "wiki/events.md", "queue", "wiki/queue.md", "lottery", "party", "referrals", "wiki/lottery.md", "wiki/party.md", "wiki/referrals.md", "hunt", "professions", "wiki/hunt.md", "wiki/professions.md", "tier-forge", "wiki/tierforge.md")
SOCIAL_RETIRED_PATHS = ("vk", "max", "tools/social", "wiki/vk.md", "wiki/social-link.md", "custom-items/resource-pack/assets/chrdk_vk")
GENERATED_DIRS = {"node_modules", "test-results", "playwright-report", "__pycache__"}
SUFFIXES = {".json", ".java", ".yml", ".yaml", ".md", ".py", ".js", ".html", ".gradle", ".properties"}
# Новая команда групп реализована в модуле гильдий; старый аддон, его
# пространства имён, страницы и остальные команды по-прежнему запрещены.
NEW_PARTY_COMMAND_PATHS = {"guilds/src/main/resources/plugin.yml",
                           "guilds/src/main/resources/messages.yml", "wiki/guilds.md"}


def active_files(root: Path) -> list[Path]:
    # Включая осиротевший модуль, который уже убрали из settings.gradle.
    trees = [root / "src/main", root / "wiki", root / "tools/wiki", root / "tools/social", root / "docs/social", *root.glob("*/src/main")]
    files = {p for tree in trees if tree.is_dir() for p in tree.rglob("*")
             if p.is_file() and p.suffix in SUFFIXES
             and not GENERATED_DIRS.intersection(p.relative_to(root).parts)}
    files.update(p for p in root.glob("*/build.gradle") if p.is_file())
    for name in ("settings.gradle", "build.gradle", "docs/RANKS-GUIDE.md", "docs/RANKS-DESIGN.md"):
        if (root / name).is_file():
            files.add(root / name)
    # Архивные release notes, аудиты и Java-тесты намеренно не входят в эти деревья.
    return sorted(p for p in files if p != root / "wiki/updates.md" and not (
        ("releases" in p.relative_to(root).parts or "prereleases" in p.relative_to(root).parts)
        and "social" in p.relative_to(root).parts) and not (
        p.parent == root / "src/main/resources" and (p.name.startswith("presentation-legacy") or p.name == "removal-messages-legacy-1.4.270.yml")
        and p.suffix == ".yml"))


def check(root: Path) -> list[str]:
    errors = [f"{name}: остался файл/каталог снятого аддона"
              for name in RETIRED_PATHS if (root / name).exists()]
    for name in SOCIAL_RETIRED_PATHS:
        path = root / name
        # Пустые каталоги Git не хранит; оставшийся Python bytecode — не исходный модуль.
        if path.is_symlink() or path.is_file() or (path.is_dir() and any(
                p.is_file() and not GENERATED_DIRS.intersection(p.relative_to(root).parts)
                for p in path.rglob("*"))):
            errors.append(f"{name}: остался файл/каталог снятого социального модуля")
    for path in active_files(root):
        relative = path.relative_to(root).as_posix()
        for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            if relative == "src/main/java/ru/cherdakmd/chrdkregister/api/MobRewardPolicy.java" and "NamespacedKey(" in line:
                continue # PDC старых мобов: защита сохранённых миров, не загрузка снятого аддона.
            if relative == "src/main/java/ru/cherdakmd/chrdkregister/api/ForgeMarketCatalog.java":
                continue # Замороженные гранты старых сделок: namespace чужой PDC без живого модуля.
            # Разрешаем только точное имя новой команды в её документации и
            # ресурсах. Другие совпадения на той же строке не игнорируются.
            forbidden = any(
                not (relative in NEW_PARTY_COMMAND_PATHS and match.group().lower() == "/party")
                for pattern in PATTERNS for match in pattern.finditer(line)
            )
            if forbidden:
                errors.append(f"{relative}:{number}: ссылка на снятый аддон: {line.strip()}")
            if relative == "settings.gradle" and re.search(
                    r"(?i)^\s*include\s+['\"](?:bosses|treasures|streams|events|queue|lottery|party|referrals|hunt|professions|tier-forge)['\"]", line):
                errors.append(f"{relative}:{number}: снятый модуль включён в сборку")
    # Социальный модуль снят; старые снимки настроек и история релизов могут
    # упоминать его, но актуальные игроковые инструкции и дефолты — нет.
    social_pattern = re.compile(
        r"(?i)https?://(?:www\.)?vk\.(?:com|ru|me)(?:/|\b)|%chrdksocial_[a-z0-9_]+%|"
        r"(?:^|[^a-z0-9_])/(?:vk|vkontakte|vkadmin|social|socialadmin|max)(?![a-z0-9_/-])|"
        r"\bsocial-access(?:-day)?\b"
    )
    social_files = [root / "src/main/resources" / name for name in
                    ("config.yml", "messages.yml", "plugin.yml", "server-menu-visuals.yml")]
    social_files.extend((root / "wiki").glob("*.md"))
    web_site = root / "web/src/main/resources/site"
    if web_site.is_dir():
        social_files.extend(p for p in web_site.rglob("*") if p.is_file() and p.suffix in SUFFIXES)
    for path in social_files:
        if not path.is_file() or path == root / "wiki/updates.md":
            continue
        for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            if social_pattern.search(line):
                errors.append(f"{path.relative_to(root).as_posix()}:{number}: ссылка на снятую социальную интеграцию")
    return errors


def main() -> int:
    errors = check(ROOT)
    if errors:
        print("Найдены остатки снятых аддонов:", file=sys.stderr)
        print("\n".join(errors), file=sys.stderr)
        return 1
    print("Снятые аддоны: остатки не найдены; разрешена только новая команда групп в ресурсах гильдий и её описании.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
