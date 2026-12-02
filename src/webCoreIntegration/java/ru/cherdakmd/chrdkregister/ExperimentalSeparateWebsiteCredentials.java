package ru.cherdakmd.chrdkregister;

import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.Predicate;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/**
 * In-memory prototype of one-time game-to-site binding and a SEPARATE password.
 * Not installed in either plugin, not an HTTP endpoint, not production storage.
 * In particular, {@code current} is not a production atomic Core identity fence.
 * No game password or game TOTP is read or changed. All data vanishes on close.
 */
final class ExperimentalSeparateWebsiteCredentials implements AutoCloseable {
    private final ExperimentalWebLoginCodes codes=new ExperimentalWebLoginCodes(1000,Duration.ofMinutes(5));
    private final Predicate<CoreWebGateway.Principal> current;
    private final Map<UUID,Long> generations=new HashMap<>();
    private final Map<String,Credential> byName=new HashMap<>();
    private final Semaphore hashing=new Semaphore(2);
    private final String dummyHash=PasswordHasher.hash("unused synthetic website password");
    private boolean closed;

    private record Credential(CoreWebGateway.Principal principal,String hash) {
        @Override public String toString() { return "WebsiteCredential[redacted]"; }
    }
    static final class Evidence {
        private final ExperimentalSeparateWebsiteCredentials owner;
        private final Credential credential;
        private Evidence(ExperimentalSeparateWebsiteCredentials owner,Credential credential) {
            this.owner=owner; this.credential=credential;
        }
        CoreWebGateway.Principal principal() { return credential.principal(); }
        @Override public String toString() { return "WebsiteEvidence[redacted]"; }
    }
    ExperimentalSeparateWebsiteCredentials(Predicate<CoreWebGateway.Principal> current) {
        this.current=Objects.requireNonNull(current);
    }
    /** Only a verified, logged-in game player may invoke issuance through trusted Core code. */
    synchronized String issueForAuthenticatedGamePlayer(CoreWebGateway.Principal player) {
        if (closed || player==null || !current.test(player)) return null;
        var issued=codes.issue(player); // validates principal and caps outstanding codes
        generations.merge(player.accountId(),1L,Math::addExact);
        return issued.secret();
    }
    /** Consume exactly once, then choose a new site-only password. Never call on the game thread. */
    boolean bind(String code,String password) {
        if (!validPassword(password) || !hashing.tryAcquire()) return false;
        try {
            CoreWebGateway.Principal principal; long generation;
            synchronized (this) {
                if (closed) return false;
                principal=codes.consume(code);
                if (principal==null || !current.test(principal)) return false;
                generation=generations.getOrDefault(principal.accountId(),0L);
            }
            String hash=PasswordHasher.hash(password);
            synchronized (this) {
                if (closed || generation!=generations.getOrDefault(principal.accountId(),0L) || !current.test(principal)) return false;
                String name=key(principal.playerName());
                Credential existing=byName.get(name);
                // Never let a different game account silently take over an existing name.
                if (existing!=null && !existing.principal().accountId().equals(principal.accountId())) return false;
                byName.entrySet().removeIf(entry -> entry.getValue().principal().accountId().equals(principal.accountId()));
                byName.put(name,new Credential(principal,hash));
                return true;
            }
        } finally { hashing.release(); }
    }
    /** Applies no rate limits; those must be applied independently before calling. */
    Evidence authenticate(String name,String password) {
        if (name==null || !name.matches("[A-Za-z0-9_]{1,16}") || !validPassword(password) || !hashing.tryAcquire()) return null;
        try {
            Credential candidate;
            synchronized (this) { if (closed) return null; candidate=byName.get(key(name)); }
            boolean verified=PasswordHasher.verify(password,candidate==null ? dummyHash : candidate.hash());
            synchronized (this) {
                if (!verified || closed || candidate==null || byName.get(key(name))!=candidate || !current.test(candidate.principal())) return null;
                return new Evidence(this,candidate);
            }
        } finally { hashing.release(); }
    }
    synchronized boolean valid(Evidence evidence) {
        return !closed && evidence!=null && evidence.owner==this
                && byName.get(key(evidence.credential.principal().playerName()))==evidence.credential
                && current.test(evidence.credential.principal());
    }
    private static String key(String name) { return name.toLowerCase(Locale.ROOT); }
    private static boolean validPassword(String password) { return password!=null && password.length()>=12 && password.length()<=128; }
    @Override public synchronized void close() { closed=true; codes.close(); byName.clear(); generations.clear(); }
}
