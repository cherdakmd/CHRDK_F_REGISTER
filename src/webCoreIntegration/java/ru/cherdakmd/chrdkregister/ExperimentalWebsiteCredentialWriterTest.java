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

/** Test-only writer, no plugin, Core transaction, recovery or real player. */
class ExperimentalWebsiteCredentialWriterTest {
    @TempDir Path root;
    private static void await(CountDownLatch latch) {
        try { if (!latch.await(5,TimeUnit.SECONDS)) throw new AssertionError("test timed out"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    @Test void slowDiskDoesNotHoldIdentityMonitorAndOnlyOneWriteIsAdmitted() throws Exception {
        var identity=new Object(); var inWorker=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        UUID id=UUID.randomUUID(); String hash=WebsitePasswordHasher.hash("separate-website-password");
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(root)) {
            var writer=new ExperimentalWebsiteCredentialWriter(identity,journal,() -> {
                assertFalse(Thread.holdsLock(identity)); inWorker.countDown(); await(proceed);
            });
            try (var pool=java.util.concurrent.Executors.newSingleThreadExecutor()) {
                var result=writer.tryWrite(id,"Alice",hash); assertNotNull(result); await(inWorker);
                var game=pool.submit(() -> { synchronized(identity) { return true; } });
                assertTrue(game.get(5,TimeUnit.SECONDS));
                assertNull(writer.tryWrite(id,"Alice",hash)); assertFalse(result.toCompletableFuture().isDone());
                var forged=result.toCompletableFuture(); forged.complete(null);
                assertFalse(result.toCompletableFuture().isDone()); // callers cannot complete the writer's result
                assertTrue(Files.exists(root.resolve("website-write.pending")));
                synchronized(identity) { assertThrows(IllegalStateException.class,() -> writer.tryWrite(id,"Alice",hash)); }
                proceed.countDown(); result.toCompletableFuture().get(5,TimeUnit.SECONDS);
                writer.shutdownAndAwait(5,TimeUnit.SECONDS);
                assertNull(writer.tryWrite(id,"Alice",hash));
                assertEquals(id,journal.snapshot().get("alice").accountId());
                assertFalse(Files.exists(root.resolve("website-write.pending")));
            } finally { proceed.countDown(); writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
        }
        assertFalse(Files.readString(root.resolve("website-credentials.log")).contains("separate-website-password"));
        try (var journal=ExperimentalWebsiteCredentialJournal.openExisting(root)) {
            assertTrue(WebsitePasswordHasher.verify("separate-website-password",journal.snapshot().get("alice").hash()));
        }
    }
    @Test void failedWriteClosesAdmissionAndDoesNotClaimSuccess() throws Exception {
        var identity=new Object(); UUID id=UUID.randomUUID();
        String hash=WebsitePasswordHasher.hash("separate-website-password");
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(root)) {
            var writer=new ExperimentalWebsiteCredentialWriter(identity,journal);
            try {
                Files.delete(root.resolve("website-credentials.log"));
                var result=writer.tryWrite(id,"Alice",hash); assertNotNull(result);
                assertThrows(ExecutionException.class,() -> result.toCompletableFuture().get(5,TimeUnit.SECONDS));
                assertNull(writer.tryWrite(id,"Alice",hash));
            } finally { writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
        }
    }
    @Test void shutdownTimeoutDoesNotPretendTheWorkerStopped() throws Exception {
        var identity=new Object(); var inWorker=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        UUID id=UUID.randomUUID(); String hash=WebsitePasswordHasher.hash("separate-website-password");
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(root)) {
            var writer=new ExperimentalWebsiteCredentialWriter(identity,journal,() -> { inWorker.countDown(); await(proceed); });
            try {
                var result=writer.tryWrite(id,"Alice",hash); assertNotNull(result); await(inWorker);
                assertThrows(java.io.IOException.class,() -> writer.shutdownAndAwait(0,TimeUnit.MILLISECONDS));
                assertNull(writer.tryWrite(id,"Alice",hash));
                synchronized(identity) { assertThrows(IllegalStateException.class,() -> writer.shutdownAndAwait(0,TimeUnit.MILLISECONDS)); }
                proceed.countDown(); result.toCompletableFuture().get(5,TimeUnit.SECONDS);
            } finally { proceed.countDown(); writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
        }
    }
    @Test void interruptedWritesRemainBlockedOnReopenBeforeAndAfterJournalAppend() throws Exception {
        String hash=WebsitePasswordHasher.hash("separate-website-password");
        for (boolean afterAppend:new boolean[]{false,true}) {
            Path dir=root.resolve(afterAppend ? "after" : "before");
            try (var journal=ExperimentalWebsiteCredentialJournal.createNew(dir)) {
                Runnable stop=() -> { throw new IllegalStateException("synthetic crash"); };
                var writer=new ExperimentalWebsiteCredentialWriter(new Object(),journal,afterAppend ? () -> { } : stop,afterAppend ? stop : () -> { });
                try {
                    var result=writer.tryWrite(UUID.randomUUID(),"Alice",hash); assertNotNull(result);
                    assertThrows(ExecutionException.class,() -> result.toCompletableFuture().get(5,TimeUnit.SECONDS));
                    assertNull(writer.tryWrite(UUID.randomUUID(),"Bob",hash));
                    assertTrue(Files.exists(dir.resolve("website-write.pending")));
                } finally { writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
            }
            assertThrows(java.io.IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(dir));
            assertTrue(Files.exists(dir.resolve("website-write.pending"))); // no automatic repair
        }
    }

    @Test void revocationBeforeReservationLeavesJournalBlockedAcrossRestart() throws Exception {
        Object identity=new Object(); var active=new java.util.concurrent.atomic.AtomicBoolean(true);
        var writing=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        String hash=WebsitePasswordHasher.hash("separate-website-password");
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(root)) {
            var writer=new ExperimentalWebsiteCredentialWriter(identity,journal,() -> { writing.countDown(); await(proceed); });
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
        assertThrows(java.io.IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(root));
    }
    @Test void reservationPrecedesLaterRevocationAndDoesNotHoldCoreDuringDiskCompletion() throws Exception {
        Object identity=new Object(); var active=new java.util.concurrent.atomic.AtomicBoolean(true);
        var reserved=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        String hash=WebsitePasswordHasher.hash("separate-website-password");
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(root)) {
            var writer=new ExperimentalWebsiteCredentialWriter(identity,journal,() -> { },() -> { },() -> {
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
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(root)) {
            var writer=new ExperimentalWebsiteCredentialWriter(identity,journal,() -> { },() -> { appended.countDown(); await(proceed); });
            try {
                var result=writer.tryWriteChecked(UUID.randomUUID(),"Alice",hash,() -> true);
                assertNotNull(result); await(appended);
                Files.write(copy,Files.readAllBytes(marker)); Files.move(marker,old); Files.move(copy,marker);
                proceed.countDown();
                assertThrows(ExecutionException.class,() -> result.toCompletableFuture().get(5,TimeUnit.SECONDS));
                assertNull(writer.tryWrite(UUID.randomUUID(),"Bob",hash));
                Files.delete(marker); Files.move(old,marker);
            } finally { proceed.countDown(); writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
        }
        assertThrows(java.io.IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(root));
    }

}
