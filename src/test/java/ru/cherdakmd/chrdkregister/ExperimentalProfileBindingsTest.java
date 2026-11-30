package ru.cherdakmd.chrdkregister;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ExperimentalProfileBindingsTest {
    private final UUID alice = UUID.randomUUID();

    @Test void pendingIsNotConfirmationAndSingleUse() {
        var bindings = new ExperimentalProfileBindings();
        var ticket = bindings.begin("Alice", alice).orElseThrow();
        assertTrue(bindings.resolve("Alice").isEmpty());
        assertTrue(bindings.confirm(ticket));
        assertFalse(bindings.confirm(ticket));
        var identity = bindings.resolve("aLiCe").orElseThrow();
        assertEquals("Alice", identity.name());
        assertEquals(alice, identity.id());
        assertFalse(identity.toString().contains(alice.toString()));
        assertFalse(ticket.toString().contains(alice.toString()));
    }

    @Test void staleConnectionCannotConfirmOrAbandonNewConnection() {
        var bindings = new ExperimentalProfileBindings();
        var old = bindings.begin("Alice", alice).orElseThrow();
        var current = bindings.begin("ALICE", alice).orElseThrow();
        bindings.abandon(old);
        assertFalse(bindings.confirm(old));
        assertTrue(bindings.resolve("alice").isEmpty());
        assertTrue(bindings.confirm(current));
        assertEquals("ALICE", bindings.resolve("alice").orElseThrow().name());
        var attacker = bindings.begin("Alice", UUID.randomUUID()).orElseThrow();
        bindings.abandon(attacker);
        assertEquals(alice, bindings.resolve("Alice").orElseThrow().id());
        assertFalse(bindings.faulted());
    }

    @Test void conflictsFailTheWholeInstanceClosed() {
        var bindings = new ExperimentalProfileBindings();
        assertTrue(bindings.confirm(bindings.begin("Alice", alice).orElseThrow()));
        var pending = bindings.begin("Carol", UUID.randomUUID()).orElseThrow();
        assertFalse(bindings.confirm(bindings.begin("Bob", alice).orElseThrow()));
        assertTrue(bindings.faulted());
        assertTrue(bindings.resolve("alice").isEmpty());
        assertTrue(bindings.resolve("bob").isEmpty());
        assertFalse(bindings.confirm(pending));
        bindings.invalidate("Alice");
        assertTrue(bindings.begin("Alice", alice).isEmpty());

        var changed = new ExperimentalProfileBindings();
        assertTrue(changed.confirm(changed.begin("Alice", alice).orElseThrow()));
        assertFalse(changed.confirm(changed.begin("Alice", UUID.randomUUID()).orElseThrow()));
        assertTrue(changed.faulted());
        assertTrue(changed.resolve("Alice").isEmpty());
    }

    @Test void invalidationRejectsInflightTicketsAndRestartIsEmpty() {
        var bindings = new ExperimentalProfileBindings();
        assertTrue(bindings.confirm(bindings.begin("Alice", alice).orElseThrow()));
        var ticket = bindings.begin("Alice", alice).orElseThrow();
        bindings.invalidate("aLiCe");
        assertTrue(bindings.resolve("Alice").isEmpty());
        assertFalse(bindings.confirm(ticket));
        assertTrue(new ExperimentalProfileBindings().resolve("Alice").isEmpty());
    }

    @Test void validatesInputsAndBoundsCapacityIncludingPending() {
        var bindings = new ExperimentalProfileBindings(1);
        assertTrue(bindings.begin(null, alice).isEmpty());
        assertTrue(bindings.begin(" bad", alice).isEmpty());
        assertTrue(bindings.begin("abcdefghijklmnopq", alice).isEmpty());
        assertTrue(bindings.begin("Alice", null).isEmpty());
        assertTrue(bindings.resolve(" ").isEmpty());
        var ticket = bindings.begin("Alice", alice).orElseThrow();
        assertTrue(bindings.begin("Bob", UUID.randomUUID()).isEmpty());
        bindings.abandon(ticket);
        assertTrue(bindings.begin("Bob", UUID.randomUUID()).isPresent());
        assertThrows(IllegalArgumentException.class, () -> new ExperimentalProfileBindings(0));
        assertThrows(IllegalArgumentException.class, () -> new ExperimentalProfileBindings(4097));
    }

    @Test void concurrentConfirmHasOneWinner() throws Exception {
        var bindings = new ExperimentalProfileBindings();
        var ticket = bindings.begin("Alice", alice).orElseThrow();
        try (var executor = Executors.newFixedThreadPool(8)) {
            var start = new CountDownLatch(1);
            var futures = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i = 0; i < 8; i++) futures.add(executor.submit(() -> {
                start.await(); return bindings.confirm(ticket);
            }));
            start.countDown();
            int wins = 0;
            for (var future : futures) if (future.get(5, TimeUnit.SECONDS)) wins++;
            assertEquals(1, wins);
            assertEquals(alice, bindings.resolve("Alice").orElseThrow().id());
        }
    }
}
