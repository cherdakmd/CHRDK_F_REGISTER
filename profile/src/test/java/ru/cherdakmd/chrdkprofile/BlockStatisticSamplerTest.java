package ru.cherdakmd.chrdkprofile;

import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.Bukkit;
import org.bukkit.plugin.ServicesManager;
import ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi;
import org.bukkit.Statistic;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

final class BlockStatisticSamplerTest {
    @Test void samplesExpireAndNeverTransferToAnotherPlayerInstance() throws Exception {
        BlockStatisticSampler sampler = new BlockStatisticSampler();
        Player player = mock(Player.class), other = mock(Player.class);
        UUID uuid = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(uuid); when(other.getUniqueId()).thenReturn(uuid);
        var field = BlockStatisticSampler.class.getDeclaredField("blocks"); field.setAccessible(true);
        field.set(sampler, java.util.List.of(Material.STONE));
        when(player.getStatistic(Statistic.MINE_BLOCK, Material.STONE)).thenReturn(42);
        sampler.sample(player, 1000);
        assertEquals(42L, sampler.get(player, 1001));
        assertNull(sampler.get(other, 1001));
        assertNull(sampler.get(player, 999));
        assertNull(sampler.get(player, 120_000_001_000L));
        when(player.getStatistic(Statistic.MINE_BLOCK, Material.STONE)).thenThrow(new IllegalStateException());
        sampler.sample(player, 2000);
        assertNull(sampler.get(player, 2001));
    }
    @Test void schedulerSamplesAtMostOneAdmittedPlayerPerTick() throws Exception {
        BlockStatisticSampler sampler = new BlockStatisticSampler();
        Player first = mock(Player.class), second = mock(Player.class);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        when(first.getUniqueId()).thenReturn(a); when(second.getUniqueId()).thenReturn(b);
        when(first.isOnline()).thenReturn(true); when(second.isOnline()).thenReturn(true);
        when(first.getStatistic(Statistic.MINE_BLOCK, Material.STONE)).thenReturn(12);
        when(second.getStatistic(Statistic.MINE_BLOCK, Material.STONE)).thenReturn(7);
        ServicesManager services = mock(ServicesManager.class);
        ChrdkRegisterApi core = mock(ChrdkRegisterApi.class);
        when(services.load(ChrdkRegisterApi.class)).thenReturn(core);
        when(core.isAuthenticated(first)).thenReturn(true); when(core.isAuthenticated(second)).thenReturn(true);
        var field = BlockStatisticSampler.class.getDeclaredField("blocks"); field.setAccessible(true);
        field.set(sampler, java.util.List.of(Material.STONE));
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getOnlinePlayers).thenAnswer(invocation -> java.util.List.of(first, second));
            bukkit.when(() -> Bukkit.getPlayer(a)).thenReturn(first);
            bukkit.when(() -> Bukkit.getPlayer(b)).thenReturn(second);
            bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            sampler.run();
            assertEquals(12L, sampler.get(first, System.nanoTime()));
            assertNull(sampler.get(second, System.nanoTime()));
            sampler.run();
            assertEquals(7L, sampler.get(second, System.nanoTime()));
            // Becoming unauthenticated clears even an otherwise unexpired sample.
            when(core.isAuthenticated(first)).thenReturn(false);
            sampler.run();
            assertNull(sampler.get(first, System.nanoTime()));
        }
    }
}
