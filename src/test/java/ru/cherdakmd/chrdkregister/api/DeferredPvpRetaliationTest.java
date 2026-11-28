package ru.cherdakmd.chrdkregister.api;

import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.GameMode;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DeferredPvpRetaliationTest {
    static class Fixture {
        final ArrayList<Runnable> tasks=new ArrayList<>();
        final DeferredPvpRetaliation gate=new DeferredPvpRetaliation(tasks::add);
        final Player defender=mock(Player.class), attacker=mock(Player.class);
        final World world=mock(World.class);
        final EntityDamageByEntityEvent event=mock(EntityDamageByEntityEvent.class);
        final AtomicInteger responses=new AtomicInteger();
        Fixture() {
            when(defender.getUniqueId()).thenReturn(UUID.randomUUID()); when(attacker.getUniqueId()).thenReturn(UUID.randomUUID());
            when(world.getUID()).thenReturn(UUID.randomUUID()); when(world.getPVP()).thenReturn(true);
            when(defender.getWorld()).thenReturn(world); when(attacker.getWorld()).thenReturn(world);
            when(defender.isOnline()).thenReturn(true); when(attacker.isOnline()).thenReturn(true);
            when(attacker.getGameMode()).thenReturn(GameMode.SURVIVAL);
            when(event.getEntity()).thenReturn(defender); when(event.getDamager()).thenReturn(attacker);
            when(event.getFinalDamage()).thenReturn(10.0);
        }
        boolean submit() { return gate.submit(event,defender,attacker,()->true,responses::incrementAndGet); }
        void run() { tasks.removeFirst().run(); }
    }
    @Test void lateCancellationAndFinalDamageAreCheckedBeforeResponse() {
        var f=new Fixture(); assertTrue(f.submit()); assertEquals(0,f.responses.get());
        when(f.event.isCancelled()).thenReturn(true); f.run(); assertEquals(0,f.responses.get());
        when(f.event.isCancelled()).thenReturn(false); assertTrue(f.submit());
        when(f.event.getFinalDamage()).thenReturn(Double.NaN); f.run(); assertEquals(0,f.responses.get());
        when(f.event.getFinalDamage()).thenReturn(5.0);
        assertTrue(f.gate.submit(f.event,f.defender,f.attacker,()->false,f.responses::incrementAndGet));
        f.run(); assertEquals(0,f.responses.get());
        assertTrue(f.submit()); f.run(); assertEquals(1,f.responses.get());
    }
    @Test void staleSessionDeadTargetWorldAndPvpAreRejectedButFatalDefenderMayStillRespond() {
        var f=new Fixture(); assertTrue(f.submit()); var respawn=mock(PlayerRespawnEvent.class);
        when(respawn.getPlayer()).thenReturn(f.defender); f.gate.respawn(respawn); f.run(); assertEquals(0,f.responses.get());
        assertTrue(f.submit()); var quit=mock(PlayerQuitEvent.class); when(quit.getPlayer()).thenReturn(f.attacker);
        f.gate.quit(quit); f.run(); assertEquals(0,f.responses.get());
        assertTrue(f.submit()); when(f.attacker.isDead()).thenReturn(true); f.run(); assertEquals(0,f.responses.get());
        when(f.attacker.isDead()).thenReturn(false); assertTrue(f.submit()); when(f.world.getPVP()).thenReturn(false);
        f.run(); assertEquals(0,f.responses.get()); when(f.world.getPVP()).thenReturn(true);
        assertTrue(f.submit()); when(f.defender.isDead()).thenReturn(true); f.run(); assertEquals(1,f.responses.get());
    }
    @Test void rejectionAndBoundedQueueFailClosed() {
        var f=new Fixture(); assertFalse(f.gate.submit(f.event,f.attacker,f.defender,()->true,()->{}));
        var broken=new DeferredPvpRetaliation(task->{throw new IllegalStateException();});
        assertFalse(broken.submit(f.event,f.defender,f.attacker,()->true,()->{}));
        for(int i=0;i<2048;i++) assertTrue(f.submit());
        assertFalse(f.submit()); f.run(); assertTrue(f.submit());
    }
}
