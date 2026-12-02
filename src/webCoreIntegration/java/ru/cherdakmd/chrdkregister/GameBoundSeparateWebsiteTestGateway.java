package ru.cherdakmd.chrdkregister;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.entity.Player;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;
import static org.mockito.Mockito.*;

/** Test-only: disposable real RegistrationStore, mock game player, test journal and synthetic forum permissions. */
public final class GameBoundSeparateWebsiteTestGateway implements CoreWebGateway,AutoCloseable {
    private final RegistrationStore store;
    private final WebSecurityStateJournal checkpoint;
    private final TotpReplayBootstrap replay;
    private final ExperimentalWebsiteCredentialJournal journal;
    private final ExperimentalSeparateWebsiteCredentials site;
    private final UUID gameId;
    private boolean closed,forumBanned;
    private final class Proof implements Evidence {
        final ExperimentalSeparateWebsiteCredentials.Evidence value;
        Proof(ExperimentalSeparateWebsiteCredentials.Evidence value) { this.value=value; }
        @Override public Principal principal() { return value.principal(); }
    }
    private final class Permit implements ForumEvidence {
        final Principal principal;
        Permit(Principal principal) { this.principal=principal; }
    }
    public GameBoundSeparateWebsiteTestGateway(Path root,UUID gameId,boolean reopen) throws Exception {
        this.gameId=gameId;
        store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        if (!reopen) {
            if (!store.registerPassword("Alice",gameId,"synthetic-game-password","",1_800_000_000_000L)) throw new AssertionError();
            store.flushBlocking();
        }
        checkpoint=reopen ? store.openWebSecurityState(root.resolve("checkpoint")) : store.provisionWebSecurityState(root.resolve("checkpoint"));
        replay=reopen ? TotpReplayBootstrap.openRequired(store,root.resolve("replay")) : TotpReplayBootstrap.provision(store,root.resolve("replay"));
        journal=reopen ? ExperimentalWebsiteCredentialJournal.openExisting(root.resolve("website")) : ExperimentalWebsiteCredentialJournal.createNew(root.resolve("website"));
        site=new ExperimentalSeparateWebsiteCredentials(store,this::current,journal,id -> principal(store.experimentalAppealIdentityForBoundId(id)));
    }
    private static Principal principal(RegistrationStore.ExperimentalAppealIdentity i) {
        return i==null ? null : new Principal(i.accountId(),i.playerName(),i.securityRevision(),i.epoch());
    }
    private boolean current(Principal p) {
        return !closed && p!=null && store.experimentalAppealIdentityValid(new RegistrationStore.ExperimentalAppealIdentity(
                p.accountId(),p.playerName(),p.revision(),p.epoch()));
    }
    /** Simulates only game handler completion; never registers a real command. */
    public String simulateGameCode() { return simulateGameCode("synthetic-game-password"); }
    public String simulateGameCode(String gamePassword) {
        var player=mock(Player.class); when(player.getName()).thenReturn("Alice");
        when(player.getUniqueId()).thenReturn(gameId); when(player.isOnline()).thenReturn(true);
        var access=mock(AccessManager.class); when(access.getStage(player)).thenReturn(AccessManager.PlayerStage.AUTHENTICATED);
        var game=new ExperimentalGameBindings(store,new ExperimentalProfileBindings());
        var bridge=new ExperimentalGameWebsiteBinding(store,access,game); game.join(player);
        synchronized (store) {
            if (!store.verifyPassword("Alice",gamePassword)) return null;
            game.passwordVerified(player);
        }
        game.completed(player); var p=bridge.principalFor(player);
        return p==null ? null : site.issueForAuthenticatedGamePlayer(p);
    }
    public boolean simulateGameBinding(String sitePassword) { return site.bind(simulateGameCode(),"Alice",sitePassword); }
    public boolean bindFromSite(String name,String code,String password) { return site.bind(code,name,password); }
    /** Disposable fixtures only; callers must close Core and site first. */
    public static void revokeAllForSyntheticRecovery(Path root) throws java.io.IOException {
        ExperimentalWebsiteCredentialJournal.revokeAllForRecoveryTest(root.resolve("website"),phase -> { });
    }
    /** Exercise the actual Core startup marker check, on disposable paths only. */
    public static void requireSyntheticCoreGuardClear(Path root) throws java.io.IOException {
        MigrationStartGuard.requireClear(root.resolve("plugins/CHRDK_Core"));
    }
    public void simulateGamePasswordChange() {
        if (!store.changePassword("Alice","synthetic-game-password","synthetic-changed-game-password")) throw new AssertionError();
    }
    public boolean syntheticOriginalGamePasswordValid() { return store.verifyPassword("Alice","synthetic-game-password"); }
    public void freezeSyntheticGameAccount() {
        if (!store.setLoginFrozen("Alice",true,1_800_000_000_000L)) throw new AssertionError();
        store.clearSessions("Alice");
    }
    public boolean syntheticGameAccountFrozen() { return store.isLoginFrozen("Alice"); }
    /** Simulated trusted offline operator: NOT an identity verification process. No TOTP in this fixture. */
    public void simulateVerifiedOfflineGameRekey() {
        if (!store.isLoginFrozen("Alice") || store.isTotpEnabled("Alice")
                || !store.changePassword("Alice","synthetic-game-password","synthetic-recovered-game-password")) throw new AssertionError();
        store.clearSessions("Alice");
        if (!store.setLoginFrozen("Alice",false,1_800_000_000_000L)) throw new AssertionError();
    }
    public void resetGameAccount() { if (!store.resetPassword("Alice")) throw new AssertionError(); }
    public void setForumBanned(boolean banned) { synchronized (store) { forumBanned=banned; } }
    @Override public <T> T login(String name,String password,String totp,InetAddress peer,Function<Evidence,T> issue) {
        if (peer==null || issue==null || (totp!=null && !totp.isEmpty())) return null;
        var proof=site.authenticate(name,password); return site.complete(proof,verified -> issue.apply(new Proof(verified)));
    }
    @Override public boolean valid(Evidence evidence,Principal p) {
        return evidence instanceof GameBoundSeparateWebsiteTestGateway.Proof proof && proof.principal().equals(p) && site.valid(proof.value);
    }
    @Override public ForumEvidence forumPermission(Principal p) {
        return Thread.holdsLock(store) && !forumBanned && current(p) ? new Permit(p) : null;
    }
    @Override public boolean forumPermissionValid(ForumEvidence evidence,Principal p) {
        return Thread.holdsLock(store) && !forumBanned && evidence instanceof GameBoundSeparateWebsiteTestGateway.Permit permit
                && permit.principal.equals(p) && current(p);
    }
    @Override public RoleEvidence role(Principal p) { throw new UnsupportedOperationException(); }
    @Override public boolean roleValid(RoleEvidence e,Principal p) { throw new UnsupportedOperationException(); }
    @Override public synchronized <T> T underCoreFence(Callable<T> action) throws Exception { synchronized(store) { return closed ? null : action.call(); } }
    @Override public synchronized <T> T underRoleFence(Callable<T> action) throws Exception { synchronized(store) { return closed ? null : action.call(); } }
    @Override public void close() throws Exception {
        synchronized(store) { closed=true; store.flushBlocking(); }
        site.close(); journal.close(); replay.close(); checkpoint.close();
    }
}
