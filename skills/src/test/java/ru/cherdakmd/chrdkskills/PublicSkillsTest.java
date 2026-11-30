package ru.cherdakmd.chrdkskills;

import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PublicSkillsTest {
    @TempDir Path directory;

    @Test void readsOfflineLevelsFromOneSnapshotWithoutExposingExperienceOrMutating() {
        var store = new SkillStore(directory, Logger.getAnonymousLogger());
        UUID alice = UUID.randomUUID(), bob = UUID.randomUUID();
        var curve = SkillCurve.Params.DEFAULT;
        store.setXp(alice.toString(), SkillType.MINING, SkillCurve.totalForLevel(3, curve));
        store.setXp(bob.toString(), SkillType.MINING, SkillCurve.totalForLevel(5, curve));
        store.addBonusPoints(alice.toString(), 123);
        var plugin = mock(SkillsPlugin.class);
        var config = mock(SkillsConfig.class);
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.config()).thenReturn(config);
        when(config.enabled()).thenReturn(true);
        when(config.curve()).thenReturn(curve);
        for (var skill : SkillType.values()) when(config.skill(skill)).thenReturn(new SkillsConfig.SkillSettings(true, 1, 1));
        when(config.skill(SkillType.FISHING)).thenReturn(new SkillsConfig.SkillSettings(false, 1, 1));
        var api = new SkillsPlugin.SkillsApiImpl(new SkillService(plugin, store));
        String before = store.snapshotJson();
        var levels = api.publicLevels(alice).orElseThrow();
        assertEquals(3, levels.get("mining"));
        assertEquals(1, levels.get("combat"));
        assertFalse(levels.containsKey("fishing"));
        assertEquals(SkillType.values().length - 1, levels.size());
        assertFalse(levels.containsKey("xp")); assertFalse(levels.containsKey("bonusPoints"));
        assertEquals(5, api.publicLevels(bob).orElseThrow().get("mining"));
        assertTrue(api.publicLevels(UUID.randomUUID()).isEmpty());
        assertEquals(before, store.snapshotJson());
        assertThrows(UnsupportedOperationException.class, () -> levels.put("mining", 100));
        for (var skill : SkillType.values()) when(config.skill(skill)).thenReturn(new SkillsConfig.SkillSettings(false, 1, 1));
        assertTrue(api.publicLevels(alice).orElseThrow().isEmpty());
        when(config.enabled()).thenReturn(false);
        assertTrue(api.publicLevels(alice).isEmpty());
        when(config.enabled()).thenReturn(true);
        when(plugin.isEnabled()).thenReturn(false);
        assertTrue(api.publicLevels(alice).isEmpty());
        assertTrue(api.publicLevels(null).isEmpty());
    }

    @Test void olderApiImplementationsAreExplicitlyUnsupported() {
        ChrdkSkillsApi old = new ChrdkSkillsApi() {
            public long xp(org.bukkit.entity.Player p, String id) { return 0; }
            public int level(org.bukkit.entity.Player p, String id) { return 0; }
            public int totalLevel(org.bukkit.entity.Player p) { return 0; }
            public int award(org.bukkit.entity.Player p, String id, long n) { return 0; }
            public boolean addXp(org.bukkit.entity.Player p, String id, long n) { return false; }
            public double perk(org.bukkit.entity.Player p, String id, String kind) { return 0; }
        };
        assertTrue(old.publicLevels(UUID.randomUUID()).isEmpty());
    }
}
