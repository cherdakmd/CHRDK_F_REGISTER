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
    private final Path coreFolder;
    public WebCoreTestBridge(Path root, UUID id) throws IOException {
        coreFolder=root.resolve("core");
        store=new RegistrationStore(coreFolder,Logger.getAnonymousLogger());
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
    /** Test-only Core password and optional TOTP for the HTTPS login adapter. */
    public Proof prepareLogin(String name, String password, String totp) {
        var proof=store.createExperimentalWebProof(name,password,totp,System.currentTimeMillis(),1);
        return proof == null ? null : new Proof(proof);
    }
    /** Deterministic test-only TOTP setup; secret and time never originate from a browser. */
    public void enableTestTotp(String secret) {
        long now=System.currentTimeMillis();
        if (!store.enableTotp("Alice",secret,TotpService.getTimeStep(now)-1,now)) throw new AssertionError();
    }
    public long lastTestTotpStep() { return store.getAccount("Alice").orElseThrow().lastTotpStep; }
    public Proof prepareTestTotp(String password, String secret, long now) {
        var proof=store.createExperimentalWebProof("Alice",password,TotpService.generateCode(secret,now),now,0);
        return proof == null ? null : new Proof(proof);
    }
    /**
     * TEST ONLY: consume and issue under the Core monitor, in the fixed order
     * Core -> sessions. The callback must be a short, trusted in-memory action;
     * never perform network, disk, arbitrary plugin calls or await other threads.
     * A throwing callback consumes the proof; it must not publish a partial result.
     * This does not check bans, throttle or permissions.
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
    /** TEST ONLY: holds Core's global monitor. Never use this callback for real disk/network work. */
    public <T> T probeWithCoreMonitor(java.util.concurrent.Callable<T> action) throws Exception {
        synchronized (store) { return action.call(); }
    }
    /** Composite security fixture: not a service, not connected to the live AccessManager. */
    public CompositeSecurity composite(Path attemptDirectory) throws IOException { return new CompositeSecurity(attemptDirectory,false); }
    public CompositeSecurity reopenComposite(Path attemptDirectory) throws IOException { return new CompositeSecurity(attemptDirectory,true); }
    public final class CompositeSecurity implements AutoCloseable {
        private final ExperimentalWebAttemptJournal journal;
        private final ModerationStore moderationStore;
        private final ModerationLedger moderation;
        private final java.util.concurrent.atomic.AtomicLong clock=new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());
        private final ExperimentalCoreWebSecurity security;
        private final AuthThrottle throttle;
        private CompositeSecurity(Path directory,boolean reopen) throws IOException {
            // Explicit test-only provisioning/reopen; not a deployment lifecycle.
            journal=reopen ? ExperimentalWebAttemptJournal.openExisting(directory) : ExperimentalWebAttemptJournal.createNew(directory);
            var yaml=new org.bukkit.configuration.file.YamlConfiguration();
            yaml.set("auth.brute-force.backoff-seconds",java.util.List.of(0));
            yaml.set("auth.captcha-after-attempts",0);
            var config=PluginConfig.fromBukkitConfig(yaml);
            throttle=new AuthThrottle(store,() -> config);
            moderationStore=new ModerationStore(directory.resolve("moderation"),java.util.logging.Logger.getAnonymousLogger());
            moderation=moderationStore.load();
            if (!moderationStore.save(moderation)) { journal.close(); throw new IOException("Test moderation unavailable"); }
            security=new ExperimentalCoreWebSecurity(store,throttle,journal,moderation,moderationStore,() -> config,
                    identity -> true,clock::get);
        }
        public final class Evidence {
            private final ExperimentalCoreWebSecurity.Verified value;
            private Evidence(ExperimentalCoreWebSecurity.Verified value) { this.value=value; }
            public Identity identity() {
                var i=value.identity();
                return new Identity(i.accountId(),i.playerName(),i.securityRevision(),i.coreEpoch());
            }
            @Override public String toString() { return "Evidence[redacted]"; }
        }
        /** Test only: no session issuance fence. */
        public Evidence login(String name,String password,String totp,java.net.InetAddress peer) {
            var proof=security.prepare(name,password,totp,peer);
            var value=security.consume(proof);
            return value==null ? null : new Evidence(value);
        }
        public boolean valid(Evidence evidence,Identity identity) {
            return evidence!=null && evidence.identity().equals(identity) && security.valid(evidence.value);
        }
        /** TEST ONLY: a point-in-time posting check, not a publication fence. */
        public boolean publicForumAllowed(Evidence evidence) {
            if (evidence == null) return false;
            var permit=security.forumPermit(evidence.value);
            return permit!=null && security.forumPermitValid(permit);
        }
        public void simulateGameThrottleSuccess(java.net.InetAddress peer) { throttle.registerSuccess("Alice",peer.getHostAddress()); }
        public void testClock(long millis) { clock.set(millis); }
        public String testCode(String secret,long millis) { return TotpService.generateCode(secret,millis); }
        public void banned(boolean value) {
            if (value) moderation.ban("Alice","test","Admin",clock.get());
            else moderation.unban("Alice","Admin",clock.get());
        }
        @Override public void close() throws IOException { journal.close(); }
    }
    /** Test-only appeal proof: no throttle, captcha, session fence or live moderation. */
    public void enableAppealPrototype() throws IOException { store.enableExperimentalAppealIds(); }
    /** Install the checkpoint on this isolated Core instance, never plugin startup. */
    public AutoCloseable testSecurityCheckpoint(Path directory,boolean reopen) throws IOException {
        return reopen ? store.openWebSecurityState(directory) : store.provisionWebSecurityState(directory);
    }
    /** Test-only composite over real Core credentials and attempt journal; never a Bukkit service. */
    public AppealSecurity appealSecurity(Path directory,boolean reopen) throws IOException {
        store.enableExperimentalAppealIds();
        return new AppealSecurity(directory,reopen);
    }
    public final class AppealSecurity implements AutoCloseable {
        private final ExperimentalWebAttemptJournal journal;
        private final ExperimentalAppealWebSecurity security;
        private final java.util.concurrent.atomic.AtomicLong clock=new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());
        public final class Evidence {
            private final ExperimentalAppealWebSecurity.Verified value;
            private Evidence(ExperimentalAppealWebSecurity.Verified value) { this.value=value; }
            public Identity identity() {
                var i=value.identity(); return new Identity(i.accountId(),i.playerName(),i.securityRevision(),i.epoch());
            }
            @Override public String toString() { return "AppealEvidence[redacted]"; }
        }
        private AppealSecurity(Path directory,boolean reopen) throws IOException {
            journal=reopen ? ExperimentalWebAttemptJournal.openExisting(directory) : ExperimentalWebAttemptJournal.createNew(directory);
            var yaml=new org.bukkit.configuration.file.YamlConfiguration();
            yaml.set("auth.brute-force.backoff-seconds",java.util.List.of(0));
            yaml.set("auth.captcha-after-attempts",0); yaml.set("totp.window-steps",0);
            var config=PluginConfig.fromBukkitConfig(yaml);
            security=new ExperimentalAppealWebSecurity(store,new AuthThrottle(store,() -> config),journal,() -> config,clock::get);
        }
        public <T> T login(String name,String password,String totp,java.net.InetAddress peer,java.util.function.Function<Evidence,T> issue) {
            var proof=security.prepare(name,password,totp,peer);
            return security.complete(proof,value -> issue.apply(new Evidence(value)));
        }
        public boolean valid(Evidence evidence,Identity identity) {
            return evidence!=null && evidence.identity().equals(identity) && security.valid(evidence.value);
        }
        public void testClock(long value) { clock.set(value); }
        public String testCode(String secret,long value) { return TotpService.generateCode(secret,value); }
        @Override public void close() throws IOException { journal.close(); }
    }
    public Identity appealLogin(String password) {
        var proof=store.createExperimentalAppealProof("Alice",password,null,1_800_000_000_000L,0);
        var identity=store.consumeExperimentalAppealProof(proof);
        return identity==null ? null : new Identity(identity.accountId(),identity.playerName(),identity.securityRevision(),identity.epoch());
    }
    public boolean validAppeal(Identity identity) {
        return identity!=null && store.experimentalAppealIdentityValid(new RegistrationStore.ExperimentalAppealIdentity(
                identity.id(),identity.name(),identity.revision(),identity.epoch()));
    }
    public void invalidateBinding() { bindings.invalidate("Alice"); }
    /** Test actual game password login on mocked Bukkit, with an in-memory observer. */
    public boolean actualGameLogin(UUID id, String password) { return actualGameLogin(id,password,null); }
    public boolean actualGameLogin(UUID id, String password, String testTotpSecret) {
        bindings.invalidate("Alice"); // Discard constructor's synthetic binding.
        var yaml=new org.bukkit.configuration.file.YamlConfiguration();
        yaml.set("auth.session-minutes",0); yaml.set("auth.dialogs",false);
        yaml.set("anti-multialt.enabled",false); yaml.set("ranks.enabled",false);
        yaml.set("reward-boost.welcome-hours",0);
        var config=PluginConfig.fromBukkitConfig(yaml);
        var plugin=org.mockito.Mockito.mock(RegisterPlugin.class);
        org.mockito.Mockito.when(plugin.getDataFolder()).thenReturn(coreFolder.toFile());
        org.mockito.Mockito.when(plugin.getName()).thenReturn("CHRDK_Core");
        org.mockito.Mockito.when(plugin.namespace()).thenReturn("chrdk_core");
        org.mockito.Mockito.when(plugin.getConfig()).thenReturn(yaml);
        org.mockito.Mockito.when(plugin.externalHooks()).thenReturn(org.mockito.Mockito.mock(ExternalHooks.class));
        var player=org.mockito.Mockito.mock(org.bukkit.entity.Player.class);
        var location=org.mockito.Mockito.mock(org.bukkit.Location.class);
        org.mockito.Mockito.when(location.clone()).thenReturn(location);
        org.mockito.Mockito.when(player.getName()).thenReturn("Alice");
        org.mockito.Mockito.when(player.getUniqueId()).thenReturn(id);
        org.mockito.Mockito.when(player.isOnline()).thenReturn(true);
        org.mockito.Mockito.when(player.getLocation()).thenReturn(location);
        org.mockito.Mockito.when(player.getAddress()).thenReturn(new java.net.InetSocketAddress("192.0.2.7",25565));
        var inventory=org.mockito.Mockito.mock(org.bukkit.inventory.PlayerInventory.class);
        org.mockito.Mockito.when(inventory.getContents()).thenReturn(new org.bukkit.inventory.ItemStack[0]);
        org.mockito.Mockito.when(player.getInventory()).thenReturn(inventory);
        var messages=Messages.from(getClass().getResourceAsStream("/messages.yml"),null,Logger.getAnonymousLogger());
        try (var bukkit=org.mockito.Mockito.mockStatic(org.bukkit.Bukkit.class);
             var registry=org.mockito.Mockito.mockStatic(io.papermc.paper.registry.RegistryAccess.class)) {
            bukkit.when(org.bukkit.Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(org.bukkit.Bukkit::getPluginManager).thenReturn(org.mockito.Mockito.mock(org.bukkit.plugin.PluginManager.class));
            var provider=org.mockito.Mockito.mock(io.papermc.paper.registry.RegistryAccess.class, invocation -> {
                if (!invocation.getMethod().getName().equals("getRegistry")) return null;
                return java.lang.reflect.Proxy.newProxyInstance(org.bukkit.Registry.class.getClassLoader(),new Class<?>[]{org.bukkit.Registry.class},(proxy,method,args) -> {
                    if (method.getName().equals("getOrThrow") || method.getName().equals("get"))
                        return java.lang.reflect.Proxy.newProxyInstance(org.bukkit.Sound.class.getClassLoader(),new Class<?>[]{org.bukkit.Sound.class},(p,m,a) -> null);
                    if (method.getName().equals("iterator")) return java.util.Collections.emptyIterator();
                    return null;
                });
            });
            registry.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(provider);
            var access=new AccessManager(plugin,config,store,new DonatePayClient(config),messages,Logger.getAnonymousLogger());
            access.installExperimentalGameBindings(new ExperimentalGameBindings(store,bindings));
            access.onPlayerJoin(player);
            access.handleLoginCommand(player,password);
            if (testTotpSecret!=null && access.getStage(player)==AccessManager.PlayerStage.NEEDS_2FA)
                access.handleTwoFactorLoginCode(player,TotpService.generateCode(testTotpSecret,System.currentTimeMillis()));
            return access.getStage(player)==AccessManager.PlayerStage.AUTHENTICATED && bindings.resolve("Alice").isPresent();
        }
    }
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
