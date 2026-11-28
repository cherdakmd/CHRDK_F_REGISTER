package ru.cherdakmd.pvpprobe;

import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.bukkit.GameMode;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DamageProbeTest {
    static class Fixture {
        final ConsentLedger consent=new ConsentLedger(); final ArrayList<Runnable> tasks=new ArrayList<>();
        final ArrayList<String> log=new ArrayList<>(); final World world=mock(World.class);
        final Player attacker=mock(Player.class), target=mock(Player.class);
        final UUID worldId=UUID.randomUUID(), attackerId=UUID.randomUUID(),targetId=UUID.randomUUID();
        final DamageProbe probe=new DamageProbe(consent,tasks::add,log::add,()->1000L);
        final AtomicReference<EntityDamageByEntityEvent> primary=new AtomicReference<>();
        Fixture() {
            when(world.getName()).thenReturn("pvp_probe_isolated"); when(world.getPVP()).thenReturn(true); when(world.getUID()).thenReturn(worldId);
            when(attacker.getUniqueId()).thenReturn(attackerId); when(target.getUniqueId()).thenReturn(targetId);
            when(attacker.getName()).thenReturn("attacker"); when(target.getName()).thenReturn("target");
            when(attacker.getWorld()).thenReturn(world); when(target.getWorld()).thenReturn(world);
            when(attacker.isOnline()).thenReturn(true); when(target.isOnline()).thenReturn(true);
            when(attacker.getGameMode()).thenReturn(GameMode.SURVIVAL); when(target.getGameMode()).thenReturn(GameMode.SURVIVAL);
            when(target.getHealth()).thenReturn(20.0); when(target.getNoDamageTicks()).thenReturn(0);
            doAnswer(call->{
                var event=mock(EntityDamageByEntityEvent.class); when(event.getDamager()).thenReturn(attacker); when(event.getEntity()).thenReturn(target);
                when(event.getDamage()).thenReturn(call.getArgument(0)); when(event.getFinalDamage()).thenReturn(call.getArgument(0));
                if (primary.get()==null) primary.set(event); probe.observe(event); return null;
            }).when(target).damage(anyDouble(),eq(attacker));
        }
        void grant() { consent.grant(attackerId,worldId,1000); consent.grant(targetId,worldId,1000); }
    }
    @Test void requiresTwoConsentsAndRunsOneUnmodifiedSecondaryNextTick() {
        var f=new Fixture(); assertTrue(f.probe.start(f.attacker,f.target).contains("consent"));
        verify(f.target,never()).damage(anyDouble(),any(Entity.class));
        f.grant(); assertTrue(f.probe.start(f.attacker,f.target).contains("started"));
        verify(f.target).damage(8.0,f.attacker); verify(f.target,never()).damage(4.0,f.attacker);
        assertEquals(1,f.tasks.size()); f.tasks.removeFirst().run(); verify(f.target).damage(4.0,f.attacker);
        assertTrue(f.log.stream().anyMatch(s->s.contains("secondaryEvents=1")));
        assertTrue(f.probe.start(f.attacker,f.target).contains("consent"));
        verify(f.target,never()).setNoDamageTicks(anyInt()); verify(f.target,never()).setHealth(anyDouble());
    }
    @Test void lateCancellationAndParticipantDeparturePreventSecondHit() {
        var f=new Fixture(); f.grant(); f.probe.start(f.attacker,f.target);
        when(f.primary.get().isCancelled()).thenReturn(true); f.tasks.removeFirst().run();
        verify(f.target,never()).damage(4.0,f.attacker);
        f.grant(); f.primary.set(null); f.probe.start(f.attacker,f.target);
        var quit=mock(PlayerQuitEvent.class); when(quit.getPlayer()).thenReturn(f.target); f.probe.quit(quit);
        f.tasks.removeFirst().run(); verify(f.target,never()).damage(4.0,f.attacker);
    }
    @Test void missingPrimaryEventAndSchedulerFailureNeverCauseSecondDamage() {
        var f=new Fixture(); f.grant();
        doNothing().when(f.target).damage(8.0,f.attacker);
        assertTrue(f.probe.start(f.attacker,f.target).contains("not accepted"));
        assertTrue(f.tasks.isEmpty()); verify(f.target,never()).damage(4.0,f.attacker);

        var failing=new DamageProbe(f.consent,task->{throw new IllegalStateException();},f.log::add,()->1000L);
        doAnswer(call->{
            var event=mock(EntityDamageByEntityEvent.class); when(event.getDamager()).thenReturn(f.attacker);
            when(event.getEntity()).thenReturn(f.target); when(event.getDamage()).thenReturn(8.0); when(event.getFinalDamage()).thenReturn(8.0);
            failing.observe(event); return null;
        }).when(f.target).damage(8.0,f.attacker);
        f.grant(); assertTrue(failing.start(f.attacker,f.target).contains("stopped"));
        verify(f.target,never()).damage(4.0,f.attacker);
        assertTrue(f.log.stream().anyMatch(s->s.contains("Probe stopped after exception")));
    }

    @Test void refusesNonTestWorldAndLowHealthWithoutConsumingConsent() {
        var f=new Fixture(); f.grant(); when(f.world.getName()).thenReturn("world");
        assertTrue(f.probe.start(f.attacker,f.target).contains("pvp_probe_"));
        when(f.world.getName()).thenReturn("pvp_probe_isolated"); when(f.target.getHealth()).thenReturn(10.0);
        assertTrue(f.probe.start(f.attacker,f.target).contains("16 health"));
        verify(f.target,never()).damage(anyDouble(),any(Entity.class));
        when(f.target.getHealth()).thenReturn(20.0); assertTrue(f.probe.start(f.attacker,f.target).contains("started"));
    }
}
