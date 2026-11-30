package ru.cherdakmd.chrdkachievements;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PublicAchievementsTest {
    @TempDir Path directory;

    @Test void realStoreProjectsOnlyGameplayAchievementsForTheSpecifiedUuid() {
        var store = new AchievementStore(directory, Logger.getAnonymousLogger());
        UUID alice = UUID.randomUUID(), bob = UUID.randomUUID();
        for (String id : List.of("ohotnik", "pervyj-shag", "dvuhfaktornyj", "bankir", "mecenat", "podarok", "bankir-imperii", "svoi-chelovek", "nadezhnyj-akkaunt", "legenda-legend", "unknown", "pervaya-katastrofa"))
            assertTrue(store.unlock(alice.toString(), id));
        assertTrue(store.unlock(bob.toString(), "stroitel"));
        String before = store.snapshotJson();
        var result = PublicAchievements.unlocked(store, alice);
        assertEquals(List.of("pervyj-shag", "ohotnik"), result);
        assertEquals(List.of("stroitel"), PublicAchievements.unlocked(store, bob));
        assertTrue(PublicAchievements.unlocked(store, UUID.randomUUID()).isEmpty());
        assertEquals(before, store.snapshotJson(), "a public read must not mutate data");
        assertThrows(UnsupportedOperationException.class, () -> result.add("bankir"));
        assertThrows(IllegalArgumentException.class, () -> PublicAchievements.unlocked(store, null));
    }

    @Test void allSensitiveMetricsAndAchievementMetaAreAbsentEvenIfEverythingWasUnlocked() {
        var store = new AchievementStore(directory, Logger.getAnonymousLogger());
        UUID player = UUID.randomUUID();
        for (var definition : AchievementRegistry.all()) store.unlock(player.toString(), definition.id());
        var visible = PublicAchievements.unlocked(store, player);
        for (var definition : AchievementRegistry.all()) {
            if (java.util.Set.of(AchievementMetric.TWO_FACTOR, AchievementMetric.REGISTERED,
                    AchievementMetric.PASS_ACTIVE, AchievementMetric.BANK_BALANCE, AchievementMetric.BANK_SENT,
                    AchievementMetric.BANK_RECEIVED, AchievementMetric.ACHIEVEMENTS).contains(definition.metric()))
                assertFalse(visible.contains(definition.id()), definition.id());
        }
        assertTrue(visible.contains("ohotnik"));
        assertTrue(visible.contains("golos"));
        assertEquals(visible.size(), new java.util.HashSet<>(visible).size());
    }

    @Test void registeredApiDistinguishesUnavailableFromEmptyAndDoesNotNeedOnlinePlayer() {
        var store = new AchievementStore(directory, Logger.getAnonymousLogger());
        var plugin = mock(AchievementsPlugin.class);
        var config = mock(AchievementsConfig.class);
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.config()).thenReturn(config);
        when(config.enabled()).thenReturn(true);
        var api = new AchievementsPlugin.AchievementsApiImpl(new AchievementService(plugin, store));
        UUID id = UUID.randomUUID();
        assertEquals(List.of(), api.publicUnlockedIds(id).orElseThrow());
        store.unlock(id.toString(), "ohotnik");
        assertEquals(List.of("ohotnik"), api.publicUnlockedIds(id).orElseThrow());
        assertTrue(api.publicUnlockedIds(null).isEmpty());
        when(config.enabled()).thenReturn(false);
        assertTrue(api.publicUnlockedIds(id).isEmpty());
        when(config.enabled()).thenReturn(true);
        when(plugin.isEnabled()).thenReturn(false);
        assertTrue(api.publicUnlockedIds(id).isEmpty());
    }

    @Test void existingImplementationsRemainUnsupportedByDefault() {
        ChrdkAchievementsApi old = new ChrdkAchievementsApi() {
            public int addProgress(org.bukkit.entity.Player p, String id, long amount) { return 0; }
            public int unlockedCount(org.bukkit.entity.Player p) { return 0; }
            public boolean isUnlocked(org.bukkit.entity.Player p, String id) { return false; }
            public boolean grant(org.bukkit.entity.Player p, String id) { return false; }
        };
        assertTrue(old.publicUnlockedIds(UUID.randomUUID()).isEmpty());
    }
}
