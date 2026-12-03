package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Bounded asynchronous writer for website-only credential hashes.
 * Not wired to a live plugin: callers must supply a real, correctly fenced
 * authorization check, session revocation and recovery before enabling it.
 * The caller owns the journal and must not close it until the worker stops.
 */
final class WebsiteCredentialWriter {
    private enum State { READY, WRITING, BROKEN, CLOSED }
    private final Object identityMonitor;
    private final WebsiteCredentialJournal journal;
    private final ExecutorService worker;
    private final Runnable beforeWrite,afterWrite,afterReservation;
    private State state=State.READY;
    private volatile Thread workerThread;

    WebsiteCredentialWriter(Object identityMonitor,WebsiteCredentialJournal journal) {
        this(identityMonitor,journal,() -> { },() -> { },() -> { });
    }
    // Phase hooks are package-private and only for isolated tests; run outside the monitor.
    WebsiteCredentialWriter(Object identityMonitor,WebsiteCredentialJournal journal,Runnable beforeWrite) {
        this(identityMonitor,journal,beforeWrite,() -> { },() -> { });
    }
    WebsiteCredentialWriter(Object identityMonitor,WebsiteCredentialJournal journal,Runnable beforeWrite,Runnable afterWrite) {
        this(identityMonitor,journal,beforeWrite,afterWrite,() -> { });
    }
    WebsiteCredentialWriter(Object identityMonitor,WebsiteCredentialJournal journal,Runnable beforeWrite,Runnable afterWrite,Runnable afterReservation) {
        this.identityMonitor=Objects.requireNonNull(identityMonitor);
        this.journal=Objects.requireNonNull(journal);
        this.beforeWrite=Objects.requireNonNull(beforeWrite); this.afterWrite=Objects.requireNonNull(afterWrite);
        this.afterReservation=Objects.requireNonNull(afterReservation);
        worker=Executors.newSingleThreadExecutor(task -> {
            Thread thread=new Thread(task,"website-credential-writer");
            thread.setDaemon(true); workerThread=thread; return thread;
        });
    }

    boolean owns(Object monitor,WebsiteCredentialJournal candidate) {
        return identityMonitor==monitor && journal==candidate;
    }

    /**
     * The caller's short in-memory check runs under identityMonitor
     * after the record is forced and before the pending marker is removed. It
     * must not do I/O or acquire the journal lock. Acceptance linearizes here;
     * later revocation must still invalidate all uses of the credential. If it
     * fails or throws, the marker remains and reopening the journal is refused.
     * No queuing: null means busy, closed or broken. Never call with the identity
     * monitor held. Success alone does not authorize subsequent credential use.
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
                        try {
                            journal.beginPendingWriteFor(accountId,name,hash);
                        } catch (WebsiteCredentialJournal.NameConflictException conflict) {
                            // Only this pre-intent conflict is recoverable. All later failures
                            // retain the fail-closed pending marker and break the writer.
                            synchronized (this) { if (state==State.WRITING) state=State.READY; }
                            result.completeExceptionally(conflict);
                            return;
                        }
                        beforeWrite.run();
                        journal.putPending(accountId,name,hash);
                        afterWrite.run();
                        synchronized (identityMonitor) {
                            if (!reserve.getAsBoolean()) throw new IOException("Credential authorization revoked");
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
        if (Thread.currentThread()==workerThread) throw new IllegalStateException("Worker cannot await itself");
        Objects.requireNonNull(unit);
        if (timeout<0) throw new IllegalArgumentException("Invalid timeout");
        synchronized (this) { state=State.CLOSED; worker.shutdown(); }
        if (!worker.awaitTermination(timeout,unit)) throw new IOException("Credential writer still running");
    }
}
