package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;

/** TEST FIXTURE ONLY; deliberately does not expose a production Core API. */
public final class WebCoreTestBridge implements AutoCloseable {
    public record Identity(UUID id, String name, long revision, UUID epoch) { }
    public static final class Proof {
        private final RegistrationStore.WebCredentialProof value;
        private Proof(RegistrationStore.WebCredentialProof value) { this.value=value; }
        @Override public String toString() { return "Proof[redacted]"; }
    }
    private final RegistrationStore store;
    private final TotpReplayBootstrap guard;
    private final ExperimentalProfileBindings bindings;
    public WebCoreTestBridge(Path root, UUID id) throws IOException {
        store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        boolean reopening = java.nio.file.Files.exists(root.resolve("journal/totp-replay.ready"));
        if (reopening) {
            if (!store.isRegistered("Alice")) throw new IOException("Persisted registration missing");
        } else if (!store.registerPassword("Alice",id,"secret","",1_800_000_000_000L)) {
            throw new IOException("Registration failed");
        }
        guard=reopening ? TotpReplayBootstrap.openRequired(store,root.resolve("journal"))
                : TotpReplayBootstrap.provision(store,root.resolve("journal"));
        // Synthetic binding for tests only; no real game login was performed here.
        bindings = new ExperimentalProfileBindings();
        confirmBinding(id);
        store.installExperimentalProfileBindings(bindings);
    }
    public Identity login(String password) {
        var proof=store.createExperimentalWebProof("Alice",password,null,1_800_000_000_000L,0);
        var identity=store.consumeExperimentalWebProof(proof);
        return identity == null ? null : new Identity(identity.accountId(),identity.playerName(),identity.securityRevision(),identity.coreEpoch());
    }
    public Proof prepare(String password) {
        var proof=store.createExperimentalWebProof("Alice",password,null,1_800_000_000_000L,0);
        return proof == null ? null : new Proof(proof);
    }
    /**
     * TEST ONLY: consume and issue under the Core monitor, in the fixed order
     * Core -> sessions. The callback must be a short, trusted in-memory action;
     * never perform network, disk, arbitrary plugin calls or await other threads.
     * A throwing callback consumes the proof; it must not publish a partial result.
     * This does not check VK, bans, throttle or permissions.
     */
    public <T> T complete(Proof proof, java.util.function.Function<Identity,T> issue) {
        java.util.Objects.requireNonNull(issue);
        synchronized (store) {
            var identity=store.consumeExperimentalWebProof(proof == null ? null : proof.value);
            if (identity == null) return null;
            return issue.apply(new Identity(identity.accountId(),identity.playerName(),identity.securityRevision(),identity.coreEpoch()));
        }
    }
    public boolean valid(Identity identity) {
        return identity != null && store.experimentalWebIdentityValid(identity.id(),identity.name(),identity.revision(),identity.epoch());
    }
    public void invalidateBinding() { bindings.invalidate("Alice"); }
    public void confirmBinding(UUID id) {
        // Test-only synthetic confirmation; it does not establish an actual game login.
        synchronized (store) {
            var credential=store.experimentalGameCredential("Alice",id);
            if (credential == null || !bindings.confirm(bindings.begin("Alice", id).orElseThrow(),credential)) throw new AssertionError();
        }
    }
    public void observeUnauthenticated(UUID id) { store.recordPlayerSeen(id, "Alice"); }
    public void changePassword() { if (!store.changePassword("Alice","secret","changed")) throw new AssertionError(); }
    public void freeze(boolean value) { if (!store.setLoginFrozen("Alice",value,1_800_000_000_000L)) throw new AssertionError(); }
    @Override public void close() throws IOException { store.flushBlocking(); guard.close(); }
}
