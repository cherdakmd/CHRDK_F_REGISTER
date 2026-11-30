package ru.cherdakmd.chrdkranks;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PublicRankSourceTest {
    @TempDir Path directory;
    private static List<RankLadder.Rank> ladder() {
        return List.of(new RankLadder.Rank(500, "veteran", "<gold>Ветеран</gold>", List.of("private command")),
                new RankLadder.Rank(50, "regular", "&7Завсегдатай", List.of("secret reward")));
    }
    @Test void publicApiUsesOfflineSnapshotAndOmitsTimeCommandsAndDonation() {
        var store = new PlaytimeStore(directory, Logger.getAnonymousLogger());
        UUID alice = UUID.randomUUID(), bob = UUID.randomUUID();
        store.setSeconds(alice, 50L * 3600); store.setSeconds(bob, 1);
        store.save(); assertFalse(store.isDirty());
        var plugin = mock(RanksPlugin.class);
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.store()).thenReturn(store);
        when(plugin.config()).thenReturn(new RanksPlugin.RanksConfig(false, 60, false, ladder()));
        ChrdkRanksApi api = new RanksPlugin.RanksApiImpl(plugin);
        var aliceTitle = api.publicTitle(alice).orElseThrow();
        assertEquals("regular", aliceTitle.id()); assertEquals("Завсегдатай", aliceTitle.name());
        assertFalse(aliceTitle.toString().contains("secret"));
        var bobTitle = api.publicTitle(bob).orElseThrow();
        assertEquals("", bobTitle.id()); assertEquals("", bobTitle.name());
        assertTrue(api.publicTitle(UUID.randomUUID()).isEmpty());
        assertTrue(api.publicTitle(null).isEmpty());
        assertFalse(store.isDirty(), "public read must not mutate the store");
        when(plugin.isEnabled()).thenReturn(false);
        assertTrue(api.publicTitle(alice).isEmpty());
    }
    @Test void rejectsInvalidConfigurationAndDoesNotMistakeMissingDataForNoTitle() {
        var store = new PlaytimeStore(directory, Logger.getAnonymousLogger());
        UUID player = UUID.randomUUID(); store.setSeconds(player, 100 * 3600L);
        assertTrue(PublicRankSource.read(store, List.of(), player).isEmpty());
        assertTrue(PublicRankSource.read(store, ladder(), UUID.randomUUID()).isEmpty());
        assertTrue(PublicRankSource.read(store, List.of(new RankLadder.Rank(0, "bad/id", "title", List.of())), player).isEmpty());
        assertTrue(PublicRankSource.read(store, List.of(new RankLadder.Rank(0, "bad", "line\nline", List.of())), player).isEmpty());
        assertTrue(PublicRankSource.read(store, List.of(new RankLadder.Rank(0, "bad", "x".repeat(513), List.of())), player).isEmpty());
        assertTrue(PublicRankSource.read(store, null, player).isEmpty());
    }
    @Test void snapshotSurvivesReloadAndUsesConfiguredThreshold() {
        var store = new PlaytimeStore(directory, Logger.getAnonymousLogger());
        UUID id = UUID.randomUUID();
        store.setSeconds(id, 500L * 3600); store.save();
        var restored = new PlaytimeStore(directory, Logger.getAnonymousLogger()); restored.load();
        var title = PublicRankSource.read(restored, ladder(), id).orElseThrow();
        assertEquals("veteran", title.id()); assertEquals("Ветеран", title.name());
    }
}
