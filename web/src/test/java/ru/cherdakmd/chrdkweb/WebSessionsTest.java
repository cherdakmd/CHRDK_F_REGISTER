package ru.cherdakmd.chrdkweb;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WebSessionsTest {
    private final AtomicLong time = new AtomicLong();
    private final WebSessions.Principal alice = new WebSessions.Principal(UUID.randomUUID(), "Alice", 7, UUID.randomUUID());
    private WebSessions sessions(int total, int perAccount) { return new WebSessions(total, perAccount, new SecureRandom(), time::get); }

    @Test void randomSecretsCsrfAndFailClosedVerification() {
        try (var sessions = sessions(8, 8)) {
            var one = sessions.issue(alice, Duration.ofMinutes(10));
            var two = sessions.issue(alice, Duration.ofMinutes(10));
            assertNotEquals(one.sessionToken(), two.sessionToken());
            assertNotEquals(one.csrfToken(), two.csrfToken());
            assertFalse(one.toString().contains(one.sessionToken()));
            assertEquals(alice, sessions.authenticate(one.sessionToken(), principal -> principal.equals(alice)));
            assertNull(sessions.authenticate(one.sessionToken(), principal -> { throw new IllegalStateException(); }));
            assertNotNull(sessions.authenticate(one.sessionToken(), principal -> true));
            assertNull(sessions.authenticate("invalid", principal -> true));
            assertNull(sessions.authenticate(one.sessionToken() + "=", principal -> true));
            assertTrue(sessions.verifyCsrf(one.sessionToken(), one.csrfToken()));
            assertFalse(sessions.verifyCsrf(one.sessionToken(), two.csrfToken()));
            assertFalse(sessions.verifyCsrf(one.sessionToken(), "invalid"));
            assertNull(sessions.authenticate(one.sessionToken(), principal -> false));
            assertNull(sessions.authenticate(one.sessionToken(), principal -> true));
            assertFalse(sessions.verifyCsrf(one.sessionToken(), one.csrfToken()));
            assertNotNull(sessions.authenticate(two.sessionToken(), principal -> true));
        }
    }
    @Test void expiryCapacitiesAndAccountRevocation() {
        try (var sessions = sessions(2, 1)) {
            var first = sessions.issue(alice, Duration.ofSeconds(10));
            assertThrows(IllegalStateException.class, () -> sessions.issue(alice, Duration.ofSeconds(10)));
            var bob = new WebSessions.Principal(UUID.randomUUID(), "Bob", 1, UUID.randomUUID());
            var second = sessions.issue(bob, Duration.ofSeconds(20));
            assertThrows(IllegalStateException.class, () -> sessions.issue(new WebSessions.Principal(UUID.randomUUID(), "Cara", 1, UUID.randomUUID()), Duration.ofSeconds(10)));
            time.set(Duration.ofSeconds(10).toNanos());
            assertNull(sessions.authenticate(first.sessionToken(), p -> true));
            assertFalse(sessions.verifyCsrf(first.sessionToken(), first.csrfToken()));
            var replacement = sessions.issue(alice, Duration.ofSeconds(1));
            sessions.revokeAccount(alice.accountId());
            assertNull(sessions.authenticate(replacement.sessionToken(), p -> true));
            assertNotNull(sessions.authenticate(second.sessionToken(), p -> true));
            assertThrows(IllegalArgumentException.class, () -> sessions.issue(alice, Duration.ZERO));
            assertThrows(IllegalArgumentException.class, () -> sessions.issue(alice, Duration.ofDays(31)));
        }
    }
    @Test void revocationDuringAccountCheckCannotReturnSession() throws Exception {
        try (var sessions = sessions(2, 2); var executor = Executors.newSingleThreadExecutor()) {
            var issued = sessions.issue(alice, Duration.ofHours(1));
            var started = new CountDownLatch(1); var release = new CountDownLatch(1);
            var result = executor.submit(() -> sessions.authenticate(issued.sessionToken(), p -> {
                started.countDown(); return release.await(5, TimeUnit.SECONDS);
            }));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            sessions.revokeAccount(alice.accountId()); release.countDown();
            assertNull(result.get(5, TimeUnit.SECONDS));
        }
    }
    @Test void negativeVerdictRevokesBeforeConcurrentSuccessfulVerificationReturns() throws Exception {
        try (var sessions=sessions(2,2); var executor=Executors.newSingleThreadExecutor()) {
            var issued=sessions.issue(alice,Duration.ofHours(1));
            var entered=new CountDownLatch(1); var release=new CountDownLatch(1);
            var inProgress=executor.submit(() -> sessions.authenticate(issued.sessionToken(),p -> {
                entered.countDown(); return release.await(5,TimeUnit.SECONDS);
            }));
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                assertNull(sessions.refreshCsrf(issued.sessionToken(),p -> false));
            } finally { release.countDown(); }
            assertNull(inProgress.get(5,TimeUnit.SECONDS));
            assertNull(sessions.authenticate(issued.sessionToken(),p -> true));
        }
    }
    @Test void monotonicCounterWrapDoesNotExtendSession() {
        time.set(Long.MAX_VALUE - 5);
        try (var sessions = sessions(2, 2)) {
            var issued = sessions.issue(alice, Duration.ofNanos(10));
            time.set(Long.MIN_VALUE + 2);
            assertNotNull(sessions.authenticate(issued.sessionToken(), p -> true));
            time.set(Long.MIN_VALUE + 4);
            assertNull(sessions.authenticate(issued.sessionToken(), p -> true));
        }
    }
    @Test void concurrentIssuanceNeverExceedsAccountLimit() throws Exception {
        try (var sessions = sessions(8, 1); var executor = Executors.newFixedThreadPool(8)) {
            var start = new CountDownLatch(1);
            var futures = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i=0; i<8; i++) futures.add(executor.submit(() -> {
                start.await();
                try { sessions.issue(alice, Duration.ofHours(1)); return true; }
                catch (IllegalStateException expected) { return false; }
            }));
            start.countDown();
            int successes = 0;
            for (var future : futures) if (future.get(5, TimeUnit.SECONDS)) successes++;
            assertEquals(1, successes);
        }
    }
    @Test void refreshSupportsTabsAndBoundsTheirCsrfSecrets() {
        try (var sessions=sessions(2,2)) {
            var issued=sessions.issue(alice,Duration.ofHours(1));
            var first=sessions.refreshCsrf(issued.sessionToken(),p -> true);
            assertNotNull(first); assertEquals(alice,first.principal());
            assertFalse(first.toString().contains(first.csrfToken()));
            assertTrue(sessions.verifyCsrf(issued.sessionToken(),issued.csrfToken()));
            assertTrue(sessions.verifyCsrf(issued.sessionToken(),first.csrfToken()));
            for (int i=0;i<6;i++) assertNotNull(sessions.refreshCsrf(issued.sessionToken(),p -> true));
            assertTrue(sessions.verifyCsrf(issued.sessionToken(),issued.csrfToken()));
            var latest=sessions.refreshCsrf(issued.sessionToken(),p -> true);
            assertFalse(sessions.verifyCsrf(issued.sessionToken(),issued.csrfToken()));
            assertTrue(sessions.verifyCsrf(issued.sessionToken(),first.csrfToken()));
            assertFalse(sessions.revokeWithCsrf(issued.sessionToken(),issued.csrfToken()));
            assertTrue(sessions.revokeWithCsrf(issued.sessionToken(),latest.csrfToken()));
            assertNull(sessions.refreshCsrf(issued.sessionToken(),p -> true));
        }
    }
    @Test void refreshFailsIfRevokedOrExpiredDuringVerification() throws Exception {
        try (var sessions=sessions(2,2); var executor=Executors.newSingleThreadExecutor()) {
            var issued=sessions.issue(alice,Duration.ofSeconds(10));
            var started=new CountDownLatch(1); var release=new CountDownLatch(1);
            var refresh=executor.submit(() -> sessions.refreshCsrf(issued.sessionToken(),p -> {
                started.countDown(); return release.await(5,TimeUnit.SECONDS);
            }));
            assertTrue(started.await(5,TimeUnit.SECONDS)); sessions.revoke(issued.sessionToken()); release.countDown();
            assertNull(refresh.get(5,TimeUnit.SECONDS));
            var another=sessions.issue(alice,Duration.ofSeconds(10));
            assertNull(sessions.refreshCsrf(another.sessionToken(),p -> { throw new IllegalStateException(); }));
            assertNotNull(sessions.refreshCsrf(another.sessionToken(),p -> true));
            assertNull(sessions.refreshCsrf(another.sessionToken(),p -> false));
            assertNull(sessions.refreshCsrf(another.sessionToken(),p -> true));
            assertFalse(sessions.verifyCsrf(another.sessionToken(),another.csrfToken()));
            var expiring=sessions.issue(alice,Duration.ofSeconds(10));
            time.set(Duration.ofSeconds(10).toNanos());
            assertNull(sessions.refreshCsrf(expiring.sessionToken(),p -> true));
        }
    }
    @Test void restartOrCloseRevokesAll() {
        var sessions = sessions(2, 2);
        var issued = sessions.issue(alice, Duration.ofHours(1));
        sessions.close();
        assertNull(sessions.authenticate(issued.sessionToken(), p -> true));
        assertFalse(sessions.verifyCsrf(issued.sessionToken(), issued.csrfToken()));
        assertThrows(IllegalStateException.class, () -> sessions.issue(alice, Duration.ofHours(1)));
        try (var restarted = sessions(2, 2)) { assertNull(restarted.authenticate(issued.sessionToken(), p -> true)); }
    }
}
