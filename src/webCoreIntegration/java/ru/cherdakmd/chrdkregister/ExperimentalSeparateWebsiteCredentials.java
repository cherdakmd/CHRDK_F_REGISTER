package ru.cherdakmd.chrdkregister;

import java.time.Duration;
import java.io.IOException;
import java.util.function.Function;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.Predicate;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/**
 * Isolated prototype of one-time game-to-site binding and a SEPARATE password.
 * Not installed in either plugin, not an HTTP endpoint, not production storage.
 * Its caller-supplied monitor is a test fence, not a production identity fence;
 * disk force under that monitor can stall a real server.
 * No game password or game TOTP is read or changed. Persistence is test-only.
 */
final class ExperimentalSeparateWebsiteCredentials implements AutoCloseable {
    private final ExperimentalWebLoginCodes codes=new ExperimentalWebLoginCodes(1000,Duration.ofMinutes(5));
    // Lock ordering in this test fixture is identityMonitor -> credentials -> journal.
    private final Object identityMonitor;
    private final Runnable beforeBindHash;
    private final Predicate<CoreWebGateway.Principal> current;
    private final ExperimentalWebsiteCredentialJournal journal;
    private final Map<UUID,Long> generations=new HashMap<>();
    private final Map<String,Credential> byName=new HashMap<>();
    private final Semaphore hashing=new Semaphore(2);
    private final String dummyHash=WebsitePasswordHasher.hash("unused synthetic website password");
    private boolean closed,broken;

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
    /** All identity mutations in the test fixture must use this same monitor. */
    ExperimentalSeparateWebsiteCredentials(Object identityMonitor,Predicate<CoreWebGateway.Principal> current) {
        this(identityMonitor,current,() -> { });
    }
    /** Test hook executes without either monitor, after the code has been consumed. */
    ExperimentalSeparateWebsiteCredentials(Object identityMonitor,Predicate<CoreWebGateway.Principal> current,Runnable beforeBindHash) {
        this.identityMonitor=Objects.requireNonNull(identityMonitor);
        this.current=Objects.requireNonNull(current); this.journal=null;
        this.beforeBindHash=Objects.requireNonNull(beforeBindHash);
    }
    /** Synthetic fence only. Caller owns journal; do not use on a real server. */
    ExperimentalSeparateWebsiteCredentials(Object identityMonitor,Predicate<CoreWebGateway.Principal> current,
            ExperimentalWebsiteCredentialJournal journal,Function<UUID,CoreWebGateway.Principal> resolve) throws IOException {
        this.identityMonitor=Objects.requireNonNull(identityMonitor); this.current=Objects.requireNonNull(current);
        this.journal=Objects.requireNonNull(journal); this.beforeBindHash=() -> { }; Objects.requireNonNull(resolve);
        synchronized (identityMonitor) {
            for (var entry:journal.snapshot().values()) {
                var principal=resolve.apply(entry.accountId());
                if (principal==null || !entry.accountId().equals(principal.accountId()) || principal.playerName()==null
                        || !entry.name().equals(key(principal.playerName())) || !current.test(principal))
                    throw new IOException("Stored site credential identity unavailable");
                byName.put(entry.name(),new Credential(principal,entry.hash()));
            }
        }
    }
    private boolean healthy() {
        if (closed || broken) return false;
        if (journal==null) return true;
        try { journal.snapshot(); return true; }
        catch (IOException | RuntimeException unavailable) { broken=true; return false; }
    }
    /** Only a verified, logged-in game player may invoke issuance through trusted Core code. */
    String issueForAuthenticatedGamePlayer(CoreWebGateway.Principal player) {
        synchronized (identityMonitor) { synchronized (this) {
            if (!healthy() || player==null || !current.test(player)) return null;
            var issued=codes.issue(player);
            generations.merge(player.accountId(),1L,Math::addExact);
            return issued.secret();
        } }
    }
    /** Cancel pending code when its private delivery fails; does not change the website password. */
    synchronized void revokePending(UUID accountId) {
        if (accountId==null || closed) return;
        codes.revoke(accountId);
        generations.merge(accountId,1L,Math::addExact);
    }
    /** Consume exactly once, then choose a new site-only password. Never call on the game thread. */
    boolean bind(String code,String password) { return bind(code,null,password); }
    /** When supplied by the web form, the claimed nickname must match the code's owner. */
    boolean bind(String code,String expectedName,String password) {
        if ((expectedName!=null && !expectedName.matches("[A-Za-z0-9_]{1,16}"))
                || !validPassword(password) || !hashing.tryAcquire()) return false;
        try {
            CoreWebGateway.Principal principal; long generation;
            synchronized (identityMonitor) { synchronized (this) {
                if (!healthy()) return false;
                principal=codes.consume(code);
                if (principal==null || (expectedName!=null && !key(expectedName).equals(key(principal.playerName())))
                        || !current.test(principal)) return false;
                generation=generations.getOrDefault(principal.accountId(),0L);
            } }
            beforeBindHash.run();
            String hash=WebsitePasswordHasher.hash(password);
            synchronized (identityMonitor) { synchronized (this) {
                if (!healthy() || generation!=generations.getOrDefault(principal.accountId(),0L) || !current.test(principal)) return false;
                String name=key(principal.playerName());
                Credential existing=byName.get(name);
                // Never let a different game account silently take over an existing name.
                if (existing!=null && !existing.principal().accountId().equals(principal.accountId())) return false;
                try { if (journal!=null) journal.put(principal.accountId(),principal.playerName(),hash); }
                catch (IOException | RuntimeException unavailable) { broken=true; return false; }
                byName.entrySet().removeIf(entry -> entry.getValue().principal().accountId().equals(principal.accountId()));
                byName.put(name,new Credential(principal,hash));
                return true;
            } }
        } finally { hashing.release(); }
    }
    /** Applies no rate limits; those must be applied independently before calling. */
    Evidence authenticate(String name,String password) {
        if (name==null || !name.matches("[A-Za-z0-9_]{1,16}") || !validPassword(password) || !hashing.tryAcquire()) return null;
        try {
            Credential candidate;
            synchronized (this) { if (!healthy()) return null; candidate=byName.get(key(name)); }
            boolean verified=WebsitePasswordHasher.verify(password,candidate==null ? dummyHash : candidate.hash());
            synchronized (identityMonitor) { synchronized (this) {
                if (!verified || !healthy() || candidate==null || byName.get(key(name))!=candidate || !current.test(candidate.principal())) return null;
                return new Evidence(this,candidate);
            } }
        } finally { hashing.release(); }
    }
    boolean valid(Evidence evidence) {
        synchronized (identityMonitor) { synchronized (this) { return validInsideFence(evidence); } }
    }
    private boolean validInsideFence(Evidence evidence) {
        return healthy() && evidence!=null && evidence.owner==this
                && byName.get(key(evidence.credential.principal().playerName()))==evidence.credential
                && current.test(evidence.credential.principal());
    }
    /** Short, in-memory issuer only. Serializes issuance with synthetic identity and password changes. */
    <T> T complete(Evidence evidence,Function<Evidence,T> issue) {
        Objects.requireNonNull(issue);
        synchronized (identityMonitor) { synchronized (this) {
            return validInsideFence(evidence) ? issue.apply(evidence) : null;
        } }
    }
    private static String key(String name) { return name.toLowerCase(Locale.ROOT); }
    private static boolean validPassword(String password) { return WebsitePasswordHasher.validPassword(password); }
    @Override public synchronized void close() { closed=true; codes.close(); byName.clear(); generations.clear(); }
}
