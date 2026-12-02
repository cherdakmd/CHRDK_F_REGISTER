package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.function.Function;
import java.util.function.Supplier;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/** Actual Core lifecycle adapter, restricted to the separate loopback integration mode. */
final class LocalCoreWebGateway implements CoreWebGateway, AutoCloseable {
    private static final byte[] READY="CHRDK-LOCAL-WEB-READY-1\n".getBytes(StandardCharsets.US_ASCII);
    private final RegistrationStore store;
    private final ModerationStore moderationStore;
    private final ModerationLedger moderation;
    private final WebSecurityStateJournal checkpoint;
    private final TotpReplayBootstrap replay;
    private final ExperimentalWebAttemptJournal attempts;
    private final ExperimentalAppealWebSecurity security;
    private volatile boolean closed;
    private final class CoreEvidence implements Evidence {
        private final ExperimentalAppealWebSecurity.Verified verified;
        private CoreEvidence(ExperimentalAppealWebSecurity.Verified verified) { this.verified=verified; }
        private LocalCoreWebGateway getOwner() { return LocalCoreWebGateway.this; }
        @Override public Principal principal() {
            var i=verified.identity(); return new Principal(i.accountId(),i.playerName(),i.securityRevision(),i.epoch());
        }
        @Override public String toString() { return "CoreWebEvidence[redacted]"; }
    }
    private LocalCoreWebGateway(RegistrationStore store,ModerationStore moderationStore,ModerationLedger moderation,
                                WebSecurityStateJournal checkpoint,TotpReplayBootstrap replay,
                                ExperimentalWebAttemptJournal attempts,Supplier<PluginConfig> config) {
        this.store=store; this.moderationStore=moderationStore; this.moderation=moderation;
        this.checkpoint=checkpoint; this.replay=replay; this.attempts=attempts;
        security=new ExperimentalAppealWebSecurity(store,new AuthThrottle(store,config),attempts,config,System::currentTimeMillis);
    }
    /**
     * Provision is explicit, one-time and must run only against an offline,
     * migrated test copy. Open never creates missing state. Partial setup stays
     * on disk and requires manual review; it is never silently overwritten.
     */
    static LocalCoreWebGateway open(RegistrationStore store,ModerationStore moderationStore,ModerationLedger moderation,
                                    Path dir,Supplier<PluginConfig> config,boolean provision) throws IOException {
        Objects.requireNonNull(store); Objects.requireNonNull(moderationStore); Objects.requireNonNull(moderation);
        Objects.requireNonNull(dir); Objects.requireNonNull(config);
        Path root=dir.toAbsolutePath().normalize(), marker=root.resolve("local-web.ready");
        if (provision) {
            if (Files.exists(root,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Local web state already exists or setup was interrupted");
            Files.createDirectories(root);
            restrict(root,true);
        } else {
            if (!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(marker,LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Local web state is not provisioned");
            try (var input=Files.newInputStream(marker,LinkOption.NOFOLLOW_LINKS)) {
                if (!Arrays.equals(input.readNBytes(READY.length+1),READY)) throw new IOException("Local web state marker is invalid");
            }
        }
        WebSecurityStateJournal checkpoint=null; TotpReplayBootstrap replay=null; ExperimentalWebAttemptJournal attempts=null;
        try {
            checkpoint=provision ? store.provisionWebSecurityState(root.resolve("security")) : store.openWebSecurityState(root.resolve("security"));
            replay=provision ? TotpReplayBootstrap.provision(store,root.resolve("totp")) : TotpReplayBootstrap.openRequired(store,root.resolve("totp"));
            attempts=provision ? ExperimentalWebAttemptJournal.createNew(root.resolve("attempts")) : ExperimentalWebAttemptJournal.openExisting(root.resolve("attempts"));
            if (provision) writeMarker(root,marker);
            return new LocalCoreWebGateway(store,moderationStore,moderation,checkpoint,replay,attempts,config);
        } catch (IOException | RuntimeException error) {
            if (attempts!=null) try { attempts.close(); } catch (IOException suppressed) { error.addSuppressed(suppressed); }
            if (replay!=null) try { replay.close(); } catch (IOException suppressed) { error.addSuppressed(suppressed); }
            if (checkpoint!=null) try { checkpoint.close(); } catch (IOException suppressed) { error.addSuppressed(suppressed); }
            throw error;
        }
    }
    private static void writeMarker(Path root,Path marker) throws IOException {
        try { Files.createFile(marker,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); }
        catch (UnsupportedOperationException unavailable) { Files.createFile(marker); }
        try (var channel=FileChannel.open(marker,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
            var bytes=java.nio.ByteBuffer.wrap(READY);
            while (bytes.hasRemaining()) if (channel.write(bytes)<=0) throw new IOException("Local web marker write failed");
            channel.force(true);
        }
        try (var channel=FileChannel.open(root,StandardOpenOption.READ)) { channel.force(true); }
    }
    private static void restrict(Path path,boolean directory) throws IOException {
        try { Files.setPosixFilePermissions(path,PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------")); }
        catch (UnsupportedOperationException ignored) { }
    }
    @Override public <T> T login(String name,String password,String totp,InetAddress peer,Function<Evidence,T> issuer) {
        Objects.requireNonNull(issuer);
        if (closed) return null;
        // Refresh only when an account has changed since initialization. The
        // durable checkpoint and snapshot must agree before it becomes eligible.
        if (store.experimentalAppealRefreshNeeded(name)) {
            store.flushBlocking();
            try { store.enableExperimentalAppealIds(); } catch (IOException | RuntimeException unavailable) { return null; }
        }
        var proof=security.prepare(name,password,totp,peer);
        return security.complete(proof,verified -> closed ? null : issuer.apply(new CoreEvidence(verified)));
    }
    @Override public boolean valid(Evidence evidence,Principal principal) {
        if (closed || !(evidence instanceof LocalCoreWebGateway.CoreEvidence actual) || actual.getOwner()!=this) return false;
        return actual.principal().equals(principal) && security.valid(actual.verified);
    }
    private final class CoreRole implements RoleEvidence {
        private final Principal principal;
        private final ModerationStore.ExperimentalHealth health;
        private final boolean moderator;
        private CoreRole(Principal principal,ModerationStore.ExperimentalHealth health,boolean moderator) {
            this.principal=principal; this.health=health; this.moderator=moderator;
        }
        @Override public boolean moderator() { return moderator; }
        @Override public String toString() { return "CoreRole[redacted]"; }
    }
    private boolean roleFenceHeld() {
        return !closed && Thread.holdsLock(store) && Thread.holdsLock(moderationStore) && Thread.holdsLock(moderation);
    }
    @Override public RoleEvidence role(Principal principal) {
        if (!roleFenceHeld() || principal==null) return null;
        var health=moderationStore.experimentalHealth(moderation);
        return health==null ? null : new CoreRole(principal,health,moderation.isModerator(principal.playerName()));
    }
    @Override public boolean roleValid(RoleEvidence evidence,Principal principal) {
        if (!roleFenceHeld() || !(evidence instanceof LocalCoreWebGateway.CoreRole role)
                || !role.principal.equals(principal)) return false;
        return moderationStore.experimentalHealthValid(role.health,moderation)
                && role.moderator==moderation.isModerator(principal.playerName());
    }
    private final class LocalForumEvidence implements ForumEvidence {
        private final Principal principal;
        private final ModerationStore.ExperimentalHealth health;
        private final ModerationLedger.ExperimentalWebBanClear ban;
        private LocalForumEvidence(Principal principal, ModerationStore.ExperimentalHealth health,
                                   ModerationLedger.ExperimentalWebBanClear ban) {
            this.principal=principal; this.health=health; this.ban=ban;
        }
        @Override public String toString() { return "LocalForumEvidence[redacted]"; }
    }
    @Override public ForumEvidence forumPermission(Principal principal) {
        if (!roleFenceHeld() || principal==null) return null;
        var health=moderationStore.experimentalHealth(moderation);
        var ban=moderation.experimentalWebBanClear(principal.playerName());
        return health==null || ban==null ? null : new LocalForumEvidence(principal,health,ban);
    }
    @Override public boolean forumPermissionValid(ForumEvidence evidence, Principal principal) {
        if (!roleFenceHeld() || !(evidence instanceof LocalCoreWebGateway.LocalForumEvidence permit)
                || !permit.principal.equals(principal)) return false;
        return moderationStore.experimentalHealthValid(permit.health,moderation)
                && moderation.experimentalWebBanClearValid(permit.ban,principal.playerName());
    }
    @Override public <T> T underCoreFence(Callable<T> operation) throws Exception {
        Objects.requireNonNull(operation);
        synchronized (store) { return closed ? null : operation.call(); }
    }
    @Override public <T> T underRoleFence(Callable<T> operation) throws Exception {
        Objects.requireNonNull(operation);
        // Same order as ModerationStore.save(): registration -> moderation storage -> ledger.
        synchronized (store) { synchronized (moderationStore) { synchronized (moderation) {
            return closed ? null : operation.call();
        } } }
    }
    @Override public void close() throws IOException {
        synchronized (store) {
            if (closed) return;
            closed=true;
            IOException failure=null;
            try { attempts.close(); } catch (IOException e) { failure=e; }
            try { replay.close(); } catch (IOException e) { if (failure==null) failure=e; else failure.addSuppressed(e); }
            try { checkpoint.close(); } catch (IOException e) { if (failure==null) failure=e; else failure.addSuppressed(e); }
            if (failure!=null) throw failure;
        }
    }
}
