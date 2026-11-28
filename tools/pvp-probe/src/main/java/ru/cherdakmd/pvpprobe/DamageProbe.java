package ru.cherdakmd.pvpprobe;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.bukkit.GameMode;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;

/** Destructive, explicitly consented test; never used by production combat. Main thread only. */
final class DamageProbe implements Listener {
    private enum Phase { PRIMARY, SECONDARY }
    private record Seen(Phase phase, EntityDamageByEntityEvent event) { }
    private static final class Run {
        final Player attacker, target;
        final World world;
        final List<Seen> seen = new ArrayList<>();
        final double healthBefore, absorptionBefore;
        final int ticksBefore;
        Phase phase = Phase.PRIMARY;
        Run(Player attacker, Player target, World world) {
            this.attacker=attacker; this.target=target; this.world=world;
            healthBefore=target.getHealth(); absorptionBefore=target.getAbsorptionAmount(); ticksBefore=target.getNoDamageTicks();
        }
    }

    private final ConsentLedger consent;
    private final Consumer<Runnable> scheduler;
    private final Consumer<String> log;
    private final LongSupplier clock;
    private Run active;

    DamageProbe(ConsentLedger consent, Consumer<Runnable> scheduler, Consumer<String> log, LongSupplier clock) {
        this.consent=Objects.requireNonNull(consent); this.scheduler=Objects.requireNonNull(scheduler);
        this.log=Objects.requireNonNull(log); this.clock=Objects.requireNonNull(clock);
    }

    String start(Player attacker, Player target) {
        if (active != null) return "A probe is already running.";
        if (attacker == null || target == null || attacker.getUniqueId().equals(target.getUniqueId())) return "Choose two different online players.";
        World world=target.getWorld();
        if (!eligible(attacker, target, world)) return "Both players must be alive in the same PvP-enabled pvp_probe_ world, in survival/adventure, without NPC or invulnerability.";
        if (!Double.isFinite(target.getHealth()) || target.getHealth() < 16.0 || target.getNoDamageTicks() != 0)
            return "Target needs at least 16 health points and zero no-damage ticks.";
        if (!consent.consume(attacker.getUniqueId(),target.getUniqueId(),world.getUID(),clock.getAsLong())) return "Both players must grant fresh, same-world, single-use consent.";

        Run run=new Run(attacker,target,world); active=run;
        log.accept("PROBE start: primary=8.0 secondary=4.0 world=" + world.getName()
                + " attacker=" + attacker.getName() + " target=" + target.getName()
                + " health=" + run.healthBefore + " absorption=" + run.absorptionBefore + " cooldown=" + run.ticksBefore);
        try {
            target.damage(8.0,attacker);
            if (active != run) return "Participant state changed; secondary not attempted.";
            var primary=run.seen.stream().filter(s -> s.phase()==Phase.PRIMARY).findFirst();
            log.accept("PROBE after primary: health=" + target.getHealth() + " absorption=" + target.getAbsorptionAmount()
                    + " cooldown=" + target.getNoDamageTicks() + " lastDamage=" + target.getLastDamage());
            if (primary.isEmpty() || primary.get().event().isCancelled()
                    || !positive(primary.get().event().getFinalDamage())) {
                finish(run,"Primary event absent, cancelled or non-positive; secondary not attempted.");
                return "Primary was not accepted; see console.";
            }
            scheduler.accept(() -> second(run));
            return "Probe started; see console for observations. It may damage the target.";
        } catch (RuntimeException | LinkageError failure) {
            finish(run,"Probe stopped after exception: " + failure.getClass().getSimpleName());
            return "Probe stopped; see console.";
        }
    }

    @EventHandler(priority=EventPriority.LOWEST)
    public void observe(EntityDamageByEntityEvent event) {
        Run run=active;
        if (run!=null && event.getDamager()==run.attacker && event.getEntity()==run.target && run.seen.size()<64)
            run.seen.add(new Seen(run.phase,event));
    }

    private void second(Run run) {
        if (active != run) return;
        var primary=run.seen.stream().filter(s -> s.phase()==Phase.PRIMARY).findFirst();
        if (!eligible(run.attacker,run.target,run.world) || !Double.isFinite(run.target.getHealth()) || run.target.getHealth() <= 4.0
                || primary.isEmpty() || primary.get().event().isCancelled() || !positive(primary.get().event().getFinalDamage())) {
            finish(run,"Conditions changed or primary was later cancelled; secondary not attempted.");
            return;
        }
        try {
            run.phase=Phase.SECONDARY;
            log.accept("PROBE before secondary: health=" + run.target.getHealth() + " absorption=" + run.target.getAbsorptionAmount()
                    + " cooldown=" + run.target.getNoDamageTicks() + " lastDamage=" + run.target.getLastDamage());
            run.target.damage(4.0,run.attacker);
            log.accept("PROBE after secondary: health=" + run.target.getHealth() + " absorption=" + run.target.getAbsorptionAmount()
                    + " cooldown=" + run.target.getNoDamageTicks() + " lastDamage=" + run.target.getLastDamage());
            finish(run,"Secondary damage call completed. No event or health loss does not by itself prove the cause.");
        } catch (RuntimeException | LinkageError failure) {
            finish(run,"Secondary stopped after exception: " + failure.getClass().getSimpleName());
        }
    }

    private void finish(Run run, String result) {
        if (active != run) return;
        for (Seen seen : run.seen) {
            var event=seen.event();
            log.accept("PROBE event=" + seen.phase() + " cancelled=" + event.isCancelled()
                    + " base=" + event.getDamage() + " final=" + event.getFinalDamage());
        }
        log.accept("PROBE result: " + result + " primaryEvents=" + run.seen.stream().filter(s->s.phase()==Phase.PRIMARY).count()
                + " secondaryEvents=" + run.seen.stream().filter(s->s.phase()==Phase.SECONDARY).count());
        active=null;
    }

    private void invalidate(Player player) {
        consent.revoke(player.getUniqueId());
        Run run=active;
        if (run != null && (player.getUniqueId().equals(run.attacker.getUniqueId())
                || player.getUniqueId().equals(run.target.getUniqueId()))) finish(run,"Participant state changed; pending test cancelled.");
    }
    @EventHandler public void quit(org.bukkit.event.player.PlayerQuitEvent event) { invalidate(event.getPlayer()); }
    @EventHandler public void respawn(org.bukkit.event.player.PlayerRespawnEvent event) { invalidate(event.getPlayer()); }
    @EventHandler public void world(org.bukkit.event.player.PlayerChangedWorldEvent event) { invalidate(event.getPlayer()); }
    @EventHandler public void mode(org.bukkit.event.player.PlayerGameModeChangeEvent event) { invalidate(event.getPlayer()); }
    @EventHandler public void teleport(org.bukkit.event.player.PlayerTeleportEvent event) { invalidate(event.getPlayer()); }
    @EventHandler public void death(org.bukkit.event.entity.PlayerDeathEvent event) { invalidate(event.getEntity()); }
    void close() { active=null; consent.clear(); }

    private static boolean positive(double damage) { return Double.isFinite(damage) && damage > 0.0; }
    static boolean eligible(Player attacker, Player target, World world) {
        return world != null && world.getName().startsWith("pvp_probe_") && world.getPVP()
                && attacker != target && attacker.isOnline() && target.isOnline() && !attacker.isDead() && !target.isDead()
                && !attacker.hasMetadata("NPC") && !target.hasMetadata("NPC") && !target.isInvulnerable()
                && attacker.getWorld()==world && target.getWorld()==world
                && combatMode(attacker.getGameMode()) && combatMode(target.getGameMode());
    }
    private static boolean combatMode(GameMode mode) { return mode == GameMode.SURVIVAL || mode == GameMode.ADVENTURE; }
}
