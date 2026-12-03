package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;
import static org.junit.jupiter.api.Assertions.*;

/** Isolated synthetic identities. Not a plugin, rate limiter or production fence. */
class WebsiteBindingCoordinatorTest {
    @TempDir Path root;
    private static final String PASSWORD="synthetic-site-password";
    private static CoreWebGateway.Principal principal() {
        return new CoreWebGateway.Principal(UUID.randomUUID(),"Alice",1,UUID.randomUUID());
    }
    private static boolean get(java.util.concurrent.CompletionStage<Boolean> result) throws Exception {
        return result.toCompletableFuture().get(10,TimeUnit.SECONDS);
    }
    private static void await(CountDownLatch latch) {
        try { if (!latch.await(10,TimeUnit.SECONDS)) throw new AssertionError("test timed out"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    private static WebsiteBindingCoordinator.IdentityFence fence(Object monitor,AtomicReference<CoreWebGateway.Principal> current) {
        return new WebsiteBindingCoordinator.IdentityFence() {
            public boolean current(CoreWebGateway.Principal p) { assertTrue(Thread.holdsLock(monitor)); return p.equals(current.get()); }
            public BooleanSupplier prepare(CoreWebGateway.Principal p) {
                assertFalse(Thread.holdsLock(monitor));
                return () -> { assertTrue(Thread.holdsLock(monitor)); return p.equals(current.get()); };
            }
        };
    }
    @Test void oneUseAndRestartStoreOnlyWebsitePasswordHash() throws Exception {
        Object monitor=new Object(); var p=principal(); var current=new AtomicReference<>(p);
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            var site=new WebsiteBindingCoordinator(monitor,fence(monitor,current),journal);
            try {
                String code=site.issue(p); assertNotNull(code);
                assertFalse(get(site.bind(code,"Alice","short"))); // invalid form does not consume
                assertTrue(get(site.bind(code,"ALICE",PASSWORD)));
                assertFalse(get(site.bind(code,"Alice","other-website-password")));
                var entry=journal.snapshot().get("alice"); assertEquals(p.accountId(),entry.accountId());
                assertTrue(WebsitePasswordHasher.verify(PASSWORD,entry.hash()));
                assertFalse(WebsitePasswordHasher.verify("synthetic-game-password",entry.hash()));
            } finally { site.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
        assertFalse(Files.readString(root.resolve("website-credentials.log")).contains(PASSWORD));
        try (var journal=WebsiteCredentialJournal.openExisting(root)) {
            assertTrue(WebsitePasswordHasher.verify(PASSWORD,journal.snapshot().get("alice").hash()));
        }
    }
    @Test void conflictingOldIdentityDoesNotBlockBindingAnotherAccount() throws Exception {
        Object monitor=new Object(); var alice=principal();
        var bob=new CoreWebGateway.Principal(UUID.randomUUID(),"Bob",1,UUID.randomUUID());
        var current=new AtomicReference<>(alice); UUID previous=UUID.randomUUID();
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            journal.put(previous,"Alice",WebsitePasswordHasher.hash("previous-website-password"));
            var site=new WebsiteBindingCoordinator(monitor,fence(monitor,current),journal);
            try {
                String code=site.issue(alice); assertNotNull(code);
                assertFalse(get(site.bind(code,"Alice",PASSWORD)));
                assertFalse(get(site.bind(code,"Alice",PASSWORD))); // rejected attempt consumed the code
                assertFalse(Files.exists(root.resolve("website-write.pending")));
                assertEquals(previous,journal.snapshot().get("alice").accountId());
                synchronized (monitor) { current.set(bob); }
                assertTrue(get(site.bind(site.issue(bob),"Bob",PASSWORD)));
            } finally { site.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
        try (var journal=WebsiteCredentialJournal.openExisting(root)) {
            assertEquals(previous,journal.snapshot().get("alice").accountId());
            assertEquals(bob.accountId(),journal.snapshot().get("bob").accountId());
        }
    }
    @Test void wrongNameConsumesCodeAndReplacementInvalidatesPreviousCode() throws Exception {
        Object monitor=new Object(); var p=principal(); var current=new AtomicReference<>(p);
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            var site=new WebsiteBindingCoordinator(monitor,fence(monitor,current),journal);
            try {
                String first=site.issue(p), second=site.issue(p);
                assertFalse(get(site.bind(first,"Alice",PASSWORD)));
                assertFalse(get(site.bind(second,"Bob",PASSWORD)));
                assertFalse(get(site.bind(second,"Alice",PASSWORD)));
                assertTrue(journal.snapshot().isEmpty());
            } finally { site.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
    }
    @Test void expireRevokeAndCloseInvalidateCodes() throws Exception {
        Object monitor=new Object(); var p=principal(); var current=new AtomicReference<>(p); var clock=new AtomicLong();
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            var codes=new ExperimentalWebLoginCodes(2,Duration.ofSeconds(10),new SecureRandom(),clock::get);
            var site=new WebsiteBindingCoordinator(monitor,fence(monitor,current),codes,new WebsiteCredentialWriter(monitor,journal),() -> { });
            String expired=site.issue(p); clock.set(Duration.ofSeconds(10).toNanos());
            assertFalse(get(site.bind(expired,"Alice",PASSWORD)));
            String revoked=site.issue(p); site.revokePending(p.accountId()); assertFalse(get(site.bind(revoked,"Alice",PASSWORD)));
            String closed=site.issue(p); site.shutdownAndAwait(10,TimeUnit.SECONDS);
            assertFalse(get(site.bind(closed,"Alice",PASSWORD))); assertNull(site.issue(p));
            assertTrue(journal.snapshot().isEmpty());
        }
    }
    @Test void identityRevokedDuringHashCannotCommitAndCodeCannotBeReused() throws Exception {
        Object monitor=new Object(); var p=principal(); var current=new AtomicReference<>(p);
        var consumed=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        try (var journal=WebsiteCredentialJournal.createNew(root);
             var pool=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var site=new WebsiteBindingCoordinator(monitor,fence(monitor,current),new ExperimentalWebLoginCodes(2,Duration.ofMinutes(1)),
                    new WebsiteCredentialWriter(monitor,journal),() -> { consumed.countDown(); await(proceed); });
            try {
                String code=site.issue(p); var operation=pool.submit(() -> get(site.bind(code,"Alice",PASSWORD)));
                await(consumed); synchronized(monitor) { current.set(null); } proceed.countDown();
                assertFalse(operation.get(10,TimeUnit.SECONDS));
                synchronized(monitor) { current.set(p); }
                assertFalse(get(site.bind(code,"Alice",PASSWORD)));
                assertTrue(journal.snapshot().isEmpty());
                assertFalse(Files.exists(root.resolve("website-write.pending")));
            } finally { proceed.countDown(); site.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
        try (var journal=WebsiteCredentialJournal.openExisting(root)) { assertTrue(journal.snapshot().isEmpty()); }
    }
    @Test void issuingNewCodeRevokesAnOlderInFlightAttemptBeforeReservation() throws Exception {
        Object monitor=new Object(); var p=principal(); var current=new AtomicReference<>(p);
        var consumed=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        try (var journal=WebsiteCredentialJournal.createNew(root);
             var pool=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var site=new WebsiteBindingCoordinator(monitor,fence(monitor,current),new ExperimentalWebLoginCodes(2,Duration.ofMinutes(1)),
                    new WebsiteCredentialWriter(monitor,journal),() -> { consumed.countDown(); await(proceed); });
            try {
                var first=site.issue(p); var result=pool.submit(() -> get(site.bind(first,"Alice",PASSWORD)));
                await(consumed); var second=site.issue(p); assertNotEquals(first,second); proceed.countDown();
                assertFalse(result.get(10,TimeUnit.SECONDS));
                assertFalse(Files.exists(root.resolve("website-write.pending")));
                assertTrue(get(site.bind(second,"Alice",PASSWORD)));
            } finally { proceed.countDown(); site.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
    }
    @Test void busyAttemptDoesNotConsumeOtherCode() throws Exception {
        Object monitor=new Object(); var p=principal(); var other=new CoreWebGateway.Principal(UUID.randomUUID(),"Bob",1,UUID.randomUUID());
        var entered=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        var all=new WebsiteBindingCoordinator.IdentityFence() {
            public boolean current(CoreWebGateway.Principal x) { assertTrue(Thread.holdsLock(monitor)); return true; }
            public BooleanSupplier prepare(CoreWebGateway.Principal x) { assertFalse(Thread.holdsLock(monitor)); return () -> true; }
        };
        try (var journal=WebsiteCredentialJournal.createNew(root);
             var pool=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var site=new WebsiteBindingCoordinator(monitor,all,new ExperimentalWebLoginCodes(2,Duration.ofMinutes(1)),
                    new WebsiteCredentialWriter(monitor,journal),() -> { entered.countDown(); await(proceed); });
            try {
                var alice=site.issue(p); var bob=site.issue(other);
                var first=pool.submit(() -> get(site.bind(alice,"Alice",PASSWORD))); await(entered);
                assertFalse(get(site.bind(bob,"Bob",PASSWORD))); proceed.countDown(); assertTrue(first.get(10,TimeUnit.SECONDS));
                assertTrue(get(site.bind(bob,"Bob",PASSWORD)));
                assertEquals(2,journal.snapshot().size());
            } finally { proceed.countDown(); site.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
    }
    @Test void sameCodeConcurrentUseHasAtMostOneWinner() throws Exception {
        Object monitor=new Object(); var p=principal(); var current=new AtomicReference<>(p);
        try (var journal=WebsiteCredentialJournal.createNew(root);
             var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var site=new WebsiteBindingCoordinator(monitor,fence(monitor,current),journal);
            try {
                var code=site.issue(p); var start=new CountDownLatch(1);
                var a=pool.submit(() -> { await(start); return get(site.bind(code,"Alice",PASSWORD)); });
                var b=pool.submit(() -> { await(start); return get(site.bind(code,"Alice",PASSWORD)); });
                start.countDown(); assertTrue(a.get(10,TimeUnit.SECONDS) ^ b.get(10,TimeUnit.SECONDS));
            } finally { site.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
    }
    @Test void failedPreflightConsumesCodeWithoutCreatingMarker() throws Exception {
        Object monitor=new Object(); var p=principal();
        var denied=new WebsiteBindingCoordinator.IdentityFence() {
            public boolean current(CoreWebGateway.Principal x) { return true; }
            public BooleanSupplier prepare(CoreWebGateway.Principal x) { return null; }
        };
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            var site=new WebsiteBindingCoordinator(monitor,denied,journal);
            try {
                var code=site.issue(p); assertFalse(get(site.bind(code,"Alice",PASSWORD)));
                assertFalse(get(site.bind(code,"Alice",PASSWORD))); assertTrue(journal.snapshot().isEmpty());
                assertFalse(Files.exists(root.resolve("website-write.pending")));
            } finally { site.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
    }
    @Test void shutdownWhileHashIsInFlightPreventsLaterWrite() throws Exception {
        Object monitor=new Object(); var p=principal(); var current=new AtomicReference<>(p);
        var consumed=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        try (var journal=WebsiteCredentialJournal.createNew(root);
             var pool=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var site=new WebsiteBindingCoordinator(monitor,fence(monitor,current),new ExperimentalWebLoginCodes(2,Duration.ofMinutes(1)),
                    new WebsiteCredentialWriter(monitor,journal),() -> { consumed.countDown(); await(proceed); });
            try {
                String code=site.issue(p); var result=pool.submit(() -> get(site.bind(code,"Alice",PASSWORD))); await(consumed);
                assertThrows(IOException.class,() -> site.shutdownAndAwait(0,TimeUnit.MILLISECONDS));
                assertNull(site.issue(p)); proceed.countDown(); assertFalse(result.get(10,TimeUnit.SECONDS));
                site.shutdownAndAwait(10,TimeUnit.SECONDS); assertTrue(journal.snapshot().isEmpty());
            } finally { proceed.countDown(); site.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
    }
    @Test void anotherIdentityCannotTakeOverBoundName() throws Exception {
        Object monitor=new Object(); var p=principal(); var other=principal(); var current=new AtomicReference<>(p);
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            var site=new WebsiteBindingCoordinator(monitor,fence(monitor,current),journal);
            try {
                assertTrue(get(site.bind(site.issue(p),"Alice",PASSWORD)));
                synchronized(monitor) { current.set(other); }
                assertFalse(get(site.bind(site.issue(other),"Alice","another-website-password")));
                assertFalse(Files.exists(root.resolve("website-write.pending")));
                assertEquals(p.accountId(),journal.snapshot().get("alice").accountId());
            } finally { site.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
        try (var journal=WebsiteCredentialJournal.openExisting(root)) {
            assertEquals(p.accountId(),journal.snapshot().get("alice").accountId());
        }
    }
    @Test void revocationAfterReservationReportsFailureButCannotUndoTheDurableRecord() throws Exception {
        Object monitor=new Object(); var p=principal(); var current=new AtomicReference<>(p);
        var reserved=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            var writer=new WebsiteCredentialWriter(monitor,journal,() -> { },() -> { },() -> { reserved.countDown(); await(proceed); });
            var site=new WebsiteBindingCoordinator(monitor,fence(monitor,current),new ExperimentalWebLoginCodes(2,Duration.ofMinutes(1)),writer,() -> { });
            try {
                var result=site.bind(site.issue(p),"Alice",PASSWORD); await(reserved);
                site.revokePending(p.accountId()); proceed.countDown(); assertFalse(get(result));
                // The reservation was already made: false does not mean an undone write.
                assertTrue(WebsitePasswordHasher.verify(PASSWORD,journal.snapshot().get("alice").hash()));
            } finally { proceed.countDown(); site.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
        try (var journal=WebsiteCredentialJournal.openExisting(root)) {
            assertNotNull(journal.snapshot().get("alice"));
        }
    }
    @Test void shutdownTimeoutDuringWriteMustNotCloseJournalOrReportSuccess() throws Exception {
        Object monitor=new Object(); var p=principal(); var current=new AtomicReference<>(p);
        var writing=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            var writer=new WebsiteCredentialWriter(monitor,journal,() -> { writing.countDown(); await(proceed); });
            var site=new WebsiteBindingCoordinator(monitor,fence(monitor,current),new ExperimentalWebLoginCodes(2,Duration.ofMinutes(1)),writer,() -> { });
            try {
                var result=site.bind(site.issue(p),"Alice",PASSWORD); await(writing);
                assertThrows(IOException.class,() -> site.shutdownAndAwait(0,TimeUnit.MILLISECONDS));
                assertNull(site.issue(p)); proceed.countDown(); assertFalse(get(result));
            } finally { proceed.countDown(); site.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
        assertThrows(IOException.class,() -> WebsiteCredentialJournal.openExisting(root));
    }

}
