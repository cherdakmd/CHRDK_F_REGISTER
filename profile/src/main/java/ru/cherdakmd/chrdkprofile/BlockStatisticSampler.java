package ru.cherdakmd.chrdkprofile;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi;

/** Samples at most one player per server tick, always on the main thread. */
final class BlockStatisticSampler implements Listener, Runnable {
    private static final long PERIOD = 30_000_000_000L;
    private static final long EXPIRE = 120_000_000_000L;
    private record Sample(Player player, long value, long time) { }
    private final Map<UUID, Sample> samples = new HashMap<>();
    private final ArrayDeque<UUID> pending = new ArrayDeque<>();
    private List<Material> blocks;

    @Override public void run() {
        if (pending.isEmpty()) {
            for (Player player : Bukkit.getOnlinePlayers()) pending.addLast(player.getUniqueId());
            samples.entrySet().removeIf(entry -> !entry.getValue().player().isOnline());
        }
        UUID id = pending.pollFirst();
        if (id == null) return;
        Player player = Bukkit.getPlayer(id);
        if (player == null || !player.isOnline() || player.hasMetadata("NPC")) { samples.remove(id); return; }
        try {
            var core = Bukkit.getServicesManager().load(ChrdkRegisterApi.class);
            if (core == null || !core.isAuthenticated(player)) { samples.remove(id); return; }
            long now = System.nanoTime();
            Sample sample = samples.get(id);
            if (sample != null && sample.player() == player && now - sample.time() >= 0 && now - sample.time() < PERIOD) return;
            sample(player, now);
        } catch (RuntimeException | LinkageError ignored) { samples.remove(id); }
    }

    // Separated so the disposable server test can supply its synthetic player.
    void sample(Player player, long now) {
        UUID id = player.getUniqueId();
        try {
            if (blocks == null) blocks = Arrays.stream(Material.values())
                    .filter(material -> !material.isLegacy() && material.isBlock() && !material.isAir()).toList();
            samples.put(id, new Sample(player, ProfileExtras.minedBlocks(player, blocks), now));
        } catch (RuntimeException | LinkageError error) {
            samples.remove(id); // do not keep an old value after an error
        }
    }

    Long get(Player player, long now) {
        Sample sample = samples.get(player.getUniqueId());
        if (sample == null || sample.player() != player || now - sample.time() < 0 || now - sample.time() >= EXPIRE) return null;
        return sample.value();
    }

    @EventHandler public void onQuit(PlayerQuitEvent event) { samples.remove(event.getPlayer().getUniqueId()); }
    void clear() { samples.clear(); pending.clear(); blocks = null; }
}
