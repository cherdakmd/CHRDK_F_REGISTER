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
    private static final int TOKEN_BYTES = 32;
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
    /** Secret material must never be logged or stored in URLs. */
    static final class Issued {
        private final String sessionToken, csrfToken;
        private Issued(String sessionToken, String csrfToken) { this.sessionToken=sessionToken; this.csrfToken=csrfToken; }
        String sessionToken() { return sessionToken; }
        String csrfToken() { return csrfToken; }
        @Override public String toString() { return "Issued[redacted]"; }
    }
    private record Entry(Principal principal, long createdAt, long ttlNanos, byte[] csrfHash) { }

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
            entries.put(key, new Entry(principal, now, duration, digest(csrf)));
            return new Issued(token, csrf);
        }
        throw new IllegalStateException("Could not allocate unique session");
    }
    /**
     * Fail closed on invalid tokens or unavailable Core. Mutation requests must supply
     * and validate CSRF separately, and the caller must handle state-change races.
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
        try { if (!verifier.isValid(entry.principal())) return null; }
        catch (Exception e) { return null; }
        // A logout, expiry or account-wide revocation may have happened during verification.
        synchronized (this) {
            if (closed || entries.get(key) != entry || expired(entry, clock.getAsLong())) return null;
            return entry.principal();
        }
    }
    /** CSRF validation is not authentication; both checks and Origin are required. */
    synchronized boolean verifyCsrf(String sessionToken, String csrfToken) {
        if (closed || hashToken(csrfToken) == null) return false;
        String key=hashToken(sessionToken); if (key == null) return false;
        Entry entry=entries.get(key);
        if (entry == null || expired(entry, clock.getAsLong())) { entries.remove(key); return false; }
        return MessageDigest.isEqual(entry.csrfHash(), digest(csrfToken));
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
