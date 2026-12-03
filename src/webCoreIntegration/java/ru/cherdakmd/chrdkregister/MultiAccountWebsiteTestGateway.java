package ru.cherdakmd.chrdkregister;

import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/** Synthetic users and preflight; no game, production fence, network or real server. */
public final class MultiAccountWebsiteTestGateway implements CoreWebGateway,AutoCloseable {
    private final Object monitor=new Object();
    private final Principal alice=new Principal(UUID.randomUUID(),"Alice",1,UUID.randomUUID());
    private final Principal bob=new Principal(UUID.randomUUID(),"Bob",1,UUID.randomUUID());
    private final Map<UUID,Principal> users=Map.of(alice.accountId(),alice,bob.accountId(),bob);
    private final WebsiteCredentialJournal journal;
    private final WebsiteBindingCoordinator binding;
    private final WebsiteCredentialAccess access;
    private volatile Runnable afterConsume=() -> { },afterAppend=() -> { };
    private final class Proof implements Evidence {
        final WebsiteCredentialAccess.Evidence evidence;
        Proof(WebsiteCredentialAccess.Evidence evidence) { this.evidence=evidence; }
        @Override public Principal principal() { return evidence.principal(); }
    }
    public MultiAccountWebsiteTestGateway(Path root) throws Exception {
        journal=WebsiteCredentialJournal.createNew(root);
        var bindingFence=new WebsiteBindingCoordinator.IdentityFence() {
            public boolean current(Principal p) { return Thread.holdsLock(monitor) && p.equals(users.get(p.accountId())); }
            public BooleanSupplier prepare(Principal p) { return () -> Thread.holdsLock(monitor) && p.equals(users.get(p.accountId())); }
        };
        var accessFence=new WebsiteCredentialAccess.IdentityFence() {
            public Principal resolve(UUID id) { return users.get(id); }
            public BooleanSupplier prepare(Principal p) { return () -> Thread.holdsLock(monitor) && p.equals(users.get(p.accountId())); }
            public boolean current(Principal p) { return Thread.holdsLock(monitor) && p.equals(users.get(p.accountId())); }
        };
        var writer=new WebsiteCredentialWriter(monitor,journal,() -> { },() -> afterAppend.run());
        binding=new WebsiteBindingCoordinator(monitor,bindingFence,new ExperimentalWebLoginCodes(5,Duration.ofMinutes(1)),writer,() -> afterConsume.run());
        access=new WebsiteCredentialAccess(monitor,binding,journal,accessFence);
    }
    public static void requireReopen(Path root) throws Exception {
        try (var journal=WebsiteCredentialJournal.openExisting(root)) { journal.snapshot(); }
    }
    public void afterConsume(Runnable hook) { afterConsume=hook; }
    public void afterAppend(Runnable hook) { afterAppend=hook; }
    public String code(String name) { return binding.issue(name.equals("Alice") ? alice : bob); }
    public CompletionStage<Boolean> bind(String name,String code,String password) { return binding.bind(code,name,password); }
    @Override public <T> T login(String name,String password,String totp,InetAddress peer,Function<Evidence,T> issue) {
        if (peer==null || issue==null || (totp!=null && !totp.isEmpty())) return null;
        var proof=access.authenticate(name,password);
        return access.complete(proof,verified -> issue.apply(new Proof(verified)));
    }
    @Override public boolean valid(Evidence evidence,Principal principal) {
        return evidence instanceof MultiAccountWebsiteTestGateway.Proof proof && proof.principal().equals(principal) && access.valid(proof.evidence);
    }
    @Override public RoleEvidence role(Principal p) { throw new UnsupportedOperationException(); }
    @Override public boolean roleValid(RoleEvidence e,Principal p) { throw new UnsupportedOperationException(); }
    @Override public ForumEvidence forumPermission(Principal p) { throw new UnsupportedOperationException(); }
    @Override public boolean forumPermissionValid(ForumEvidence e,Principal p) { throw new UnsupportedOperationException(); }
    @Override public <T> T underCoreFence(Callable<T> action) { throw new UnsupportedOperationException(); }
    @Override public <T> T underRoleFence(Callable<T> action) { throw new UnsupportedOperationException(); }
    @Override public void close() throws Exception {
        access.shutdownAndAwait(10,TimeUnit.SECONDS); binding.shutdownAndAwait(10,TimeUnit.SECONDS); journal.close();
    }
}
