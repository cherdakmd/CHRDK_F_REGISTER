"""The release guard must reject missing, duplicate, broken and mixed-version JARs."""
import json
from pathlib import Path
import tempfile
import unittest
import zipfile
from verify_release import expected_plugins, scalar, standalone_plugins, verify, verify_standalone_jar


class ReleaseValidationTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.directory = Path(self.tmp.name)
        (self.directory / "ОБНОВЛЕНИЕ.txt").write_text("Порядок обновления", encoding="utf-8")

    def jar(self, filename, name="Core", version="1.4.189", descriptor=True):
        with zipfile.ZipFile(self.directory / filename, "w") as archive:
            if descriptor:
                archive.writestr("plugin.yml", f"name: '{name}'\nversion: {version}\n")
            archive.writestr("dummy.class", b"test fixture")

    def test_complete_release(self):
        self.jar("core.jar")
        self.jar("addon.jar", "Addon")
        self.assertEqual({"Core", "Addon"}, set(verify(self.directory, "1.4.189", {"Core", "Addon"})))

    def test_missing_or_unexpected_module(self):
        self.jar("core.jar")
        for expected in ({"Core", "Addon"}, {"Addon"}):
            with self.subTest(expected=expected), self.assertRaises(ValueError):
                verify(self.directory, "1.4.189", expected)

    def test_independent_profile_is_rejected_from_full_bundle(self):
        self.jar("core.jar", "CHRDK_Core")
        self.assertEqual({"CHRDK_Core"}, set(verify(self.directory, "1.4.189", {"CHRDK_Core"})))
        self.jar("profile.jar", "ChrdkProfileBridge")
        with self.assertRaisesRegex(ValueError, "unexpected=.*ChrdkProfileBridge"):
            verify(self.directory, "1.4.189", {"CHRDK_Core"})

    def test_mixed_versions(self):
        self.jar("core.jar", version="1.4.188")
        with self.assertRaisesRegex(ValueError, "version"):
            verify(self.directory, "1.4.189", {"Core"})

    def test_duplicate_plugin(self):
        self.jar("core.jar")
        self.jar("copy.jar")
        with self.assertRaisesRegex(ValueError, "duplicate"):
            verify(self.directory, "1.4.189", {"Core"})

    def test_descriptor_required(self):
        self.jar("core.jar", descriptor=False)
        with self.assertRaisesRegex(ValueError, "plugin.yml"):
            verify(self.directory, "1.4.189", {"Core"})

    def test_broken_jar(self):
        (self.directory / "core.jar").write_bytes(b"not a zip")
        with self.assertRaises(zipfile.BadZipFile):
            verify(self.directory, "1.4.189", {"Core"})

    def test_memo_required(self):
        self.jar("core.jar")
        (self.directory / "ОБНОВЛЕНИЕ.txt").unlink()
        with self.assertRaisesRegex(ValueError, "ОБНОВЛЕНИЕ"):
            verify(self.directory, "1.4.189", {"Core"})

    def test_snapshot_is_not_a_stable_release(self):
        self.jar("core.jar")
        with self.assertRaises(ValueError):
            verify(self.directory, "1.4.189-SNAPSHOT", {"Core"})

    def test_fishing_candidate_requires_vk_and_fishing_at_the_same_version(self):
        expected = {"CHRDK_Core", "CHRDK_Skills", "CHRDK_Fishing", "CHRDK_VK"}
        self.jar("core.jar", "CHRDK_Core", "2.0.26-rc.3")
        self.jar("skills.jar", "CHRDK_Skills", "2.0.26-rc.3")
        self.jar("fishing.jar", "CHRDK_Fishing", "2.0.26-rc.3")
        with self.assertRaisesRegex(ValueError, "CHRDK_VK"):
            verify(self.directory, "2.0.26-rc.3", expected)
        self.jar("vk.jar", "CHRDK_VK", "2.0.26-rc.2")
        with self.assertRaisesRegex(ValueError, "version"):
            verify(self.directory, "2.0.26-rc.3", expected)
        self.jar("vk.jar", "CHRDK_VK", "2.0.26-rc.3")
        self.assertEqual(expected, set(verify(self.directory, "2.0.26-rc.3", expected)))

    def test_standalone_jar_validation(self):
        self.jar("chrdk-vk-1.4.268.jar", name="CHRDK_VK", version="1.4.268")
        self.assertEqual(
            "chrdk-vk-1.4.268.jar",
            verify_standalone_jar(self.directory / "chrdk-vk-1.4.268.jar", "CHRDK_VK", "1.4.268"),
        )
        with self.assertRaisesRegex(ValueError, "name"):
            verify_standalone_jar(self.directory / "chrdk-vk-1.4.268.jar", "CHRDK_Core", "1.4.268")
        with self.assertRaisesRegex(ValueError, "version"):
            verify_standalone_jar(self.directory / "chrdk-vk-1.4.268.jar", "CHRDK_VK", "1.4.267")

    def test_current_update_memo_matches_version_and_distribution(self):
        import re
        root = Path(__file__).resolve().parents[2]
        version = re.search(r"^plugin_version=(.+)$", (root / "gradle.properties").read_text(), re.M).group(1)
        memo = (root / "docs/releases/update-memo.txt").read_text(encoding="utf-8")
        current = memo.split("Ниже — предыдущие изменения", 1)[0]
        # 2.0.x: блок мемо описывает полный комплект и ключевые пункты своего выпуска.
        current_kits = {
            "2.0.4": ("HOTFIX", "19 JAR одной версии", "chrdk-vk-2.0.4.jar",
                      "chrdk-disasters-2.0.4.jar", "Mine Treasure", "welcome-gifts.json", "личная"),
            "2.0.5": ("19 JAR одной версии", "chrdk-vk-2.0.5.jar",
                      "chrdk-disasters-2.0.5.jar", "Mine Treasure", "shop-data.json",
                      "карантин", "наковальни", "Книги чар выведены"),
            "2.0.6": ("19 JAR одной версии", "chrdk-vk-2.0.6.jar",
                      "chrdk-disasters-2.0.6.jar", "Mine Treasure", "Зелья опыта",
                      "Карточки статистики", "4rdk.ru-mc.ru"),
            "2.0.7": ("19 JAR одной версии", "chrdk-vk-2.0.7.jar",
                      "chrdk-disasters-2.0.7.jar", "Mine Treasure", "cooldown-seconds",
                      "%left%", "без паузы"),
            "2.0.8": ("20 JAR одной версии", "chrdk-vk-2.0.8.jar",
                      "chrdk-disasters-2.0.8.jar", "Mine Treasure", "тиры мобов",
                      "элитные", "523 662", "вкладка «Зелья»"),
            "2.0.9": ("20 JAR одной версии", "chrdk-vk-2.0.9.jar",
                      "chrdk-disasters-2.0.9.jar", "Mine Treasure", "10 тиров",
                      "особый лут", "по-русски", "сквозь блоки"),
            "2.0.9.1": ("20 JAR одной версии", "chrdk-vk-2.0.9.1.jar",
                        "chrdk-disasters-2.0.9.1.jar", "Mine Treasure", "loot-chance",
                        "Infernal-Mobs", "частиц"),
            "2.0.10": ("20 JAR одной версии", "chrdk-vk-2.0.10.jar",
                       "chrdk-disasters-2.0.10.jar", "Mine Treasure", "перерождением",
                       "ветки билда", "конвертирован в очки атрибутов", "потолком тира"),
            "2.0.11": ("20 JAR одной версии", "chrdk-vk-2.0.11.jar",
                       "chrdk-disasters-2.0.11.jar", "Mine Treasure", "150 уровней",
                       "48 ⛁ в /bal", "схема v2", "×4.5 урона"),
            "2.0.12": ("20 JAR одной версии", "chrdk-vk-2.0.12.jar",
                       "chrdk-disasters-2.0.12.jar", "Mine Treasure", "+1 уровень",
                       "+48 ⛁", "messages v9", "мёртвого опыта"),
            "2.0.13": ("20 JAR одной версии", "chrdk-vk-2.0.13.jar",
                       "chrdk-disasters-2.0.13.jar", "Mine Treasure", "skill-crystals",
                       "milestone-awards.json", "копируется при первом запуске",
                       "могут выдаться повторно"),
            "2.0.14": ("21 JAR одной версии", "chrdk-vk-2.0.14.jar",
                       "chrdk-disasters-2.0.14.jar", "Mine Treasure", "CHRDK_Generator",
                       "Плавильщик Жар", "generator.json", "Перерождение сбрасывает"),
            "2.0.15": ("22 JAR одной версии", "chrdk-vk-2.0.15.jar",
                       "chrdk-disasters-2.0.15.jar", "Mine Treasure", "CHRDK_Anticheat",
                       "chrdk-grim-configs-2.0.15.zip", "flags.jsonl", "punishments.yml"),
            # Питомцы и доска заказов сняты: в общем ZIP 19 JAR (expected_plugins),
            # chrdk-disasters больше не прикрепляется к релизам.
            "2.0.16": ("19 JAR одной версии", "chrdk-vk-2.0.16.jar",
                       "Mine Treasure", "chrdk-grim-configs-2.0.16.zip", "Слияние титанов",
                       "vanilla-level-cap", "не режутся", "до потолка 10"),
            "2.0.17": ("19 JAR одной версии", "chrdk-vk-2.0.17.jar",
                       "Mine Treasure", "chrdk-grim-configs-2.0.17.zip", "Пробуждение кристаллов",
                       "skill-consumables.json", "improve.max-per-item", "только название и уровень"),
            "2.0.18": ("18 JAR одной версии", "chrdk-vk-2.0.18.jar",
                       "Mine Treasure", "chrdk-grim-configs-2.0.18.zip", "CHRDK Treasure Addon",
                       "Сокровища Бесплодных земель", "Редкости снаряжения", "акшнбаре"),
            "2.0.19": ("18 JAR одной версии", "chrdk-vk-2.0.19.jar", "Mine Treasure",
                       "Профили, друзья и группы", "Генератор", "тестовом сервере"),
            "2.0.20": ("19 JAR одной версии", "chrdk-vk-2.0.20.jar", "Mine Treasure",
                       "Полный серверный smoke не проведён", "Приватное свечение пати"),
            "2.0.20-rc.2": ("19 JAR одной версии", "chrdk-vk-2.0.20-rc.2.jar", "Mine Treasure",
                            "ТОЛЬКО тестовый кандидат", "не проведён", "Приватное свечение пати"),
            "2.0.20-rc.1": ("19 JAR одной версии", "chrdk-vk-2.0.20-rc.1.jar", "Mine Treasure",
                            "ТОЛЬКО тестовый кандидат", "CHRDK_CustomItems", "не проведён"),
        }
        manifest_path = root / "docs" / "releases" / f"{version}.json"
        if manifest_path.exists():
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
            if manifest.get("kind") == "standalone" and version not in {"2.0.2-rc.7"}:
                self.assertIn(f"Комплект {version}", current)
                self.assertIn(f"{manifest['archive']}-{version}.jar", current)
                self.assertIn("общего ZIP", current)
                return
        if version in current_kits:
            self.assertIn(f"CHRDK {version}", current)
            for marker in current_kits[version]:
                self.assertIn(marker, current)
            return
        self.assertIn(f"Комплект {version}", current)
        # v1.5.2-rc.2 уже опубликован: его ZIP физически содержит 22 JAR.
        # Модуль disasters добавлен в ветку после этого пререлиза и войдёт
        # только в следующий комплект, поэтому историческую памятку не трогаем.
        # После bump plugin_version эта оговорка перестаёт действовать и тест
        # снова требует полный набор модулей из settings.gradle.
        module_prereleases = {f"2.0.2-rc.{number}": "chrdk-diamond-shop" for number in (1, 2, 3, 4, 5, 6)}
        module_prereleases["2.0.2-rc.7"] = "chrdk-core"
        if version in module_prereleases:
            self.assertIn(f"только {module_prereleases[version]}-{version}.jar", current)
            self.assertIn("Общего ZIP нет", current)
            self.assertIn("остальные плагины остаются 2.0.1", current)
        else:
            published_kits = {"1.5.2-rc.2": 22}
            jars = published_kits.get(version, len(expected_plugins(root)))
            self.assertIn(f"{jars} JAR одной версии", current)
            self.assertIn("CHRDK_Queue", current)
            self.assertIn("plugins/update/", current)
            self.assertIn("вручную", current)
            self.assertIn(f"chrdk-vk-{version}.jar", current)

    def test_numbered_rc_archive_is_valid_but_arbitrary_suffixes_are_not(self):
        self.jar("core.jar", version="1.4.281-rc.1")
        self.assertEqual({"Core"}, set(verify(self.directory, "1.4.281-rc.1", {"Core"})))
        (self.directory / "core.jar").unlink()
        self.jar("fix.jar", version="1.5.2-fix")
        self.assertEqual({"Core"}, set(verify(self.directory, "1.5.2-fix", {"Core"})))
        for version in ("1.4.281-rc.0", "1.4.281-beta", "1.4.281-rc.x", "1.4.281-rc.-1"):
            with self.subTest(version=version), self.assertRaises(ValueError):
                verify(self.directory, version, {"Core"})

    def test_build_and_release_do_not_depend_on_archived_wiki(self):
        root = Path(__file__).resolve().parents[2]
        build = (root / '.github/workflows/build.yml').read_text(encoding='utf-8')
        release = (root / '.github/workflows/release.yml').read_text(encoding='utf-8')
        for workflow in (build, release):
            self.assertNotIn('tools/wiki', workflow)
            self.assertNotIn('actions/deploy-pages', workflow)
            self.assertIn('check_retired_addons.py', workflow)
            self.assertIn('tools/trademc/build.py --check', workflow)
            self.assertIn('.github/scripts/gradle_build.py', workflow)
        self.assertNotIn('\n  wiki:', build)
        self.assertNotIn('actions/upload-pages-artifact', build)
        self.assertIn('name: Purpur 26.3 / Java 25', build)
        self.assertIn('Verify release tag or dry-run confirmation', release)

    def test_rc_workflow_never_publishes_as_stable(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/release.yml").read_text()
        self.assertIn("RC can only be published as a GitHub prerelease", workflow)
        updater = (root / "src/main/java/ru/cherdakmd/chrdkregister/PluginUpdateService.java").read_text()
        self.assertIn("prerelease", updater)

    def test_source_modules_have_unique_names(self):
        root = Path(__file__).resolve().parents[2]
        names = expected_plugins(root)
        self.assertIn("CHRDK_Core", names)
        self.assertIn("CHRDK_BattlePass", names)
        self.assertIn("CHRDK_Mobs", names)
        self.assertIn("CHRDK_Generator", names, "новый модуль п.31 — личный генератор")
        self.assertIn("CHRDK_Anticheat", names, "шаг 2 античита — мост CHRDK_Anticheat")
        self.assertNotIn("CHRDK_Professions", names)
        self.assertNotIn("CHRDK_Hunt", names)
        self.assertNotIn("CHRDK_Classes", names, "модуль классов вырезан в п.29")
        self.assertNotIn("CHRDK_TierForge", names, "модуль тиров и кузни полностью вырезан")
        self.assertIn("CHRDK_CustomItems", names, "экспериментальный аддон кастомных предметов")
        self.assertEqual(19, len(names), "общий комплект не включает независимо выпускаемый profile bridge")
        self.assertNotIn("ChrdkProfileBridge", names)
        self.assertIn("include 'profile'", (root / "settings.gradle").read_text())
        self.assertEqual("ChrdkProfileBridge", scalar(
            (root / 'profile/src/main/resources/plugin.yml').read_text(encoding='utf-8'), 'name'))
        self.assertIn("! -path './profile/build/libs/*'", (root / '.github/workflows/release.yml').read_text())
        self.assertNotIn("CHRDK_Orders", names, "доска заказов полностью снята")
        self.assertNotIn("CHRDK_VK", names, "CHRDK_VK публикуется отдельно, а не внутри общего ZIP")
        self.assertNotIn("CHRDK_Disasters", names, "CHRDK_Disasters не входит в общий ZIP и больше не прикрепляется к релизам")
        self.assertEqual({}, standalone_plugins(root))
        self.assertNotIn("CHRDK_Bosses", names)
        self.assertNotIn("CHRDK_Treasures", names)
        self.assertNotIn("CHRDK_Streams", names)
        for retired in ("CHRDK_Events", "CHRDK_Lottery", "CHRDK_Party", "CHRDK_Referrals"):
            self.assertNotIn(retired, names)
        self.assertNotIn("CHRDK_Events", names)
        self.assertNotIn("CHRDK_Queue", names)


class ReleaseWorkflowContractTest(unittest.TestCase):
    def test_sixty_roadmap_criteria_are_separately_accounted_for(self):
        import re
        root = Path(__file__).resolve().parents[2]
        source = (root / "docs/roadmaps/mobs-enchants-60.md").read_text()
        for prefix, expected in (("I", 25), ("N", 35)):
            rows = re.findall(r"^\| (" + prefix + r"\d{2}) \|.*\| Реализовано \d+ \|$", source, re.M)
            self.assertEqual(len(set(rows)), expected)
            self.assertEqual(len(rows), expected)

    def test_release_and_prerelease_triggers_are_not_limited_to_major_one(self):
        root = Path(__file__).resolve().parents[2]
        release = (root / ".github/workflows/release.yml").read_text()
        self.assertIn("startsWith(github.event.release.tag_name, 'v')", release)
        self.assertNotIn("startsWith(github.event.release.tag_name, 'v1.')", release)

    def test_standalone_release_requires_manifest_selected_plugin(self):
        import json
        root = Path(__file__).resolve().parents[2]
        release = (root / ".github/workflows/release.yml").read_text()
        manifest = json.loads((root / "docs/releases/2.0.2-rc.7.json").read_text())
        self.assertEqual(("standalone", "core", "CHRDK_Core"),
                         (manifest["kind"], manifest["module"], manifest["plugin"]))
        self.assertIn("Pack manifest-selected standalone plugin", release)
        self.assertIn("verify_release.py --standalone", release)
        self.assertIn("steps.release-spec.outputs.kind == 'standalone'", release)
        self.assertIn("steps.release-spec.outputs.kind == 'full'", release)
        self.assertNotIn("Pack DiamondShop-only prerelease", release)
        self.assertNotIn("steps.verify-version.outputs.version == '2.0.2-rc.7'", release)
        attach = release.split("name: Attach manifest-verified release assets", 1)[1]
        self.assertIn("steps.release-spec.outputs.kind", attach)
        self.assertIn('"${{ env.standalone_jar }}" "${{ env.standalone_checksums }}"', attach)

    def test_memo_is_external_so_run_step_stays_below_github_limit(self):
        root = Path(__file__).resolve().parents[2]
        source = (root / ".github/workflows/release.yml").read_text()
        self.assertIn("cp docs/releases/update-memo.txt", source)
        import re
        notes = re.search(r"1\.4\.\{200,201,\{220\.\.(\d+)\}\}\.md", source)
        self.assertIsNotNone(notes, "Release должен включать подробные инструкции перехода")
        version = re.search(r"^plugin_version=(\d+)\.(\d+)(?:\.(\d+))?(?:\.(\d+))?(?:-rc\.[1-9]\d*|-fix)?$", (root / "gradle.properties").read_text(), re.M)
        self.assertIsNotNone(version)
        major, minor = int(version.group(1)), int(version.group(2))
        patch = int(version.group(3) or 0)
        if (major, minor) == (1, 4):
            self.assertGreaterEqual(int(notes.group(1)), patch,
                                    "Инструкция текущего релиза должна войти в ZIP")
        else:
            # Минорный выпуск лежит вне жёсткого списка 1.4.200..289: workflow
            # обязан дописать его заметки в ОБНОВЛЕНИЕ.txt отдельно.
            self.assertIn('docs/releases/${version}.md', source,
                          "Заметки минорного выпуска должны входить в ZIP")
        self.assertIn("! -name 'chrdk-vk-*.jar'", source)
        self.assertIn("! -name 'chrdk-disasters-*.jar'", source)
        self.assertIn('unzip -t "chrdk-plugins-${version}.zip"', source)
        self.assertIn('python3 .github/scripts/pack_release.py release "$version" "chrdk-plugins-${version}.zip"', source)
        self.assertNotIn('--standalone "chrdk-vk-${version}.jar" CHRDK_VK "$version"', source)
        self.assertNotIn('--standalone "chrdk-disasters-${version}.jar" CHRDK_Disasters "$version"', source,
                         "chrdk-disasters не развивается и не прикрепляется к релизам")
        self.assertNotIn("zip -j -9", source)
        self.assertNotIn("--zip", source)
        self.assertIn("Attach manifest-verified release assets", source)
        self.assertNotIn("${{ env.vk_jar }}", source)
        self.assertNotIn("${{ env.disasters_jar }}", source,
                         "chrdk-disasters не входит ни в dry-run комплект, ни в приложенные ассеты")
        # GitHub limits each run script to 21000 characters. Avoid parsing YAML/dependencies.
        for section in source.split("run: |\n")[1:]:
            script = section.split("\n      - name:", 1)[0]
            self.assertLess(len(script), 21000)
        self.assertTrue((root / "docs/releases/update-memo.txt").read_text().startswith("CHRDK"))

    def test_experimental_item_pack_is_checksummed_and_distributed(self):
        root = Path(__file__).resolve().parents[2]
        source = (root / ".github/workflows/release.yml").read_text()
        self.assertIn('unzip -t "chrdk-custom-items-pack-${version}.zip"', source)
        self.assertIn('sha1sum -c "chrdk-custom-items-pack-${version}.sha1"', source)
        self.assertIn('sha256sum "chrdk-custom-items-pack-${version}.zip" "chrdk-custom-items-pack-${version}.sha1" >> "$checksums"', source)
        for name in ("item_pack", "item_pack_sha1"):
            self.assertIn("${{ env." + name + " }}", source.split("Upload full dry-run release candidate", 1)[1])
            self.assertIn("${{ env." + name + " }}", source.split("name: Attach manifest-verified release assets", 1)[1])

    def test_grim_configs_are_release_assets(self):
        root = Path(__file__).resolve().parents[2]
        source = (root / ".github/workflows/release.yml").read_text()
        self.assertIn('python3 .github/scripts/pack_grim_configs.py anticheat/grim "chrdk-grim-configs-${version}.zip"', source)
        self.assertIn('"chrdk-grim-configs-${version}.zip" > "$checksums"', source)
        self.assertIn('"${{ env.grim_configs }}"', source)
        self.assertIn("${{ env.grim_configs }}", source.split("Upload full dry-run release candidate", 1)[1])
        self.assertIn('"${{ env.grim_configs }}"', source.split("name: Attach manifest-verified release assets", 1)[1])
        grim = root / "anticheat" / "grim"
        self.assertEqual({"config.yml", "punishments.yml", "README.md"},
                         {path.name for path in grim.iterdir() if path.is_file()},
                         "к релизу прикладываются все файлы эталона Grim-конфигов")

    def test_release_has_dry_run_checksums_and_publish_gate(self):
        root = Path(__file__).resolve().parents[2]
        source = (root / ".github/workflows/release.yml").read_text()
        self.assertIn("workflow_dispatch:", source)
        self.assertIn("CONFIRM_VERSION: ${{ inputs.version }}", source)
        self.assertIn('if [[ "$CONFIRM_VERSION" != "$plugin_version" ]]', source)
        self.assertIn("Dry-run only:", source)
        self.assertIn("if: github.event_name == 'workflow_dispatch'", source)
        self.assertIn("if: github.event_name == 'release'", source)
        self.assertIn('sha256sum -c "$checksums"', source)
        self.assertIn("chrdk-${version}-SHA256SUMS.txt", source)

    def test_all_archive_tasks_are_reproducible(self):
        root = Path(__file__).resolve().parents[2]
        source = (root / "build.gradle").read_text()
        self.assertIn("tasks.withType(AbstractArchiveTask).configureEach", source)
        self.assertIn("preserveFileTimestamps = false", source)
        self.assertIn("reproducibleFileOrder = true", source)


if __name__ == "__main__":
    unittest.main()
