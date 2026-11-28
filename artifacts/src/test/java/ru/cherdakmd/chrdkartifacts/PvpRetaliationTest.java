package ru.cherdakmd.chrdkartifacts;

import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.junit.jupiter.api.Test;
import ru.cherdakmd.chrdkregister.api.RetaliationDamageContext;
import static org.mockito.Mockito.*;

class PvpRetaliationTest {
    @Test void zeroNonFiniteAndReflectedHitsCannotTriggerRetaliation() {
        var plugin=mock(ArtifactsPlugin.class); var listener=new ArtifactEventListener(plugin);
        var source=mock(Player.class); var target=mock(Player.class); var event=mock(EntityDamageByEntityEvent.class);
        when(source.getUniqueId()).thenReturn(UUID.randomUUID()); when(target.getUniqueId()).thenReturn(UUID.randomUUID());
        when(event.getDamager()).thenReturn(source); when(event.getEntity()).thenReturn(target);
        for(double damage:new double[]{0.0,-1.0,Double.NaN,Double.POSITIVE_INFINITY}) {
            when(event.getFinalDamage()).thenReturn(damage); listener.onRetaliate(event);
        }
        when(event.getFinalDamage()).thenReturn(2.0);
        RetaliationDamageContext.run(source,target,()->listener.onRetaliate(event));
        verifyNoInteractions(plugin); verify(source,never()).damage(anyDouble(),any(org.bukkit.entity.Entity.class));
    }

    @Test void cloakPvpResponseWaitsAndRejectsLateCancellation() {
        var tasks=new java.util.ArrayList<Runnable>(); var gate=new ru.cherdakmd.chrdkregister.api.DeferredPvpRetaliation(tasks::add);
        var plugin=mock(ArtifactsPlugin.class); var config=mock(ArtifactsConfig.class); when(plugin.config()).thenReturn(config);
        var defender=mock(Player.class); var attacker=mock(Player.class); var world=mock(org.bukkit.World.class);
        var event=mock(EntityDamageByEntityEvent.class);
        when(defender.getUniqueId()).thenReturn(UUID.randomUUID()); when(attacker.getUniqueId()).thenReturn(UUID.randomUUID());
        when(world.getUID()).thenReturn(UUID.randomUUID()); when(world.getPVP()).thenReturn(true);
        when(defender.getWorld()).thenReturn(world); when(attacker.getWorld()).thenReturn(world);
        when(defender.isOnline()).thenReturn(true); when(attacker.isOnline()).thenReturn(true);
        when(attacker.getGameMode()).thenReturn(org.bukkit.GameMode.SURVIVAL);
        when(event.getEntity()).thenReturn(defender); when(event.getDamager()).thenReturn(attacker); when(event.getFinalDamage()).thenReturn(3.0);
        var listener=new ArtifactEventListener(plugin,gate);
        listener.confirmedRetaliation(event,defender,attacker);
        org.junit.jupiter.api.Assertions.assertEquals(1,tasks.size()); when(event.isCancelled()).thenReturn(true); tasks.removeFirst().run();
        verify(attacker,never()).damage(anyDouble(),any(org.bukkit.entity.Entity.class));
        when(event.isCancelled()).thenReturn(false); listener.confirmedRetaliation(event,defender,attacker); tasks.removeFirst().run();
        verify(attacker).damage(eq(ArtifactEventListener.RETALIATE_DAMAGE),eq(defender));
    }

    @Test void pveRetaliationRemainsSynchronous() {
        var plugin=mock(ArtifactsPlugin.class); var defender=mock(Player.class); var mob=mock(org.bukkit.entity.LivingEntity.class);
        when(mob.getUniqueId()).thenReturn(UUID.randomUUID());
        var tasks=new java.util.ArrayList<Runnable>();
        var listener=new ArtifactEventListener(plugin,new ru.cherdakmd.chrdkregister.api.DeferredPvpRetaliation(tasks::add));
        listener.confirmedRetaliation(mock(EntityDamageByEntityEvent.class),defender,mob);
        verify(mob).damage(eq(ArtifactEventListener.RETALIATE_DAMAGE),eq(defender));
        org.junit.jupiter.api.Assertions.assertTrue(tasks.isEmpty());
    }

    @Test void cloakSendsAttributedDamageInRetaliationScope() {
        var plugin=mock(ArtifactsPlugin.class); var listener=new ArtifactEventListener(plugin);
        var source=mock(Player.class); var target=mock(Player.class);
        when(source.getUniqueId()).thenReturn(UUID.randomUUID()); when(target.getUniqueId()).thenReturn(UUID.randomUUID());
        var event=mock(EntityDamageByEntityEvent.class); when(event.getDamager()).thenReturn(source); when(event.getEntity()).thenReturn(target);
        doAnswer(call->{
            org.junit.jupiter.api.Assertions.assertTrue(RetaliationDamageContext.isRetaliation(event));
            listener.onRetaliate(event); return null;
        }).when(target).damage(anyDouble(),eq(source));
        listener.retaliate(source,target);
        verify(target).damage(eq(ArtifactEventListener.RETALIATE_DAMAGE),eq(source));
        org.junit.jupiter.api.Assertions.assertFalse(RetaliationDamageContext.isRetaliation(event));
    }
}
