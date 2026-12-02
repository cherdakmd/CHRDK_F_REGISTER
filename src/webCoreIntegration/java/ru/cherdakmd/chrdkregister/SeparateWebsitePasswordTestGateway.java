package ru.cherdakmd.chrdkregister;

import java.net.InetAddress;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.function.Function;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/** In-memory integration fixture only; no real Core identity, game commands or production admission. */
public final class SeparateWebsitePasswordTestGateway implements CoreWebGateway,AutoCloseable {
    private volatile Principal syntheticPlayer=new Principal(UUID.randomUUID(),"Alice",1,UUID.randomUUID());
    private final ExperimentalSeparateWebsiteCredentials site=new ExperimentalSeparateWebsiteCredentials(p -> p.equals(syntheticPlayer));
    private final class Proof implements Evidence {
        final ExperimentalSeparateWebsiteCredentials.Evidence value;
        Proof(ExperimentalSeparateWebsiteCredentials.Evidence value) { this.value=value; }
        @Override public Principal principal() { return value.principal(); }
    }
    public String simulateAuthenticatedGamePlayer() { return site.issueForAuthenticatedGamePlayer(syntheticPlayer); }
    public boolean bind(String code,String password) { return site.bind(code,password); }
    public void revokeIdentity() { syntheticPlayer=null; }
    @Override public <T> T login(String name,String password,String totp,InetAddress peer,Function<Evidence,T> issue) {
        if (peer==null || issue==null || (totp!=null && !totp.isEmpty())) return null;
        var proof=site.authenticate(name,password);
        return proof==null ? null : issue.apply(new Proof(proof));
    }
    @Override public boolean valid(Evidence evidence,Principal principal) {
        return evidence instanceof SeparateWebsitePasswordTestGateway.Proof proof
                && proof.principal().equals(principal) && site.valid(proof.value);
    }
    @Override public RoleEvidence role(Principal p) { throw new UnsupportedOperationException(); }
    @Override public boolean roleValid(RoleEvidence e,Principal p) { throw new UnsupportedOperationException(); }
    @Override public ForumEvidence forumPermission(Principal p) { throw new UnsupportedOperationException(); }
    @Override public boolean forumPermissionValid(ForumEvidence e,Principal p) { throw new UnsupportedOperationException(); }
    @Override public <T> T underCoreFence(Callable<T> action) { throw new UnsupportedOperationException(); }
    @Override public <T> T underRoleFence(Callable<T> action) { throw new UnsupportedOperationException(); }
    @Override public void close() { site.close(); }
}
