package ru.cherdakmd.chrdkregister;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.entity.Player;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;
import static org.mockito.Mockito.*;

/**
 * Disposable test fixture only. Uses real Core data and production-source website
 * components with an experimental split identity check and mocked game player.
 * No real command, HTTP listener, production throttle or authorization fence.
 */
public final class AsyncWebsiteSessionTestGateway implements CoreWebGateway,AutoCloseable {
    private final RegistrationStore store;
    private final WebSecurityStateJournal checkpoint;
    private final TotpReplayBootstrap replay;
    private final WebsiteCredentialJournal journal;
    private final WebsiteBindingCoordinator binding;
    private final WebsiteCredentialAccess access;
    private final UUID gameId;
    private volatile boolean closed;
    private final class Proof implements Evidence {
        final WebsiteCredentialAccess.Evidence value;
        Proof(WebsiteCredentialAccess.Evidence value) { this.value=value; }
        @Override public Principal principal() { return value.principal(); }
    }
    public AsyncWebsiteSessionTestGateway(Path root,UUID gameId,boolean reopen) throws Exception {
        this.gameId=gameId; store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        if (!reopen) {
            if (!store.registerPassword("Alice",gameId,"synthetic-game-password","",1_800_000_000_000L)) throw new AssertionError();
            store.flushBlocking();
        }
        checkpoint=reopen ? store.openWebSecurityState(root.resolve("checkpoint")) : store.provisionWebSecurityState(root.resolve("checkpoint"));
        replay=reopen ? TotpReplayBootstrap.openRequired(store,root.resolve("replay")) : TotpReplayBootstrap.provision(store,root.resolve("replay"));
        journal=reopen ? WebsiteCredentialJournal.openExisting(root.resolve("website")) : WebsiteCredentialJournal.createNew(root.resolve("website"));
        var bindingFence=new WebsiteBindingCoordinator.IdentityFence() {
            public boolean current(Principal p) { return Thread.holdsLock(store) && !closed; }
            public BooleanSupplier prepare(Principal p) { return preflight(p); }
        };
        var accessFence=new WebsiteCredentialAccess.IdentityFence() {
            public Principal resolve(UUID id) { return principal(store.experimentalAppealIdentityForBoundId(id)); }
            public BooleanSupplier prepare(Principal p) { return preflight(p); }
            public boolean current(Principal p) { return Thread.holdsLock(store) && !closed; }
        };
        binding=new WebsiteBindingCoordinator(store,bindingFence,journal);
        access=new WebsiteCredentialAccess(store,binding,journal,accessFence);
    }
    private static Principal principal(RegistrationStore.ExperimentalAppealIdentity i) {
        return i==null ? null : new Principal(i.accountId(),i.playerName(),i.securityRevision(),i.epoch());
    }
    private BooleanSupplier preflight(Principal p) {
        if (p==null || closed || Thread.holdsLock(store)) return null;
        var identity=new RegistrationStore.ExperimentalAppealIdentity(p.accountId(),p.playerName(),p.revision(),p.epoch());
        var proof=store.prepareExperimentalFastIdentity(identity,() -> { if (Thread.holdsLock(store)) throw new AssertionError(); });
        return proof==null ? null : () -> !closed && store.consumeExperimentalFastIdentity(proof);
    }
    /** Simulates fully authenticated game connection, not a registered command. */
    public String simulateGameCode() {
        var player=mock(Player.class); when(player.getName()).thenReturn("Alice");
        when(player.getUniqueId()).thenReturn(gameId); when(player.isOnline()).thenReturn(true);
        var manager=mock(AccessManager.class); when(manager.getStage(player)).thenReturn(AccessManager.PlayerStage.AUTHENTICATED);
        var game=new ExperimentalGameBindings(store,new ExperimentalProfileBindings()); game.join(player);
        synchronized (store) {
            if (!store.verifyPassword("Alice","synthetic-game-password")) return null;
            game.passwordVerified(player);
        }
        game.completed(player);
        var p=new ExperimentalGameWebsiteBinding(store,manager,game).principalFor(player);
        return p==null ? null : binding.issue(p);
    }
    public boolean bind(String name,String code,String password) throws Exception {
        return binding.bind(code,name,password).toCompletableFuture().get(10,TimeUnit.SECONDS);
    }
    public void resetGameAccount() { if (!store.resetPassword("Alice")) throw new AssertionError(); }
    @Override public <T> T login(String name,String password,String totp,InetAddress peer,Function<Evidence,T> issue) {
        if (peer==null || issue==null || (totp!=null && !totp.isEmpty())) return null;
        var proof=access.authenticate(name,password);
        return access.complete(proof,verified -> issue.apply(new Proof(verified)));
    }
    @Override public boolean valid(Evidence evidence,Principal principal) {
        return evidence instanceof AsyncWebsiteSessionTestGateway.Proof proof && proof.principal().equals(principal) && access.valid(proof.value);
    }
    @Override public RoleEvidence role(Principal p) { throw new UnsupportedOperationException(); }
    @Override public boolean roleValid(RoleEvidence e,Principal p) { throw new UnsupportedOperationException(); }
    @Override public ForumEvidence forumPermission(Principal p) { throw new UnsupportedOperationException(); }
    @Override public boolean forumPermissionValid(ForumEvidence e,Principal p) { throw new UnsupportedOperationException(); }
    @Override public <T> T underCoreFence(Callable<T> action) { throw new UnsupportedOperationException("Not a forum gateway"); }
    @Override public <T> T underRoleFence(Callable<T> action) { throw new UnsupportedOperationException("Not a forum gateway"); }
    @Override public void close() throws Exception {
        synchronized(store) { closed=true; }
        access.shutdownAndAwait(10,TimeUnit.SECONDS); binding.shutdownAndAwait(10,TimeUnit.SECONDS);
        journal.close(); store.flushBlocking(); replay.close(); checkpoint.close();
    }
}
