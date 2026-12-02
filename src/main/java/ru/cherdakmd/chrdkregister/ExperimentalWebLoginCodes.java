package ru.cherdakmd.chrdkregister;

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
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/**
 * Isolated one-use game-to-web credential experiment; NOT registered as a command
 * or HTTP endpoint. Issuance requires a separately authenticated game account and
 * completion must be fenced with Core identity revocation and session issuance.
 * This class alone is NOT a login, rate limiter or a production authorization gate.
 * No codes are persisted; restarting Core revokes all pending codes.
 */
final class ExperimentalWebLoginCodes implements AutoCloseable {
    private static final int BYTES=24;
    private static final Base64.Encoder ENCODER=Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER=Base64.getUrlDecoder();
    private static final Duration MAX_TTL=Duration.ofMinutes(5);
    private final SecureRandom random;
    private final LongSupplier clock;
    private final long ttl;
    private final int capacity;
    private final Map<String,Entry> entries=new HashMap<>();
    private final Map<UUID,String> accounts=new HashMap<>();
    private boolean closed;

    private record Entry(CoreWebGateway.Principal principal,long issuedAt) { }
    static final class Issued {
        private final String secret;
        private Issued(String secret) { this.secret=secret; }
        String secret() { return secret; }
        @Override public String toString() { return "WebLoginCode[redacted]"; }
    }
    ExperimentalWebLoginCodes(int capacity,Duration ttl) { this(capacity,ttl,new SecureRandom(),System::nanoTime); }
    ExperimentalWebLoginCodes(int capacity,Duration ttl,SecureRandom random,LongSupplier clock) {
        if (capacity<1 || capacity>10_000 || ttl==null || ttl.isZero() || ttl.isNegative() || ttl.compareTo(MAX_TTL)>0)
            throw new IllegalArgumentException("Invalid code limits");
        this.capacity=capacity; this.ttl=ttl.toNanos(); this.random=Objects.requireNonNull(random); this.clock=Objects.requireNonNull(clock);
    }
    /** Only trusted game logic may call, after verifying the actual logged-in player's identity. */
    synchronized Issued issue(CoreWebGateway.Principal principal) {
        if (closed) throw new IllegalStateException("Codes closed");
        Objects.requireNonNull(principal); Objects.requireNonNull(principal.accountId()); Objects.requireNonNull(principal.epoch());
        if (principal.playerName()==null || !principal.playerName().matches("[A-Za-z0-9_]{1,16}") || principal.revision()<0)
            throw new IllegalArgumentException("Invalid principal");
        long now=clock.getAsLong(); purge(now);
        String old=accounts.get(principal.accountId());
        if (old==null && entries.size()>=capacity) throw new IllegalStateException("Code capacity reached");
        for (int attempt=0;attempt<4;attempt++) {
            byte[] bytes=new byte[BYTES]; random.nextBytes(bytes);
            String secret=ENCODER.encodeToString(bytes), hash=hash(bytes);
            java.util.Arrays.fill(bytes,(byte)0);
            if (entries.containsKey(hash)) continue;
            if (old!=null) entries.remove(old);
            entries.put(hash,new Entry(principal,now)); accounts.put(principal.accountId(),hash);
            return new Issued(secret);
        }
        throw new IllegalStateException("Could not allocate unique code");
    }
    /**
     * Atomically removes the code, even if later session creation fails. The caller
     * must still check Core revocation and issue the session in a single safe fence.
     * Callers must apply independent per-peer and aggregate throttling before this.
     */
    synchronized CoreWebGateway.Principal consume(String secret) {
        if (closed || secret==null || !secret.matches("[A-Za-z0-9_-]{32}")) return null;
        byte[] decoded;
        try { decoded=DECODER.decode(secret); } catch (IllegalArgumentException invalid) { return null; }
        if (decoded.length!=BYTES || !ENCODER.encodeToString(decoded).equals(secret)) return null;
        String key=hash(decoded); java.util.Arrays.fill(decoded,(byte)0);
        purge(clock.getAsLong());
        Entry entry=entries.remove(key);
        if (entry==null) return null;
        accounts.remove(entry.principal().accountId(),key);
        return entry.principal();
    }
    synchronized void revoke(UUID accountId) {
        if (accountId==null) return;
        String key=accounts.remove(accountId); if (key!=null) entries.remove(key);
    }
    private void purge(long now) {
        var iterator=entries.entrySet().iterator();
        while (iterator.hasNext()) {
            var item=iterator.next(); long elapsed=now-item.getValue().issuedAt();
            // nanoTime wraparound is handled by signed subtraction over these short lifetimes.
            if (elapsed<0 || elapsed>=ttl) {
                accounts.remove(item.getValue().principal().accountId(),item.getKey()); iterator.remove();
            }
        }
    }
    private static String hash(byte[] input) {
        try { return ENCODER.encodeToString(MessageDigest.getInstance("SHA-256").digest(input)); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    @Override public synchronized void close() { closed=true; entries.clear(); accounts.clear(); }
}
