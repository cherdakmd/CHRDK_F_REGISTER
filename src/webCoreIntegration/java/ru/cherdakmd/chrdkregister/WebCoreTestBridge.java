package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;

/** TEST FIXTURE ONLY; deliberately does not expose a production Core API. */
public final class WebCoreTestBridge implements AutoCloseable {
    public record Identity(UUID id, String name, long revision, UUID epoch) { }
    private final RegistrationStore store;
    private final TotpReplayBootstrap guard;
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
    }
    public Identity login(String password) {
        var proof=store.createExperimentalWebProof("Alice",password,null,1_800_000_000_000L,0);
        var identity=store.consumeExperimentalWebProof(proof);
        return identity == null ? null : new Identity(identity.accountId(),identity.playerName(),identity.securityRevision(),identity.coreEpoch());
    }
    public boolean valid(Identity identity) {
        return identity != null && store.experimentalWebIdentityValid(identity.id(),identity.name(),identity.revision(),identity.epoch());
    }
    public void changePassword() { if (!store.changePassword("Alice","secret","changed")) throw new AssertionError(); }
    public void freeze(boolean value) { if (!store.setLoginFrozen("Alice",value,1_800_000_000_000L)) throw new AssertionError(); }
    @Override public void close() throws IOException { store.flushBlocking(); guard.close(); }
}
