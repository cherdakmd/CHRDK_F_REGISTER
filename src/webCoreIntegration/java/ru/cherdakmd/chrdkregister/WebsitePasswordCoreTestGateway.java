package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.logging.Logger;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/**
 * Disposable integration fixture only: not packaged in either plugin, not a
 * production gateway, never attach to a public listener. It deliberately has no
 * game TOTP input or website 2FA. The journal is a test budget, not a complete
 * production throttle/CAPTCHA, and role/write operations are not implemented.
 */
public final class WebsitePasswordCoreTestGateway implements CoreWebGateway, AutoCloseable {
    private static final String GAME_SECRET="JBSWY3DPEHPK3PXP";
    private final RegistrationStore store;
    private final WebSecurityStateJournal checkpoint;
    private final TotpReplayBootstrap gameReplayGuard;
    private final ExperimentalWebAttemptJournal attempts;
    private final AtomicLong clock;
    private final Set<String> active=new HashSet<>();
    private volatile boolean closed;
    private volatile Runnable stagedHook=() -> { };

    public WebsitePasswordCoreTestGateway(Path root,UUID gameId,boolean reopen,long now) throws IOException {
        store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        clock=new AtomicLong(now);
        if (!reopen) {
            if (!store.registerPassword("Alice",gameId,"secret","",now)
                    || !store.enableTotp("Alice",GAME_SECRET,TotpService.getTimeStep(now)-1,now))
                throw new IOException("Synthetic account initialization failed");
            store.flushBlocking();
        }
        WebSecurityStateJournal cp=null; TotpReplayBootstrap replay=null; ExperimentalWebAttemptJournal journal=null;
        try {
            cp=reopen ? store.openWebSecurityState(root.resolve("checkpoint")) : store.provisionWebSecurityState(root.resolve("checkpoint"));
            replay=reopen ? TotpReplayBootstrap.openRequired(store,root.resolve("game-replay")) : TotpReplayBootstrap.provision(store,root.resolve("game-replay"));
            journal=reopen ? ExperimentalWebAttemptJournal.openExisting(root.resolve("attempts")) : ExperimentalWebAttemptJournal.createNew(root.resolve("attempts"));
        } catch (IOException | RuntimeException failure) {
            if (journal!=null) try { journal.close(); } catch (IOException e) { failure.addSuppressed(e); }
            if (replay!=null) try { replay.close(); } catch (IOException e) { failure.addSuppressed(e); }
            if (cp!=null) try { cp.close(); } catch (IOException e) { failure.addSuppressed(e); }
            throw failure;
        }
        checkpoint=cp; gameReplayGuard=replay; attempts=journal;
    }
    private final class TestEvidence implements Evidence {
        private final RegistrationStore.ExperimentalAppealIdentity identity;
        private TestEvidence(RegistrationStore.ExperimentalAppealIdentity identity) { this.identity=identity; }
        private WebsitePasswordCoreTestGateway owner() { return WebsitePasswordCoreTestGateway.this; }
        @Override public Principal principal() {
            return new Principal(identity.accountId(),identity.playerName(),identity.securityRevision(),identity.epoch());
        }
        @Override public String toString() { return "TestEvidence[redacted]"; }
    }
    @Override public <T> T login(String name,String password,String totp,InetAddress peer,Function<Evidence,T> issue) {
        if (closed || issue==null || peer==null || name==null || !name.matches("[A-Za-z0-9_]{1,16}")
                || (totp!=null && !totp.isEmpty())) return null;
        String key=name.toLowerCase(Locale.ROOT);
        synchronized (active) { if (active.size()>=2 || !active.add(key)) return null; }
        try {
            if (!attempts.reserve(name,peer,clock.get())) return null;
            if (store.experimentalAppealRefreshNeeded(name)) store.enableExperimentalAppealIds();
            var proof=store.createExperimentalWebsitePasswordProof(name,password);
            if (proof==null) return null;
            // Deterministic test hook runs outside the Core monitor, never production.
            stagedHook.run();
            synchronized (store) {
                if (closed) return null;
                attempts.ensureUsable();
                var identity=store.consumeExperimentalWebsitePasswordProof(proof);
                if (identity==null) return null;
                // Test-only callback; must be short and in-memory. No disk/network.
                return issue.apply(new TestEvidence(identity));
            }
        } catch (IOException | RuntimeException unavailable) { return null; }
        finally { synchronized (active) { active.remove(key); } }
    }
    @Override public boolean valid(Evidence evidence,Principal principal) {
        if (closed || !(evidence instanceof WebsitePasswordCoreTestGateway.TestEvidence test)
                || test.owner()!=this || !test.principal().equals(principal)) return false;
        try { attempts.ensureUsable(); return store.experimentalAppealIdentityValid(test.identity); }
        catch (IOException | RuntimeException unavailable) { return false; }
    }
    // These fixtures cannot be used to authorize posts, appeals or roles.
    @Override public RoleEvidence role(Principal p) { throw new UnsupportedOperationException("Test fixture has no roles"); }
    @Override public boolean roleValid(RoleEvidence e,Principal p) { throw new UnsupportedOperationException("Test fixture has no roles"); }
    @Override public ForumEvidence forumPermission(Principal p) { throw new UnsupportedOperationException("Test fixture has no forum"); }
    @Override public boolean forumPermissionValid(ForumEvidence e,Principal p) { throw new UnsupportedOperationException("Test fixture has no forum"); }
    @Override public <T> T underCoreFence(Callable<T> action) { throw new UnsupportedOperationException("No production fence"); }
    @Override public <T> T underRoleFence(Callable<T> action) { throw new UnsupportedOperationException("No production fence"); }
    public void onStagedForTest(Runnable hook) { stagedHook=java.util.Objects.requireNonNull(hook); }
    public void changePassword() { if (!store.changePassword("Alice","secret","changed")) throw new AssertionError(); }
    public boolean consumeSyntheticGameCode(long now) { return store.verifyTotp("Alice",TotpService.generateCode(GAME_SECRET,now),now,0); }
    public boolean gameTotpEnabled() { return store.isTotpEnabled("Alice"); }
    public int gameSessionCount() { return store.sessionCount("Alice"); }
    public boolean gamePasswordValid(String password) { return store.verifyPassword("Alice",password); }
    public boolean gameAttemptsAbsent(String peer) {
        return store.getAttempt("Alice",RegistrationStore.AttemptKind.ACCOUNT).isEmpty()
                && store.getAttempt(peer,RegistrationStore.AttemptKind.IP).isEmpty();
    }
    public void advanceClock(long millis) { if (millis<0) throw new IllegalArgumentException(); clock.addAndGet(millis); }
    public void disableAttemptJournalForTest() throws IOException { attempts.close(); }
    @Override public void close() throws IOException {
        synchronized (store) { closed=true; store.flushBlocking(); }
        IOException failure=null;
        try { attempts.close(); } catch (IOException e) { failure=e; }
        try { gameReplayGuard.close(); } catch (IOException e) { if (failure==null) failure=e; else failure.addSuppressed(e); }
        try { checkpoint.close(); } catch (IOException e) { if (failure==null) failure=e; else failure.addSuppressed(e); }
        if (failure!=null) throw failure;
    }
}
