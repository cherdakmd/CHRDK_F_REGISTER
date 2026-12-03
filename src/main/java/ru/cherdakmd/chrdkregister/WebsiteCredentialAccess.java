package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/**
 * Isolated website-only password evidence; NOT registered with a plugin or web
 * endpoint. Caller must provide a trustworthy, revocable Core identity fence,
 * admission limits, proper session/CSRF handling and a recovery lifecycle.
 * Journal and coordinator must have this same monitor and exclusive ownership:
 * all credential mutations must go through this coordinator. This does not
 * provide an external anti-rollback anchor or atomic cross-store transactions.
 * All methods doing I/O or KDF must run off the game thread and off the monitor.
 */
final class WebsiteCredentialAccess {
    interface IdentityFence {
        /** Resolve an existing stable identity off-monitor; knowing an id is not authentication. */
        CoreWebGateway.Principal resolve(UUID id);
        /** Off-monitor I/O preflight; return a short single-use, in-memory check or null. */
        BooleanSupplier prepare(CoreWebGateway.Principal principal);
        /** Memory-only current identity check; caller holds the shared monitor. */
        boolean current(CoreWebGateway.Principal principal);
    }
    static final class Evidence {
        private final WebsiteCredentialAccess owner;
        private final CoreWebGateway.Principal principal;
        private final WebsiteCredentialJournal.Entry entry;
        private final Object stamp;
        private Evidence(WebsiteCredentialAccess owner,CoreWebGateway.Principal principal,WebsiteCredentialJournal.Entry entry,Object stamp) {
            this.owner=owner; this.principal=principal; this.entry=entry; this.stamp=stamp;
        }
        CoreWebGateway.Principal principal() { return principal; }
        @Override public String toString() { return "WebsiteEvidence[redacted]"; }
    }
    /** Experimental, single-use off-lock preflight; not a production publication fence. */
    static final class PreparedCompletion {
        private final WebsiteCredentialAccess owner;
        private final Evidence evidence;
        private final BooleanSupplier identityReservation;
        private final long created=System.nanoTime();
        private boolean consumed;
        private PreparedCompletion(WebsiteCredentialAccess owner,Evidence evidence,BooleanSupplier identityReservation) {
            this.owner=owner; this.evidence=evidence; this.identityReservation=identityReservation;
        }
        @Override public String toString() { return "WebsitePreparedCompletion[redacted]"; }
    }
    private final Object monitor;
    private final WebsiteBindingCoordinator coordinator;
    private final WebsiteCredentialJournal journal;
    private final IdentityFence fence;
    private final Semaphore hashing=new Semaphore(2);
    private final String dummyHash;
    private final ThreadLocal<Boolean> runningHere=ThreadLocal.withInitial(() -> false);
    private boolean closed;
    private int running;

    /** KDF initialization also runs off the game thread. Caller retains journal ownership. */
    WebsiteCredentialAccess(Object monitor,WebsiteBindingCoordinator coordinator,WebsiteCredentialJournal journal,IdentityFence fence) {
        this.monitor=Objects.requireNonNull(monitor); this.coordinator=Objects.requireNonNull(coordinator);
        this.journal=Objects.requireNonNull(journal); this.fence=Objects.requireNonNull(fence);
        if (Thread.holdsLock(monitor)) throw new IllegalStateException("Core monitor must not be held");
        if (!coordinator.owns(monitor,journal)) throw new IllegalArgumentException("Credential components do not share ownership");
        dummyHash=WebsitePasswordHasher.hash("unused synthetic website password");
    }
    /** Call only after independent per-peer/account/aggregate admission. */
    Evidence authenticate(String name,String websitePassword) {
        if (Thread.holdsLock(monitor)) throw new IllegalStateException("Core monitor must not be held");
        if (name==null || !name.matches("[A-Za-z0-9_]{1,16}") || !WebsitePasswordHasher.validPassword(websitePassword)
                || !hashing.tryAcquire()) return null;
        boolean admitted=false;
        try {
            if (!begin()) return null;
            admitted=true;
            Object snapshot;
            synchronized (monitor) { snapshot=coordinator.snapshotStamp(); }
            if (snapshot==null) return null;
            WebsiteCredentialJournal.Entry entry;
            try { entry=journal.snapshot().get(name.toLowerCase(Locale.ROOT)); }
            catch (WebsiteCredentialJournal.WriteInProgressException busy) { throw new java.io.UncheckedIOException(busy); }
            catch (IOException | RuntimeException unavailable) { return null; }
            if (!WebsitePasswordHasher.verify(websitePassword,entry==null ? dummyHash : entry.hash()) || entry==null) return null;
            var principal=fence.resolve(entry.accountId());
            if (principal==null || !entry.accountId().equals(principal.accountId()) || principal.playerName()==null
                    || !entry.name().equals(principal.playerName().toLowerCase(Locale.ROOT))) return null;
            var reservation=fence.prepare(principal);
            if (reservation==null) return null;
            synchronized (monitor) {
                if (closed || !fence.current(principal)) return null;
                Object stamp=coordinator.credentialStampAfterSnapshot(entry.accountId(),snapshot);
                if (stamp==null || !reservation.getAsBoolean()) return null;
                return new Evidence(this,principal,entry,stamp);
            }
        } finally { if (admitted) end(); hashing.release(); }
    }
    /**
     * Preflight disk and Core identity off-lock. The result is single-use and
     * must be consumed promptly under the shared monitor. An external file can
     * still change between preflight and reservation: this is experimental,
     * not an external anti-rollback or production publication fence.
     */
    PreparedCompletion prepareCompletion(Evidence evidence) {
        if (Thread.holdsLock(monitor)) throw new IllegalStateException("Core monitor must not be held");
        if (evidence==null || evidence.owner!=this || !begin()) return null;
        try {
            synchronized (monitor) {
                if (closed || !coordinator.credentialStampValid(evidence.entry.accountId(),evidence.stamp)) return null;
            }
            WebsiteCredentialJournal.Entry entry;
            try { entry=journal.snapshot().get(evidence.entry.name()); }
            catch (WebsiteCredentialJournal.WriteInProgressException busy) { throw new java.io.UncheckedIOException(busy); }
            catch (IOException | RuntimeException unavailable) { return null; }
            if (!evidence.entry.equals(entry)) return null;
            var reservation=fence.prepare(evidence.principal);
            if (reservation==null) return null;
            return new PreparedCompletion(this,evidence,reservation);
        } finally { end(); }
    }
    /** Consume even on failure. All checks here are strictly in-memory. */
    boolean reservePrepared(PreparedCompletion prepared) {
        if (!Thread.holdsLock(monitor)) throw new IllegalStateException("Core monitor required");
        if (prepared==null || prepared.owner!=this || prepared.consumed) return false;
        prepared.consumed=true;
        long age=System.nanoTime()-prepared.created;
        var evidence=prepared.evidence;
        return age>=0 && age<TimeUnit.MINUTES.toNanos(1) && !closed
                && coordinator.credentialStampValid(evidence.entry.accountId(),evidence.stamp)
                && fence.current(evidence.principal) && prepared.identityReservation.getAsBoolean();
    }
    /**
     * Serializes an immediate in-memory issuer against binding and Core
     * revocation. Not a forum write fence: the callback must not perform I/O.
     */
    <T> T complete(Evidence evidence,Function<Evidence,T> issuer) {
        Objects.requireNonNull(issuer);
        var prepared=prepareCompletion(evidence);
        if (prepared==null) return null;
        synchronized (monitor) { return reservePrepared(prepared) ? issuer.apply(evidence) : null; }
    }
    boolean valid(Evidence evidence) { return Boolean.TRUE.equals(complete(evidence,ignored -> true)); }
    private boolean begin() {
        if (runningHere.get()) throw new IllegalStateException("Reentrant access is not supported");
        synchronized (monitor) {
            if (closed) return false;
            running++; runningHere.set(true); return true;
        }
    }
    private void end() {
        synchronized (monitor) { running--; runningHere.remove(); monitor.notifyAll(); }
    }
    /** Stop admission and wait for all in-flight KDF and validation; timeout is not a stop. */
    void shutdownAndAwait(long timeout,TimeUnit unit) throws IOException,InterruptedException {
        if (Thread.holdsLock(monitor) || runningHere.get()) throw new IllegalStateException("Cannot await under Core or from access callback");
        Objects.requireNonNull(unit); if (timeout<0) throw new IllegalArgumentException("Invalid timeout");
        long start=System.nanoTime(), budget=unit.toNanos(timeout);
        synchronized (monitor) {
            closed=true;
            while (running>0) {
                long elapsed=System.nanoTime()-start;
                long remaining=elapsed<0 || elapsed>=budget ? 0 : budget-elapsed;
                if (remaining<=0) throw new IOException("Website credential checks still running");
                TimeUnit.NANOSECONDS.timedWait(monitor,remaining);
            }
        }
    }
}
