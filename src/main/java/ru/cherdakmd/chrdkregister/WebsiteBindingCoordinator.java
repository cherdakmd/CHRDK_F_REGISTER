package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/**
 * One-use code -> website-only password write, NOT wired to a plugin or endpoint.
 * The identity fence supplied by the caller must serialize all relevant Core
 * identity changes. This component alone is NOT a production authorization,
 * session, rate limiting, lifecycle, migration or recovery implementation.
 * Journal ownership remains with the caller, which must await worker shutdown
 * before closing it. The game password and TOTP must never be passed here.
 */
final class WebsiteBindingCoordinator {
    interface IdentityFence {
        /** In-memory only, called under the shared Core monitor. */
        boolean current(CoreWebGateway.Principal principal);
        /**
         * Off-monitor preflight. Return a single-use, in-memory reservation
         * check to run under that monitor, or null if authorization fails.
         * It must not acquire journal locks or perform I/O when invoked.
         */
        BooleanSupplier prepare(CoreWebGateway.Principal principal);
    }
    private static final class Attempt {
        final CoreWebGateway.Principal principal;
        boolean revoked;
        Thread admitting=Thread.currentThread();
        Attempt(CoreWebGateway.Principal principal) { this.principal=principal; }
    }
    private final Object identityMonitor;
    private final IdentityFence fence;
    private final ExperimentalWebLoginCodes codes;
    private final WebsiteCredentialWriter writer;
    private final Runnable afterConsume;
    private Attempt active;
    // Never evict a live token: eviction could resurrect previously issued evidence.
    private static final int MAX_TRACKED_IDENTITIES=10_000;
    private final java.util.Map<UUID,Object> credentialEpochs=new java.util.HashMap<>();
    private Object snapshotEpoch=new Object();
    private boolean closed;

    WebsiteBindingCoordinator(Object identityMonitor,IdentityFence fence,WebsiteCredentialJournal journal) {
        this(identityMonitor,fence,new ExperimentalWebLoginCodes(1000,java.time.Duration.ofMinutes(5)),
                new WebsiteCredentialWriter(identityMonitor,journal),() -> { });
    }
    /** Test hooks supplied only by isolated callers; no production lifecycle is attached. */
    WebsiteBindingCoordinator(Object identityMonitor,IdentityFence fence,ExperimentalWebLoginCodes codes,
            WebsiteCredentialWriter writer,Runnable afterConsume) {
        this.identityMonitor=Objects.requireNonNull(identityMonitor); this.fence=Objects.requireNonNull(fence);
        this.codes=Objects.requireNonNull(codes); this.writer=Objects.requireNonNull(writer);
        this.afterConsume=Objects.requireNonNull(afterConsume);
    }
    boolean owns(Object monitor,WebsiteCredentialJournal journal) {
        return identityMonitor==monitor && writer.owns(monitor,journal);
    }
    /** Only verified game code may call this; never log or broadcast the returned secret. */
    String issue(CoreWebGateway.Principal principal) {
        synchronized (identityMonitor) {
            if (closed || principal==null || !fence.current(principal)) return null;
            var issued=codes.issue(principal);
            if (active!=null && active.principal.accountId().equals(principal.accountId())) active.revoked=true;
            return issued.secret();
        }
    }
    /** Revoke a pending code and any in-flight operation for this identity. */
    void revokePending(UUID id) {
        if (id==null) return;
        synchronized (identityMonitor) {
            codes.revoke(id);
            if (active!=null && id.equals(active.principal.accountId())) active.revoked=true;
        }
    }
    /**
     * Run off the game thread: KDF and preflight happen synchronously. Caller
     * must rate-limit before this method and provide only a separate website
     * password. A well-formed code is consumed once, even when binding fails.
     * Busy requests are rejected before consuming a code. False after a later
     * revocation does not imply the journal was unchanged: downstream sessions
     * must always independently validate the current identity and credential.
     */
    CompletionStage<Boolean> bind(String code,String expectedName,String sitePassword) {
        if (Thread.holdsLock(identityMonitor)) throw new IllegalStateException("Core monitor must not be held");
        if (expectedName==null || !expectedName.matches("[A-Za-z0-9_]{1,16}")
                || !WebsitePasswordHasher.validPassword(sitePassword)) return CompletableFuture.completedStage(false);
        Attempt attempt;
        synchronized (identityMonitor) {
            if (closed || active!=null) return CompletableFuture.completedStage(false);
            var principal=codes.consume(code);
            if (principal==null || !expectedName.equalsIgnoreCase(principal.playerName()) || !fence.current(principal))
                return CompletableFuture.completedStage(false);
            UUID id=principal.accountId();
            if (!credentialEpochs.containsKey(id) && credentialEpochs.size()>=MAX_TRACKED_IDENTITIES)
                return CompletableFuture.completedStage(false);
            credentialEpochs.put(id,new Object()); snapshotEpoch=new Object();
            active=attempt=new Attempt(principal);
        }
        try {
            afterConsume.run();
            String hash=WebsitePasswordHasher.hash(sitePassword);
            if (!viable(attempt)) { finish(attempt); return CompletableFuture.completedStage(false); }
            BooleanSupplier authorization=fence.prepare(attempt.principal);
            if (authorization==null || !viable(attempt)) { finish(attempt); return CompletableFuture.completedStage(false); }
            var written=writer.tryWriteChecked(attempt.principal.accountId(),attempt.principal.playerName(),hash,() -> {
                if (!Thread.holdsLock(identityMonitor)) throw new IllegalStateException("Core monitor required");
                return active==attempt && !closed && !attempt.revoked && fence.current(attempt.principal)
                        && authorization.getAsBoolean();
            });
            if (written==null) { finish(attempt); return CompletableFuture.completedStage(false); }
            var result=new CompletableFuture<Boolean>();
            written.whenComplete((ignored,error) -> {
                boolean ok=false;
                try {
                    synchronized (identityMonitor) {
                        ok=error==null && active==attempt && !closed && !attempt.revoked && fence.current(attempt.principal);
                        if (active==attempt) { active=null; identityMonitor.notifyAll(); }
                    }
                    result.complete(ok);
                } catch (Throwable failure) {
                    finish(attempt); result.completeExceptionally(failure);
                }
            });
            synchronized (identityMonitor) { attempt.admitting=null; }
            return result.minimalCompletionStage();
        } catch (RuntimeException | Error failure) {
            finish(attempt); throw failure;
        }
    }
    /** Snapshot barrier taken before an off-lock credential journal read. */
    Object snapshotStamp() {
        if (!Thread.holdsLock(identityMonitor)) throw new IllegalStateException("Core monitor required");
        return closed ? null : snapshotEpoch;
    }
    /**
     * Acquire an account-specific stamp only after a verified password and an
     * unchanged snapshot barrier. The map is bounded and never evicts live
     * stamps. Exhaustion fails closed until restart, when sessions also expire.
     */
    Object credentialStampAfterSnapshot(UUID id,Object snapshot) {
        if (!Thread.holdsLock(identityMonitor)) throw new IllegalStateException("Core monitor required");
        if (closed || id==null || snapshot==null || snapshot!=snapshotEpoch
                || (active!=null && id.equals(active.principal.accountId()))) return null;
        var stamp=credentialEpochs.get(id);
        if (stamp==null) {
            if (credentialEpochs.size()>=MAX_TRACKED_IDENTITIES) return null;
            stamp=new Object(); credentialEpochs.put(id,stamp);
        }
        return stamp;
    }
    /** Requires the shared Core monitor and the same account and coordinator. */
    boolean credentialStampValid(UUID id,Object stamp) {
        if (!Thread.holdsLock(identityMonitor)) throw new IllegalStateException("Core monitor required");
        return id!=null && stamp!=null && !closed && stamp==credentialEpochs.get(id)
                && (active==null || !id.equals(active.principal.accountId()));
    }
    private boolean viable(Attempt attempt) {
        synchronized (identityMonitor) {
            return active==attempt && !closed && !attempt.revoked && fence.current(attempt.principal);
        }
    }
    private void finish(Attempt attempt) {
        synchronized (identityMonitor) {
            if (active==attempt) { active=null; identityMonitor.notifyAll(); }
        }
    }
    /**
     * Close admission and await both worker termination and off-thread KDF or
     * preflight. A timeout is not a successful stop: keep dependent stores open
     * and retry. Never call from the game thread or a binding callback.
     */
    void shutdownAndAwait(long timeout,TimeUnit unit) throws IOException,InterruptedException {
        if (Thread.holdsLock(identityMonitor)) throw new IllegalStateException("Core monitor must not be held");
        Objects.requireNonNull(unit);
        if (timeout<0) throw new IllegalArgumentException("Invalid timeout");
        long started=System.nanoTime(), budget=unit.toNanos(timeout);
        synchronized (identityMonitor) {
            if (active!=null && active.admitting==Thread.currentThread()) throw new IllegalStateException("Binding cannot await itself");
            closed=true; codes.close(); if (active!=null) active.revoked=true;
        }
        writer.shutdownAndAwait(timeout,unit);
        synchronized (identityMonitor) {
            while (active!=null) {
                long elapsed=System.nanoTime()-started;
                long remaining=elapsed<0 || elapsed>=budget ? 0 : budget-elapsed;
                if (remaining<=0) throw new IOException("Website binding still running");
                TimeUnit.NANOSECONDS.timedWait(identityMonitor,remaining);
            }
        }
    }
}
