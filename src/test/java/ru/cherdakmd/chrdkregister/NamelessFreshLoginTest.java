package ru.cherdakmd.chrdkregister;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NamelessFreshLoginTest {
    @Test void requiresCompletionAndExpiresWithoutRevivingOnClockRollback() {
        var store=mock(RegistrationStore.class);
        var credential=mock(RegistrationStore.ExperimentalGameCredential.class);
        var player=mock(Player.class); UUID id=UUID.randomUUID();
        when(player.isOnline()).thenReturn(true); when(player.getName()).thenReturn("Alice");
        when(player.getUniqueId()).thenReturn(id);
        when(store.experimentalGameCredential("Alice",id)).thenReturn(credential);
        when(store.experimentalGameCredentialValid(credential,"Alice",id)).thenReturn(true);
        var clock=new AtomicLong(100);
        var proof=new NamelessFreshLogin(store,clock::get);
        assertThrows(IllegalStateException.class, () -> proof.passwordVerified(player));
        synchronized (store) { proof.passwordVerified(player); }
        assertFalse(proof.allowed(player,false)); // does not destroy a pending 2FA attempt
        proof.completed(player);
        assertTrue(proof.allowed(player,true));
        clock.set(100+TimeUnit.MINUTES.toNanos(5));
        assertFalse(proof.allowed(player,true));
        clock.set(100);
        assertFalse(proof.allowed(player,true));
        synchronized (store) { proof.passwordVerified(player); }
        clock.set(99);
        proof.completed(player);
        assertFalse(proof.allowed(player,true));
    }
    @Test void enrollmentCannotTurnMissingOrRevokedPasswordIntoProof() {
        var store=mock(RegistrationStore.class);
        var credential=mock(RegistrationStore.ExperimentalGameCredential.class);
        var player=mock(Player.class); UUID id=UUID.randomUUID();
        when(player.isOnline()).thenReturn(true); when(player.getName()).thenReturn("Alice");
        when(player.getUniqueId()).thenReturn(id);
        when(store.experimentalGameCredential("Alice",id)).thenReturn(credential);
        when(store.experimentalGameCredentialValid(credential,"Alice",id)).thenReturn(true);
        var proof=new NamelessFreshLogin(store);
        synchronized (store) {
            assertFalse(proof.pendingBeforeEnrollment(player));
            proof.enrollmentSucceeded(player,false);
            proof.passwordVerified(player);
            assertTrue(proof.pendingBeforeEnrollment(player));
            when(store.experimentalGameCredentialValid(credential,"Alice",id)).thenReturn(false);
            assertFalse(proof.pendingBeforeEnrollment(player));
            proof.enrollmentSucceeded(player,false);
        }
        proof.completed(player);
        assertFalse(proof.allowed(player,true));
    }
}
