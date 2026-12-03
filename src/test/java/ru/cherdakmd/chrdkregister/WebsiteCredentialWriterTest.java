package ru.cherdakmd.chrdkregister;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Synthetic data: no plugin lifecycle, Core transaction, recovery or real player. */
class WebsiteCredentialWriterTest {
    @TempDir Path root;
    private static void await(CountDownLatch latch) {
        try { if (!latch.await(5,TimeUnit.SECONDS)) throw new AssertionError("test timed out"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    @Test void slowDiskDoesNotHoldIdentityMonitorAndOnlyOneWriteIsAdmitted() throws Exception {
        var identity=new Object(); var inWorker=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        UUID id=UUID.randomUUID(); String hash=WebsitePasswordHasher.hash("separate-website-password");
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            var writer=new WebsiteCredentialWriter(identity,journal,() -> {
                assertFalse(Thread.holdsLock(identity)); inWorker.countDown(); await(proceed);
            });
            try (var pool=java.util.concurrent.Executors.newSingleThreadExecutor()) {
                var result=writer.tryWriteChecked(id,"Alice",hash,() -> true); assertNotNull(result); await(inWorker);
                var game=pool.submit(() -> { synchronized(identity) { return true; } });
                assertTrue(game.get(5,TimeUnit.SECONDS));
                assertNull(writer.tryWriteChecked(id,"Alice",hash,() -> true)); assertFalse(result.toCompletableFuture().isDone());
                var forged=result.toCompletableFuture(); forged.complete(null);
                assertFalse(result.toCompletableFuture().isDone()); // callers cannot complete the writer's result
                assertTrue(Files.exists(root.resolve("website-write.pending")));
                synchronized(identity) { assertThrows(IllegalStateException.class,() -> writer.tryWriteChecked(id,"Alice",hash,() -> true)); }
                proceed.countDown(); result.toCompletableFuture().get(5,TimeUnit.SECONDS);
                writer.shutdownAndAwait(5,TimeUnit.SECONDS);
                assertNull(writer.tryWriteChecked(id,"Alice",hash,() -> true));
                assertEquals(id,journal.snapshot().get("alice").accountId());
                assertFalse(Files.exists(root.resolve("website-write.pending")));
            } finally { proceed.countDown(); writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
        }
        assertFalse(Files.readString(root.resolve("website-credentials.log")).contains("separate-website-password"));
        try (var journal=WebsiteCredentialJournal.openExisting(root)) {
            assertTrue(WebsitePasswordHasher.verify("separate-website-password",journal.snapshot().get("alice").hash()));
        }
    }
    @Test void conflictingNameIsRejectedBeforeIntentAndDoesNotBlockOtherAccounts() throws Exception {
        UUID oldId=UUID.randomUUID(), newId=UUID.randomUUID(), bob=UUID.randomUUID();
        String oldHash=WebsitePasswordHasher.hash("original-site-password");
        String newHash=WebsitePasswordHasher.hash("new-separate-password");
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            journal.put(oldId,"Alice",oldHash);
            var writer=new WebsiteCredentialWriter(new Object(),journal);
            try {
                var conflict=writer.tryWriteChecked(newId,"ALICE",newHash,() -> { throw new AssertionError("Must not reserve a conflict"); });
                assertNotNull(conflict);
                var error=assertThrows(ExecutionException.class,() -> conflict.toCompletableFuture().get(5,TimeUnit.SECONDS));
                assertTrue(error.getCause() instanceof WebsiteCredentialJournal.NameConflictException);
                assertFalse(Files.exists(root.resolve("website-write.pending")));
                assertEquals(oldId,journal.snapshot().get("alice").accountId());
                assertEquals(oldHash,journal.snapshot().get("alice").hash());
                var other=writer.tryWriteChecked(bob,"Bob",newHash,() -> true);
                assertNotNull(other); other.toCompletableFuture().get(5,TimeUnit.SECONDS);
            } finally { writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
        }
        try (var journal=WebsiteCredentialJournal.openExisting(root)) {
            assertEquals(oldId,journal.snapshot().get("alice").accountId());
            assertEquals(bob,journal.snapshot().get("bob").accountId());
        }
    }
    @Test void failedWriteClosesAdmissionAndDoesNotClaimSuccess() throws Exception {
        var identity=new Object(); UUID id=UUID.randomUUID();
        String hash=WebsitePasswordHasher.hash("separate-website-password");
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            var writer=new WebsiteCredentialWriter(identity,journal);
            try {
                Files.delete(root.resolve("website-credentials.log"));
                var result=writer.tryWriteChecked(id,"Alice",hash,() -> true); assertNotNull(result);
                assertThrows(ExecutionException.class,() -> result.toCompletableFuture().get(5,TimeUnit.SECONDS));
                assertNull(writer.tryWriteChecked(id,"Alice",hash,() -> true));
            } finally { writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
        }
    }
    @Test void shutdownTimeoutDoesNotPretendTheWorkerStopped() throws Exception {
        var identity=new Object(); var inWorker=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        UUID id=UUID.randomUUID(); String hash=WebsitePasswordHasher.hash("separate-website-password");
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            var writer=new WebsiteCredentialWriter(identity,journal,() -> { inWorker.countDown(); await(proceed); });
            try {
                var result=writer.tryWriteChecked(id,"Alice",hash,() -> true); assertNotNull(result); await(inWorker);
                assertThrows(java.io.IOException.class,() -> writer.shutdownAndAwait(0,TimeUnit.MILLISECONDS));
                assertNull(writer.tryWriteChecked(id,"Alice",hash,() -> true));
                synchronized(identity) { assertThrows(IllegalStateException.class,() -> writer.shutdownAndAwait(0,TimeUnit.MILLISECONDS)); }
                proceed.countDown(); result.toCompletableFuture().get(5,TimeUnit.SECONDS);
            } finally { proceed.countDown(); writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
        }
    }
    @Test void interruptedWritesRemainBlockedOnReopenBeforeAndAfterJournalAppend() throws Exception {
        String hash=WebsitePasswordHasher.hash("separate-website-password");
        for (boolean afterAppend:new boolean[]{false,true}) {
            Path dir=root.resolve(afterAppend ? "after" : "before");
            try (var journal=WebsiteCredentialJournal.createNew(dir)) {
                Runnable stop=() -> { throw new IllegalStateException("synthetic crash"); };
                var writer=new WebsiteCredentialWriter(new Object(),journal,afterAppend ? () -> { } : stop,afterAppend ? stop : () -> { });
                try {
                    var result=writer.tryWriteChecked(UUID.randomUUID(),"Alice",hash,() -> true); assertNotNull(result);
                    assertThrows(ExecutionException.class,() -> result.toCompletableFuture().get(5,TimeUnit.SECONDS));
                    assertNull(writer.tryWriteChecked(UUID.randomUUID(),"Bob",hash,() -> true));
                    assertTrue(Files.exists(dir.resolve("website-write.pending")));
                } finally { writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
            }
            assertThrows(java.io.IOException.class,() -> WebsiteCredentialJournal.openExisting(dir));
            assertTrue(Files.exists(dir.resolve("website-write.pending"))); // no automatic repair
        }
    }

    @Test void revocationBeforeReservationLeavesJournalBlockedAcrossRestart() throws Exception {
        Object identity=new Object(); var active=new java.util.concurrent.atomic.AtomicBoolean(true);
        var writing=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        String hash=WebsitePasswordHasher.hash("separate-website-password");
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            var writer=new WebsiteCredentialWriter(identity,journal,() -> { writing.countDown(); await(proceed); });
            try {
                var result=writer.tryWriteChecked(UUID.randomUUID(),"Alice",hash,() -> {
                    assertTrue(Thread.holdsLock(identity)); return active.get();
                });
                assertNotNull(result); await(writing);
                synchronized(identity) { active.set(false); }
                proceed.countDown();
                assertThrows(ExecutionException.class,() -> result.toCompletableFuture().get(5,TimeUnit.SECONDS));
                assertThrows(java.io.IOException.class,journal::snapshot);
                assertTrue(Files.exists(root.resolve("website-write.pending")));
            } finally { proceed.countDown(); writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
        }
        assertThrows(java.io.IOException.class,() -> WebsiteCredentialJournal.openExisting(root));
    }
    @Test void reservationPrecedesLaterRevocationAndDoesNotHoldCoreDuringDiskCompletion() throws Exception {
        Object identity=new Object(); var active=new java.util.concurrent.atomic.AtomicBoolean(true);
        var reserved=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        String hash=WebsitePasswordHasher.hash("separate-website-password");
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            var writer=new WebsiteCredentialWriter(identity,journal,() -> { },() -> { },() -> {
                assertFalse(Thread.holdsLock(identity)); reserved.countDown(); await(proceed);
            });
            try {
                var result=writer.tryWriteChecked(UUID.randomUUID(),"Alice",hash,() -> {
                    assertTrue(Thread.holdsLock(identity)); return active.get();
                });
                assertNotNull(result); await(reserved);
                synchronized(identity) { active.set(false); } // later revocation wins for future uses
                assertFalse(result.toCompletableFuture().isDone());
                proceed.countDown(); result.toCompletableFuture().get(5,TimeUnit.SECONDS);
                assertFalse(active.get()); assertNotNull(journal.snapshot().get("alice"));
            } finally { proceed.countDown(); writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
        }
    }

    @Test void replacingMarkerDuringWriteCannotReportSuccess() throws Exception {
        Object identity=new Object(); var appended=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        String hash=WebsitePasswordHasher.hash("separate-website-password");
        Path marker=root.resolve("website-write.pending"), old=root.resolve("old-marker"), copy=root.resolve("new-marker");
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            var writer=new WebsiteCredentialWriter(identity,journal,() -> { },() -> { appended.countDown(); await(proceed); });
            try {
                var result=writer.tryWriteChecked(UUID.randomUUID(),"Alice",hash,() -> true);
                assertNotNull(result); await(appended);
                Files.write(copy,Files.readAllBytes(marker)); Files.move(marker,old); Files.move(copy,marker);
                proceed.countDown();
                assertThrows(ExecutionException.class,() -> result.toCompletableFuture().get(5,TimeUnit.SECONDS));
                assertNull(writer.tryWriteChecked(UUID.randomUUID(),"Bob",hash,() -> true));
                Files.delete(marker); Files.move(old,marker);
            } finally { proceed.countDown(); writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
        }
        assertThrows(java.io.IOException.class,() -> WebsiteCredentialJournal.openExisting(root));
    }

    @Test void reservationExceptionKeepsWriterAndJournalClosed() throws Exception {
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            var writer=new WebsiteCredentialWriter(new Object(),journal);
            try {
                var result=writer.tryWriteChecked(UUID.randomUUID(),"Alice",WebsitePasswordHasher.hash("separate-website-password"),
                    () -> { throw new IllegalStateException("synthetic identity failure"); });
                assertNotNull(result);
                assertThrows(ExecutionException.class,() -> result.toCompletableFuture().get(5,TimeUnit.SECONDS));
                assertNull(writer.tryWriteChecked(UUID.randomUUID(),"Bob",WebsitePasswordHasher.hash("separate-website-password"),() -> true));
                assertTrue(Files.exists(root.resolve("website-write.pending")));
            } finally { writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
        }
        assertThrows(java.io.IOException.class,() -> WebsiteCredentialJournal.openExisting(root));
    }
    @Test void completionCallbackCannotAwaitItsOwnWorker() throws Exception {
        var inWorker=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            var writer=new WebsiteCredentialWriter(new Object(),journal,() -> { inWorker.countDown(); await(proceed); });
            try {
                var result=writer.tryWriteChecked(UUID.randomUUID(),"Alice",WebsitePasswordHasher.hash("separate-website-password"),() -> true);
                assertNotNull(result); await(inWorker);
                var callback=result.thenApply(ignored -> {
                    assertThrows(IllegalStateException.class,() -> writer.shutdownAndAwait(5,TimeUnit.SECONDS));
                    return true;
                });
                proceed.countDown(); assertTrue(callback.toCompletableFuture().get(5,TimeUnit.SECONDS));
            } finally { proceed.countDown(); writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
        }
    }

}
