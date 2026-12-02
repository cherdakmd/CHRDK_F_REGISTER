package ru.cherdakmd.chrdkregister;

import java.net.InetAddress;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.function.Function;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/** In-memory integration fixture only; no real Core identity, game commands or production admission. */
public final class SeparateWebsitePasswordTestGateway implements CoreWebGateway,AutoCloseable {
    private volatile Principal syntheticPlayer=new Principal(UUID.randomUUID(),"Alice",1,UUID.randomUUID());
    private boolean forumBanned;
    private final ExperimentalSeparateWebsiteCredentials site=new ExperimentalSeparateWebsiteCredentials(this,p -> p.equals(syntheticPlayer));
    private final class Proof implements Evidence {
        final ExperimentalSeparateWebsiteCredentials.Evidence value;
        Proof(ExperimentalSeparateWebsiteCredentials.Evidence value) { this.value=value; }
        @Override public Principal principal() { return value.principal(); }
    }
    public String simulateAuthenticatedGamePlayer() { return site.issueForAuthenticatedGamePlayer(syntheticPlayer); }
    public boolean bind(String code,String password) { return site.bind(code,password); }
    public boolean bindForName(String name,String code,String password) { return site.bind(code,name,password); }
    public synchronized void revokeIdentity() { syntheticPlayer=null; }
    public synchronized void setForumBanned(boolean banned) { forumBanned=banned; }
    @Override public <T> T login(String name,String password,String totp,InetAddress peer,Function<Evidence,T> issue) {
        if (peer==null || issue==null || (totp!=null && !totp.isEmpty())) return null;
        var proof=site.authenticate(name,password);
        return site.complete(proof,verified -> issue.apply(new Proof(verified)));
    }
    @Override public boolean valid(Evidence evidence,Principal principal) {
        return evidence instanceof SeparateWebsitePasswordTestGateway.Proof proof
                && proof.principal().equals(principal) && site.valid(proof.value);
    }
    @Override public RoleEvidence role(Principal p) { throw new UnsupportedOperationException(); }
    @Override public boolean roleValid(RoleEvidence e,Principal p) { throw new UnsupportedOperationException(); }
    private final class ForumPermit implements ForumEvidence {
        private final Principal principal;
        private ForumPermit(Principal principal) { this.principal=principal; }
    }
    @Override public ForumEvidence forumPermission(Principal p) {
        return Thread.holdsLock(this) && !forumBanned && p!=null && p.equals(syntheticPlayer) ? new ForumPermit(p) : null;
    }
    @Override public boolean forumPermissionValid(ForumEvidence e,Principal p) {
        return Thread.holdsLock(this) && !forumBanned && e instanceof SeparateWebsitePasswordTestGateway.ForumPermit permit
                && permit.principal.equals(p) && p.equals(syntheticPlayer);
    }
    @Override public synchronized <T> T underCoreFence(Callable<T> action) throws Exception { return action.call(); }
    @Override public synchronized <T> T underRoleFence(Callable<T> action) throws Exception { return action.call(); }
    @Override public void close() { site.close(); }
}
