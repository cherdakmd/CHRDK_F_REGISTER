package ru.cherdakmd.chrdkprofile;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;
import ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi;
import ru.cherdakmd.chrdkranks.ChrdkRanksApi;
import ru.cherdakmd.chrdkskills.ChrdkSkillsApi;
import ru.cherdakmd.chrdkachievements.ChrdkAchievementsApi;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

final class ProfileExpansionTest {
    @Test void requiresOnlineAdmittedPlayerSameOfflineUuidAndMainThread() {
        ProfileExpansion expansion = new ProfileExpansion(mock(ProfilePlugin.class));
        OfflinePlayer input = mock(OfflinePlayer.class);
        Player player = mock(Player.class);
        ServicesManager services = mock(ServicesManager.class);
        ChrdkRegisterApi core = mock(ChrdkRegisterApi.class);
        ChrdkRanksApi ranks = mock(ChrdkRanksApi.class);
        UUID id = UUID.nameUUIDFromBytes("OfflinePlayer:Alice".getBytes(StandardCharsets.UTF_8));
        when(input.getPlayer()).thenReturn(player);
        when(input.getUniqueId()).thenReturn(id);
        when(player.getName()).thenReturn("Alice");
        when(player.getUniqueId()).thenReturn(id);
        when(player.isOnline()).thenReturn(true);
        when(services.load(ChrdkRegisterApi.class)).thenReturn(core);
        when(services.load(ChrdkRanksApi.class)).thenReturn(ranks);
        when(core.isAuthenticated(player)).thenReturn(true);
        when(ranks.publicTitle(id)).thenReturn(Optional.of(new ChrdkRanksApi.PublicTitle("one", "Игрок")));
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            assertNull(expansion.onRequest(input, "bad"));
            assertTrue(expansion.onRequest(input, "snapshot").contains("Игрок"));
            when(core.isAuthenticated(player)).thenReturn(false);
            assertEquals(ProfileSnapshot.UNAVAILABLE, expansion.onRequest(input, "snapshot"));
            when(core.isAuthenticated(player)).thenReturn(true);
            when(player.getUniqueId()).thenReturn(UUID.randomUUID());
            assertEquals(ProfileSnapshot.UNAVAILABLE, expansion.onRequest(input, "snapshot"));
            when(player.getUniqueId()).thenReturn(id);
            when(player.hasMetadata("NPC")).thenReturn(true);
            assertEquals(ProfileSnapshot.UNAVAILABLE, expansion.onRequest(input, "snapshot"));
            when(player.hasMetadata("NPC")).thenReturn(false);
            when(player.isOnline()).thenReturn(false);
            assertEquals(ProfileSnapshot.UNAVAILABLE, expansion.onRequest(input, "snapshot"));
            when(player.isOnline()).thenReturn(true);
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);
            assertEquals(ProfileSnapshot.UNAVAILABLE, expansion.onRequest(input, "snapshot"));
        }
    }
}
