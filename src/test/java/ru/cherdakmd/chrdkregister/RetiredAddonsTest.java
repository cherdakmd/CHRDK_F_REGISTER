package ru.cherdakmd.chrdkregister;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

/** Удалённые модули не рекламируются; старые личные настройки читаются без сдвига. */
class RetiredAddonsTest {
    @TempDir Path directory;
    private LabelPreferences load(String json) throws Exception {
        Files.writeString(directory.resolve("labels.json"), json);
        return reload();
    }
    private LabelPreferences reload() {
        var preferences = new LabelPreferences(directory, Logger.getAnonymousLogger());
        preferences.load(); return preferences;
    }
    @Test void exactIdentifiersDoNotDisableVanillaMechanics() {
        for (String id : List.of("bosses", "Treasures", " treasures ", "hunt", "professions")) assertTrue(RetiredAddons.source(id));
        for (String id : List.of("CHRDK_Bosses", " chrdk_treasures ", "CHRDK_Hunt", " chrdk_professions ")) assertTrue(RetiredAddons.plugin(id));
        assertFalse(RetiredAddons.source(null)); assertFalse(RetiredAddons.plugin("bosses"));
        for (String id : List.of("bossbar", "fishing-treasure")) assertFalse(RetiredAddons.source(id));
        for (String command : List.of("boss menu", "/bosses", "bossy", "bosss", "bossesadmin stop", "bossadmin", "hunt", "profession", "profadmin", "treasuresadmin reload", "/chrdk_treasures:treasures"))
            assertTrue(RetiredAddons.command(command), command);
        for (String command : List.of("minecraft:bossbar list", "hunt_other", "treasures_other", "", "shop buy boss"))
            assertFalse(RetiredAddons.command(command), command);
    }
    @Test void removedSocialIntegrationIsHiddenEvenFromOldConfiguration() {
        assertTrue(RetiredAddons.plugin("CHRDK_VK"));
        assertTrue(RetiredAddons.permission("chrdksocial.use"));
        assertTrue(RetiredAddons.command("/vk link"));
        assertTrue(RetiredAddons.command("/social status"));
        assertTrue(RetiredAddons.announcement("Связать аккаунт: /vk link"));
        assertFalse(RetiredAddons.command("socialspy"));
        assertFalse(RetiredAddons.command("otherplugin:link"));
        assertFalse(RetiredAddons.command("unlink"));
        assertFalse(RetiredAddons.command("link"));
        assertTrue(RetiredAddons.command("chrdk_vk:link"));
        assertFalse(RetiredAddons.announcement("/otherplugin:link"));
    }
    @Test void customizedMenuHidesRetiredEntriesEvenWhenOldPluginAndPermissionsArePresent() {
        for (String plugin : List.of("CHRDK_Bosses", "CHRDK_Treasures")) {
            var entry = new ServerMenuSettings.Entry(-1, Material.PAPER, "custom", "", "custom", plugin, "");
            assertFalse(entry.available(id -> true, permission -> true));
        }
        var commandOnly = new ServerMenuSettings.Entry(-1, Material.PAPER, "custom", "", "/chrdk_bosses:boss menu");
        assertFalse(commandOnly.available(id -> true, permission -> true));
        var vanilla = new ServerMenuSettings.Entry(-1, Material.PAPER, "vanilla", "", "minecraft:bossbar list");
        assertTrue(vanilla.available(id -> true, permission -> true));
    }
    @Test void customAndLegacyAnnouncementsCannotAdvertiseRemovedCommands() {
        for (Object raw : List.of("<gray>Клады: <white>/treasures</white></gray>", "<gray>/chrdk_bosses:boss</gray>",
                Map.of("text", "custom", "plugin", "CHRDK_Treasures"), Map.of("text", "custom", "plugin", "CHRDK_Bosses"))) {
            var message = AutoMessage.parse(raw); assertNotNull(message);
            assertFalse(message.eligible(id -> true, permission -> true, false, false));
        }
        assertTrue(AutoMessage.parse("Ванильные боссы и сокровища рыбалки остаются").eligible(id -> true, permission -> true, false, false));
        assertFalse(RetiredAddons.announcement("/treasures_other"));
    }
    @Test void oldCustomLabelsUsageLosesOnlyTheRetiredTokenWithoutRewritingTheFile() {
        String old = "<yellow>/labels [rank|tierforge|treasures|classes]</yellow>";
        assertEquals("<yellow>/labels [rank|classes]</yellow>",
                GameplayRewardTexts.message("CHRDK_Core", "labels.usage", old));
        assertEquals("<yellow>/labels [rank]</yellow>", GameplayRewardTexts.message(
                "CHRDK_Core", "labels.usage", "<yellow>/labels [rank|TREASURES]</yellow>"));
        assertEquals(old, GameplayRewardTexts.message("CHRDK_Core", "unrelated", old));
        assertEquals(old, GameplayRewardTexts.message("OtherPlugin", "labels.usage", old));
    }
    @Test void wikiHasNeitherRetiredSuggestionsNorBrokenExplicitLinks() {
        var wiki = WikiSettings.of(true, WikiSettings.DEFAULT_URL, List.of("treasures", "hunt", "professions", "bosses", "faq"));
        assertEquals(List.of("faq"), wiki.pages());
        assertEquals(wiki.pageUrl(""), wiki.pageUrl("TREASURES"));
        assertEquals(wiki.pageUrl(""), wiki.pageUrl("bosses"));
        assertFalse(WikiSettings.DEFAULT_PAGES.contains("treasures"));
    }
    @Test void hiddenLabelsAndExplicitPlacesSurviveReloadWithoutSubstitution() throws Exception {
        var preferences = load("""
                {"version":4,"players":{"steve":{"hidden":["treasures","classes"],
                "slots":["rank","treasures","guilds","classes"],"color":"aqua",
                "presets":{"p1":{"slots":["treasures","classes"],"hidden":["guilds"]}}}}}
                """);
        assertNull(LabelPreferences.Label.byId("treasures"));
        assertFalse(preferences.visible("Steve", LabelPreferences.Label.CLASSES));
        assertTrue(preferences.visible("Steve", LabelPreferences.Label.GUILDS));
        assertEquals(1, preferences.hiddenCount("Steve"));
        assertEquals(List.of("rank", "treasures", "guilds", "classes"), preferences.slots("Steve").subList(0,4));
        assertEquals(List.of("treasures", "classes"), preferences.presets("Steve").get("p1").slots().subList(0,2));
        preferences.set("Steve", LabelPreferences.Label.ACHIEVEMENTS, false); preferences.saveNow();
        var restored = reload();
        assertEquals(preferences.slots("Steve"), restored.slots("Steve"));
        assertEquals(preferences.presets("Steve"), restored.presets("Steve"));
        var styles = new LabelStyleService((id, player, base) -> "[" + id + "] " + base, restored,
                new LabelStyleService.RankLookup() {
                    public LabelStyleService.Rank view(String player) { return null; }
                    public List<String> registrationOrder() { return List.of(); }
                });
        assertTrue(styles.selection("Steve").shown().isEmpty(), "места ранга и снятого источника пустуют, гильдия не подставляется");
    }
    @Test void oldExplicitOrderAndPresetMigrateToPositionsIncludingTheEmptySource() throws Exception {
        var preferences = load("""
                {"version":3,"players":{"steve":{"order":["treasures","guilds","classes"],
                "presets":{"old":{"order":["rank","treasures","guilds"]}}}}}
                """);
        assertEquals(List.of("treasures","guilds","classes"), preferences.slots("Steve").subList(0,3));
        assertEquals(List.of("rank","treasures","guilds"), preferences.presets("Steve").get("old").slots().subList(0,3));
        preferences.set("Steve", LabelPreferences.Label.RANK, false); preferences.saveNow();
        assertEquals(preferences.slots("Steve"), reload().slots("Steve"));
    }
    @Test void sixRemainingNameSourcesStillProvideAllEightEditableSlots() {
        var preferences = reload();
        var styles = new LabelStyleService((id, player, base) -> "[" + id + "] " + base, preferences,
                new LabelStyleService.RankLookup() {
                    public LabelStyleService.Rank view(String player) {
                        return new LabelStyleService.Rank(5, "★", "<gold>%name%</gold>", "V", true);
                    }
                    public List<String> registrationOrder() { return List.of(); }
                });
        styles.applyLimits(new LabelLimits(List.of(2), List.of(8)));
        assertEquals(8, styles.assignments("Steve").size());
        assertEquals("", styles.assignments("Steve").get(7));
        assertEquals(LabelStyleService.AssignmentResult.APPLIED, styles.assign("Steve", 7, null));
        assertEquals(LabelStyleService.AssignmentResult.APPLIED,
                styles.assign("Steve", 7, LabelPreferences.Label.GUILDS));
        assertEquals("guilds", styles.assignments("Steve").get(7));
        assertEquals(1, styles.assignments("Steve").stream().filter("guilds"::equals).count());
        assertTrue(styles.selection("Steve").displayed(LabelPreferences.Label.GUILDS));
    }
    @Test void retiredProvidersAreRejectedButOtherAddonsStillRegister() {
        var profiles = new ProfileRegistry(Logger.getAnonymousLogger());
        var tags = new NameTags(Logger.getAnonymousLogger());
        for (String id : List.of("bosses", "treasures", " TREASURES ")) {
            assertFalse(profiles.register(id, context -> null));
            tags.register(id, (player, base) -> "removed");
        }
        assertEquals(0, profiles.size()); assertEquals("Steve", tags.decorate("Steve", "Steve"));
        assertFalse(profiles.register("hunt", context -> null));
        assertFalse(profiles.register("professions", context -> null));
        assertTrue(profiles.register("guilds", context -> null));
        tags.register("guilds", (player, base) -> "guild " + base);
        assertEquals("guild Steve", tags.decorate("Steve", "Steve"));
    }
}
