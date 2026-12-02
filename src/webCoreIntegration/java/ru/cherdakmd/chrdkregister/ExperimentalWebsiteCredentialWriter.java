package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Test-only, bounded asynchronous journal writer. This is NOT an authorization
 * production transaction coordinator, recovery protocol, or plugin integration.
 * Never connect it to real accounts: identity changes and crash consistency
 * between Core and the journal have not been solved. The caller owns the journal
 * and must not close it before this worker has actually terminated.
 */
final class ExperimentalWebsiteCredentialWriter {
    private enum State { READY, WRITING, BROKEN, CLOSED }
    private final Object identityMonitor;
    private final ExperimentalWebsiteCredentialJournal journal;
    private final ExecutorService worker;
    private final Runnable beforeWrite,afterWrite,afterReservation;
    private State state=State.READY;

    ExperimentalWebsiteCredentialWriter(Object identityMonitor,ExperimentalWebsiteCredentialJournal journal) {
        this(identityMonitor,journal,() -> { },() -> { },() -> { });
    }
    // Isolated test hook; runs on the worker outside the Core monitor.
    ExperimentalWebsiteCredentialWriter(Object identityMonitor,ExperimentalWebsiteCredentialJournal journal,Runnable beforeWrite) {
        this(identityMonitor,journal,beforeWrite,() -> { },() -> { });
    }
    ExperimentalWebsiteCredentialWriter(Object identityMonitor,ExperimentalWebsiteCredentialJournal journal,Runnable beforeWrite,Runnable afterWrite) {
        this(identityMonitor,journal,beforeWrite,afterWrite,() -> { });
    }
    ExperimentalWebsiteCredentialWriter(Object identityMonitor,ExperimentalWebsiteCredentialJournal journal,Runnable beforeWrite,Runnable afterWrite,Runnable afterReservation) {
        this.identityMonitor=Objects.requireNonNull(identityMonitor);
        this.journal=Objects.requireNonNull(journal);
        this.beforeWrite=Objects.requireNonNull(beforeWrite); this.afterWrite=Objects.requireNonNull(afterWrite);
        this.afterReservation=Objects.requireNonNull(afterReservation);
        worker=Executors.newSingleThreadExecutor(task -> {
            Thread thread=new Thread(task,"synthetic-website-credential-writer");
            thread.setDaemon(true); return thread;
        });
    }

    /**
     * No queuing: null means busy, closed or broken. Completion only reports that
     * the test journal accepted and forced the record, not that Core authorized it.
     * Never call while holding the identity monitor or from the game thread.
     */
    java.util.concurrent.CompletionStage<Void> tryWrite(UUID accountId,String name,String hash) {
        return tryWriteChecked(accountId,name,hash,() -> true);
    }
    /**
     * TEST ONLY. The caller's short in-memory check runs under identityMonitor
     * after the record is forced and before the pending marker is removed. It
     * must not do I/O or acquire the journal lock. Acceptance linearizes here;
     * later revocation must still invalidate all uses of the credential. If it
     * fails or throws, the marker remains and reopening the journal is refused.
     * This does not solve external rollback or safe multi-store recovery.
     */
    java.util.concurrent.CompletionStage<Void> tryWriteChecked(UUID accountId,String name,String hash,java.util.function.BooleanSupplier reserve) {
        Objects.requireNonNull(reserve);
        if (Thread.holdsLock(identityMonitor)) throw new IllegalStateException("Core monitor must not be held");
        var result=new CompletableFuture<Void>();
        synchronized (this) {
            if (state!=State.READY) return null;
            state=State.WRITING;
            try {
                worker.execute(() -> {
                    try {
                        if (Thread.holdsLock(identityMonitor)) throw new IllegalStateException("Core monitor held by writer");
                        journal.beginPendingWrite();
                        beforeWrite.run();
                        journal.putPending(accountId,name,hash);
                        afterWrite.run();
                        synchronized (identityMonitor) {
                            if (!reserve.getAsBoolean()) throw new IOException("Test credential authorization revoked");
                        }
                        afterReservation.run();
                        journal.finishPendingWrite();
                        synchronized (this) { if (state==State.WRITING) state=State.READY; }
                        result.complete(null);
                    } catch (Throwable failure) {
                        synchronized (this) { if (state==State.WRITING) state=State.BROKEN; }
                        result.completeExceptionally(failure);
                    }
                });
            } catch (RuntimeException unavailable) {
                state=State.BROKEN; result.completeExceptionally(unavailable);
            }
        }
        return result.minimalCompletionStage();
    }

    /**
     * Stop accepting work and wait off the game thread. A timeout is not a stop:
     * leave the journal open and retry waiting; never proceed as if shutdown succeeded.
     */
    void shutdownAndAwait(long timeout,TimeUnit unit) throws IOException,InterruptedException {
        if (Thread.holdsLock(identityMonitor)) throw new IllegalStateException("Core monitor must not be held");
        Objects.requireNonNull(unit);
        if (timeout<0) throw new IllegalArgumentException("Invalid timeout");
        synchronized (this) { state=State.CLOSED; worker.shutdown(); }
        if (!worker.awaitTermination(timeout,unit)) throw new IOException("Test writer still running");
    }
}
