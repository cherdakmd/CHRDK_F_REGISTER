package ru.cherdakmd.chrdkprofile;

import java.util.UUID;
import org.bukkit.Material;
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
}
