package ru.cherdakmd.chrdkweb;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * In-memory session building block, NOT a login implementation.
 * issue() is only safe after the Core has verified every required factor. A caller must
 * provide a fresh Core-backed account verifier on every request. HTTP integration also
 * requires HTTPS, Secure/HttpOnly/SameSite cookies, origin checks and CSRF protection.
 * This class is not exposed by the current read-only HTTP server.
 */
final class WebSessions implements AutoCloseable {
    private static final int TOKEN_BYTES = 32, MAX_CSRF_TOKENS = 8;
    private static final Duration MAX_TTL = Duration.ofDays(30);
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private final SecureRandom random;
    private final LongSupplier clock;
    private final int maxSessions, maxPerAccount;
    private final Map<String, Entry> entries = new HashMap<>();
    private boolean closed;

    /** Revision and random Core epoch must be rechecked with Core for every request. */
    record Principal(UUID accountId, String playerName, long securityRevision, UUID coreEpoch) {
        Principal {
            Objects.requireNonNull(accountId, "accountId");
            Objects.requireNonNull(coreEpoch, "coreEpoch");
            if (playerName == null || !playerName.matches("[A-Za-z0-9_]{1,16}") || securityRevision < 0)
                throw new IllegalArgumentException("Invalid principal");
        }
    }
    @FunctionalInterface interface AccountVerifier {
        // True only if still registered, unlocked, unchanged and all required factors remain satisfied.
        boolean isValid(Principal principal) throws Exception;
    }
    /**
     * Opaque server-side binding to evidence for one session. Must not capture
     * passwords, tokens or request data. Runs without the session monitor.
     * It is a building block, not an issuance/publication fence.
     */
    @FunctionalInterface interface SessionBinding {
        boolean isValid(Principal principal) throws Exception;
    }
    /**
     * Experimental split check: prepare may do I/O outside session/Core locks;
     * the returned short, single-use callback must be memory-only and consumed
     * under the caller's Core identity fence. Not enabled by WebPlugin.
     */
    interface FencedSessionBinding extends SessionBinding {
        java.util.function.BooleanSupplier prepare(Principal principal) throws Exception;
    }
    static final class PreparedAuthorization {
        private final WebSessions owner;
        private final String key;
        private final Entry entry;
        private final java.util.function.BooleanSupplier reservation;
        private final long created;
        private boolean consumed;
        private PreparedAuthorization(WebSessions owner,String key,Entry entry,java.util.function.BooleanSupplier reservation,long created) {
            this.owner=owner; this.key=key; this.entry=entry; this.reservation=reservation; this.created=created;
        }
        @Override public String toString() { return "WebPreparedAuthorization[redacted]"; }
    }
    /** Secret material must never be logged or stored in URLs. */
    static final class Issued {
        private final String sessionToken, csrfToken;
        private Issued(String sessionToken, String csrfToken) { this.sessionToken=sessionToken; this.csrfToken=csrfToken; }
        String sessionToken() { return sessionToken; }
        String csrfToken() { return csrfToken; }
        @Override public String toString() { return "Issued[redacted]"; }
    }
    /** Returned only to an authenticated same-origin caller; never logged. */
    static final class Refreshed {
        private final Principal principal;
        private final String csrfToken;
        private Refreshed(Principal principal, String csrfToken) { this.principal=principal; this.csrfToken=csrfToken; }
        Principal principal() { return principal; }
        String csrfToken() { return csrfToken; }
        @Override public String toString() { return "Refreshed[redacted]"; }
    }
    // Access to this bounded collection is always under the session monitor.
    private record Entry(Principal principal, long createdAt, long ttlNanos, java.util.ArrayDeque<byte[]> csrfHashes, SessionBinding binding) { }

    WebSessions(int maxSessions, int maxPerAccount) {
        this(maxSessions, maxPerAccount, new SecureRandom(), System::nanoTime);
    }
    WebSessions(int maxSessions, int maxPerAccount, SecureRandom random, LongSupplier clock) {
        if (maxSessions < 1 || maxSessions > 100_000 || maxPerAccount < 1 || maxPerAccount > maxSessions)
            throw new IllegalArgumentException("Invalid capacity");
        this.maxSessions=maxSessions; this.maxPerAccount=maxPerAccount;
        this.random=Objects.requireNonNull(random); this.clock=Objects.requireNonNull(clock);
    }
    /** Caller must only invoke after all credential and factor checks succeed. */
    synchronized Issued issue(Principal principal, Duration ttl) {
        return issueInternal(principal,ttl,null);
    }
    /** Binding is stored inside the bounded session entry, never indexed by raw token. */
    synchronized Issued issueBound(Principal principal, Duration ttl, SessionBinding binding) {
        return issueInternal(principal,ttl,Objects.requireNonNull(binding,"binding"));
    }
    private Issued issueInternal(Principal principal, Duration ttl, SessionBinding binding) {
        ensureOpen(); Objects.requireNonNull(principal, "principal");
        if (ttl == null || ttl.isZero() || ttl.isNegative() || ttl.compareTo(MAX_TTL) > 0)
            throw new IllegalArgumentException("Invalid session duration");
        long duration = ttl.toNanos(), now = clock.getAsLong();
        purge(now);
        if (entries.size() >= maxSessions || entries.values().stream().filter(e -> e.principal().accountId().equals(principal.accountId())).count() >= maxPerAccount)
            throw new IllegalStateException("Session capacity reached");
        for (int attempts=0; attempts<4; attempts++) {
            String token=token(), csrf=token(); String key=hashToken(token);
            if (token.equals(csrf) || entries.containsKey(key)) continue;
            var hashes = new java.util.ArrayDeque<byte[]>(); hashes.add(digest(csrf));
            entries.put(key, new Entry(principal, now, duration, hashes, binding));
            return new Issued(token, csrf);
        }
        throw new IllegalStateException("Could not allocate unique session");
    }
    /**
     * Fail closed on invalid tokens or unavailable Core. A negative account verdict
     * permanently removes this session; an exception only denies this request.
     * UncheckedIOException is propagated so HTTP callers can return a retryable
     * error without treating an intact session as logged out.
     * Mutation requests must supply and validate CSRF separately, and the caller must
     * handle state-change races and revocation events that happen between requests.
     */
    Principal authenticate(String token, AccountVerifier verifier) {
        Objects.requireNonNull(verifier, "verifier");
        String key = hashToken(token); if (key == null) return null;
        Entry entry;
        synchronized (this) {
            if (closed) return null;
            entry=entries.get(key);
            if (entry == null) return null;
            if (expired(entry, clock.getAsLong())) { entries.remove(key); return null; }
        }
        try {
            if (!verifier.isValid(entry.principal()) || (entry.binding()!=null && !entry.binding().isValid(entry.principal()))) { invalidate(key,entry); return null; }
        } catch (java.io.UncheckedIOException unavailable) { throw unavailable; }
          catch (Exception e) { return null; }
        // A logout, expiry or account-wide revocation may have happened during verification.
        synchronized (this) {
            if (closed || entries.get(key) != entry || expired(entry, clock.getAsLong())) return null;
            return entry.principal();
        }
    }
    /**
     * Prepare only after transport/Origin checks, off both session and Core
     * monitors. A fresh one is required for each independent reservation.
     * Unsupported session bindings fail closed. No token is stored in the proof.
     */
    PreparedAuthorization prepareFenced(String token,String csrf) throws Exception {
        if (Thread.holdsLock(this)) throw new IllegalStateException("Session monitor must not be held");
        String key=hashToken(token); if (key==null) return null;
        Entry entry;
        synchronized (this) {
            if (closed || !verifyCsrf(token,csrf)) return null;
            entry=entries.get(key);
            if (entry==null || !(entry.binding() instanceof FencedSessionBinding)) return null;
        }
        var reservation=((FencedSessionBinding)entry.binding()).prepare(entry.principal());
        if (reservation==null) return null;
        return new PreparedAuthorization(this,key,entry,reservation,clock.getAsLong());
    }
    /**
     * Caller must hold the Core identity fence, then this session monitor. The
     * callback is in-memory only. False/expiry does not claim the session is
     * permanently revoked. Storage changes after preflight remain a race.
     */
    synchronized Principal reserveFenced(PreparedAuthorization prepared,String csrf) {
        if (prepared==null || prepared.owner!=this || prepared.consumed) return null;
        prepared.consumed=true;
        long age=clock.getAsLong()-prepared.created;
        Entry entry=prepared.entry;
        if (closed || age<0 || age>=Duration.ofMinutes(1).toNanos() || entries.get(prepared.key)!=entry
                || expired(entry,clock.getAsLong()) || hashToken(csrf)==null) return null;
        byte[] candidate=digest(csrf); boolean matched=false;
        for (byte[] hash:entry.csrfHashes()) matched |= MessageDigest.isEqual(hash,candidate);
        return matched && prepared.reservation.getAsBoolean() ? entry.principal() : null;
    }
    /** CSRF validation is not authentication; both checks and Origin are required. */
    synchronized boolean verifyCsrf(String sessionToken, String csrfToken) {
        if (closed || hashToken(csrfToken) == null) return false;
        String key=hashToken(sessionToken); if (key == null) return false;
        Entry entry=entries.get(key);
        if (entry == null || expired(entry, clock.getAsLong())) { entries.remove(key); return false; }
        byte[] candidate=digest(csrfToken);
        boolean matched=false;
        for (byte[] hash : entry.csrfHashes()) matched |= MessageDigest.isEqual(hash, candidate);
        return matched;
    }
    /**
     * Recover a fresh CSRF secret after page reload. The verifier runs without the
     * session lock. A negative account verdict permanently removes this session;
     * an exception only denies this request. UncheckedIOException is propagated
     * so HTTP callers can return a retryable error. Recheck expiry/revocation before returning.
     * This is NOT a write authorization: every forum operation must still use its full Core fence.
     * At most eight recent page tokens survive, so active tabs do not immediately
     * invalidate one another; the oldest must refresh again after eviction.
     */
    Refreshed refreshCsrf(String token, AccountVerifier verifier) {
        Objects.requireNonNull(verifier, "verifier");
        String key=hashToken(token); if (key==null) return null;
        Entry entry;
        synchronized (this) {
            if (closed) return null;
            entry=entries.get(key);
            if (entry==null || expired(entry,clock.getAsLong())) { entries.remove(key); return null; }
        }
        try {
            if (!verifier.isValid(entry.principal()) || (entry.binding()!=null && !entry.binding().isValid(entry.principal()))) { invalidate(key,entry); return null; }
        } catch (java.io.UncheckedIOException unavailable) { throw unavailable; }
          catch (Exception unavailable) { return null; }
        synchronized (this) {
            if (closed || entries.get(key)!=entry || expired(entry,clock.getAsLong())) return null;
            for (int i=0; i<4; i++) {
                String csrf=token(); byte[] hash=digest(csrf);
                if (csrf.equals(token)) continue;
                boolean exists=false;
                for (byte[] previous : entry.csrfHashes()) exists |= MessageDigest.isEqual(previous,hash);
                if (exists) continue;
                if (entry.csrfHashes().size()>=MAX_CSRF_TOKENS) entry.csrfHashes().removeFirst();
                entry.csrfHashes().addLast(hash);
                return new Refreshed(entry.principal(),csrf);
            }
            throw new IllegalStateException("Could not allocate CSRF secret");
        }
    }
    // A verifier runs outside the monitor; never remove a different entry if the
    // original token was revoked and a new entry was installed in the meantime.
    private synchronized void invalidate(String key,Entry entry) { if (entries.get(key)==entry) entries.remove(key); }
    /** Logout must serialize with a forum fence which also holds the session monitor. */
    synchronized boolean revokeWithCsrf(String sessionToken, String csrfToken) {
        if (!verifyCsrf(sessionToken,csrfToken)) return false;
        revoke(sessionToken); return true;
    }
    synchronized void revoke(String token) {
        String key=hashToken(token); if (key != null) entries.remove(key);
    }
    synchronized void revokeAccount(UUID accountId) {
        Objects.requireNonNull(accountId, "accountId");
        entries.values().removeIf(e -> e.principal().accountId().equals(accountId));
    }
    private void purge(long now) { entries.values().removeIf(entry -> expired(entry, now)); }
    private static boolean expired(Entry entry, long now) { return now - entry.createdAt() >= entry.ttlNanos(); }
    private String token() {
        byte[] bytes=new byte[TOKEN_BYTES]; random.nextBytes(bytes);
        return ENCODER.encodeToString(bytes);
    }
    private static String hashToken(String token) {
        // Reject alternative encodings to avoid duplicate representations.
        if (token == null || token.length() != 43) return null;
        try {
            byte[] decoded=DECODER.decode(token);
            if (decoded.length != TOKEN_BYTES || !ENCODER.encodeToString(decoded).equals(token)) return null;
            return ENCODER.encodeToString(digest(token));
        } catch (IllegalArgumentException e) { return null; }
    }
    private static byte[] digest(String input) {
        try { return MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.US_ASCII)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 unavailable", e); }
    }
    private void ensureOpen() { if (closed) throw new IllegalStateException("Sessions closed"); }
    @Override public synchronized void close() { entries.clear(); closed=true; }
}
