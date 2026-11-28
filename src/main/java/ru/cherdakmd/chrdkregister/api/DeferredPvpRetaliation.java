package ru.cherdakmd.chrdkregister.api;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;

/** Rechecks an automatic PvP response after all listeners of its original hit have run.
 * Main-thread only; register this instance as a listener with its owning plugin. */
public final class DeferredPvpRetaliation implements Listener {
    private static final int MAX_PENDING = 2048;
    private final Consumer<Runnable> scheduler;
    private final Map<UUID, UUID> sessions = new HashMap<>();
    private int pending;

    public DeferredPvpRetaliation(Consumer<Runnable> scheduler) {
        this.scheduler = Objects.requireNonNull(scheduler);
    }

    public boolean submit(EntityDamageByEntityEvent event, Player defender, Player attacker,
                          BooleanSupplier stillValid, Runnable response) {
        if (event == null || defender == null || attacker == null || stillValid == null || response == null
                || event.getEntity() != defender || event.getDamager() != attacker
                || defender.getUniqueId().equals(attacker.getUniqueId())
                || event.isCancelled() || !positive(event.getFinalDamage()) || pending >= MAX_PENDING) return false;
        UUID world = defender.getWorld().getUID();
        UUID defenderId = defender.getUniqueId(), attackerId = attacker.getUniqueId();
        UUID defenderSession = sessions.computeIfAbsent(defenderId, ignored -> UUID.randomUUID());
        UUID attackerSession = sessions.computeIfAbsent(attackerId, ignored -> UUID.randomUUID());
        pending++;
        boolean[] done = {false};
        try {
            scheduler.accept(() -> {
                if (done[0]) return;
                done[0] = true;
                pending--;
                if (event.isCancelled() || !positive(event.getFinalDamage())
                        || !defenderSession.equals(sessions.get(defenderId))
                        || !attackerSession.equals(sessions.get(attackerId))
                        || !defender.isOnline() || !attacker.isOnline() || attacker.isDead()
                        || defender.hasMetadata("NPC") || attacker.hasMetadata("NPC")
                        || !world.equals(defender.getWorld().getUID()) || !world.equals(attacker.getWorld().getUID())
                        || !attacker.getWorld().getPVP() || attacker.isInvulnerable()
                        || attacker.getGameMode() == GameMode.CREATIVE || attacker.getGameMode() == GameMode.SPECTATOR
                        || !stillValid.getAsBoolean()) return;
                response.run();
            });
            return true;
        } catch (RuntimeException | LinkageError error) {
            if (!done[0]) { done[0] = true; pending--; }
            return false;
        }
    }

    private static boolean positive(double value) { return Double.isFinite(value) && value > 0; }
    private void forget(Player player) { sessions.remove(player.getUniqueId()); }
    @EventHandler public void quit(PlayerQuitEvent event) { forget(event.getPlayer()); }
    @EventHandler public void respawn(PlayerRespawnEvent event) { forget(event.getPlayer()); }
    @EventHandler public void world(PlayerChangedWorldEvent event) { forget(event.getPlayer()); }
    @EventHandler public void mode(PlayerGameModeChangeEvent event) { forget(event.getPlayer()); }
}
