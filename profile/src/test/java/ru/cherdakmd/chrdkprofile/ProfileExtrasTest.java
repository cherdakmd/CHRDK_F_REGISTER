package ru.cherdakmd.chrdkprofile;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Statistic;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;
import me.clip.placeholderapi.PlaceholderAPI;
import ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi;
import ru.cherdakmd.chrdkregister.api.RebirthCountProvider;
import java.util.Map;
import java.util.OptionalInt;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

final class ProfileExtrasTest {
    @Test void onlyApprovedDataAndErrorsStayUnknown() {
        Player player = mock(Player.class);
        ChrdkRegisterApi core = mock(ChrdkRegisterApi.class);
        PluginManager manager = mock(PluginManager.class);
        Plugin guilds = mock(Plugin.class);
        when(player.getName()).thenReturn("Alice");
        when(core.rankId("Alice")).thenReturn("keeper");
        when(player.getStatistic(Statistic.MOB_KILLS)).thenReturn(123);
        when(player.getStatistic(Statistic.DEATHS)).thenThrow(new IllegalStateException());
        when(player.getStatistic(Statistic.PLAY_ONE_MINUTE)).thenReturn(72000);
        when(player.getStatistic(Statistic.MINE_BLOCK, Material.STONE)).thenReturn(12);
        when(manager.getPlugin("CHRDK_Guilds")).thenReturn(guilds);
        when(guilds.isEnabled()).thenReturn(true);
        try (var bukkit = mockStatic(Bukkit.class); var papi = mockStatic(PlaceholderAPI.class)) {
            bukkit.when(Bukkit::getPluginManager).thenReturn(manager);
            papi.when(() -> PlaceholderAPI.setPlaceholders(player, "%chrdkguilds_enabled%")).thenReturn("true");
            papi.when(() -> PlaceholderAPI.setPlaceholders(player, "%chrdkguilds_name%")).thenReturn("Гильдия");
            papi.when(() -> PlaceholderAPI.setPlaceholders(player, "%chrdkguilds_rank_id%")).thenReturn("leader");
            Map<String, Object> data = ProfileExtras.capture(player, core, p -> OptionalInt.of(4), 12L);
            assertEquals(4, data.get("rebirths"));
            assertEquals(3600, data.get("playtime_seconds"));
            assertEquals("keeper", data.get("paid_rank"));
            assertEquals(Map.of("name", "Гильдия", "role", "leader"), data.get("guild"));
            assertEquals(123, ((Map<?, ?>) data.get("statistics")).get("mob_kills"));
            assertFalse(((Map<?, ?>) data.get("statistics")).containsKey("deaths"));
            // Bukkit's Material registry needs a running server; test the sum separately.
            assertEquals(12L, data.get("blocks_mined"));
            assertEquals(12L, ProfileExtras.minedBlocks(player, java.util.List.of(Material.STONE)));
            assertFalse(data.containsKey("balance")); assertFalse(data.containsKey("online"));
            when(player.getStatistic(Statistic.MINE_BLOCK, Material.STONE)).thenThrow(new IllegalStateException());
            when(core.rankId("Alice")).thenReturn("private_value");
            papi.when(() -> PlaceholderAPI.setPlaceholders(player, "%chrdkguilds_enabled%")).thenReturn("false");
            Map<String, Object> missing = ProfileExtras.capture(player, core, p -> OptionalInt.empty(), null);
            assertThrows(IllegalStateException.class, () -> ProfileExtras.minedBlocks(player, java.util.List.of(Material.STONE)));
            assertFalse(missing.containsKey("blocks_mined"));
            assertFalse(missing.containsKey("rebirths"));
            assertFalse(missing.containsKey("guild"));
            assertFalse(missing.containsKey("paid_rank"));
        }
    }
}
