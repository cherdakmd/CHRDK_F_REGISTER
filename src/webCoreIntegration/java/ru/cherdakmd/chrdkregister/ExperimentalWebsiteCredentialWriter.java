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
 * fence, transaction coordinator, recovery protocol, or plugin integration.
 * Never connect it to real accounts: identity changes and crash consistency
 * between Core and the journal have not been solved. The caller owns the journal
 * and must not close it before this worker has actually terminated.
 */
final class ExperimentalWebsiteCredentialWriter {
    private enum State { READY, WRITING, BROKEN, CLOSED }
    private final Object identityMonitor;
    private final ExperimentalWebsiteCredentialJournal journal;
    private final ExecutorService worker;
    private final Runnable beforeWrite,afterWrite;
    private State state=State.READY;

    ExperimentalWebsiteCredentialWriter(Object identityMonitor,ExperimentalWebsiteCredentialJournal journal) {
        this(identityMonitor,journal,() -> { },() -> { });
    }
    // Isolated test hook; runs on the worker outside the Core monitor.
    ExperimentalWebsiteCredentialWriter(Object identityMonitor,ExperimentalWebsiteCredentialJournal journal,Runnable beforeWrite) {
        this(identityMonitor,journal,beforeWrite,() -> { });
    }
    ExperimentalWebsiteCredentialWriter(Object identityMonitor,ExperimentalWebsiteCredentialJournal journal,Runnable beforeWrite,Runnable afterWrite) {
        this.identityMonitor=Objects.requireNonNull(identityMonitor);
        this.journal=Objects.requireNonNull(journal);
        this.beforeWrite=Objects.requireNonNull(beforeWrite); this.afterWrite=Objects.requireNonNull(afterWrite);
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
