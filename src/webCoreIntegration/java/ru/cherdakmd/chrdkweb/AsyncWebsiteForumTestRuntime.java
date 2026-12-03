package ru.cherdakmd.chrdkweb;

import java.time.Duration;
import java.util.Objects;
import ru.cherdakmd.chrdkregister.ExperimentalSplitForumGateway;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/**
 * In-process test-only split preflight + publication reservation. Not registered
 * with WebPlugin and not a production fence; external file races remain.
 * This fixture exclusively owns its store: it must never share that store with
 * LocalWebRuntime or any other code that takes Core before CommunityStore.
 * Its experimental reservation lock order is store -> Core -> session.
 */
final class AsyncWebsiteForumTestRuntime implements AutoCloseable {
    private final WebSessions sessions=new WebSessions(500,4);
    private final LoginAdmission admission=new LoginAdmission(2,100,5,20,500,Duration.ofMinutes(10));
    final ForumActionApi forum;
    final WebLoginApi login;
    final WebSessionApi session;
    AsyncWebsiteForumTestRuntime(ExperimentalSplitForumGateway core,CommunityStore store,String origin,Runnable staged,Runnable reserved) {
        Objects.requireNonNull(core); Objects.requireNonNull(store); Objects.requireNonNull(staged); Objects.requireNonNull(reserved);
        var policy=new WebOriginPolicy(origin);
        login=new WebLoginApi(policy,admission,(name,password,totp,peer,ttl) ->
            core.login(name,password,totp,peer,evidence -> {
                var p=evidence.principal();
                var principal=new WebSessions.Principal(p.accountId(),p.playerName(),p.revision(),p.epoch());
                return sessions.issueBound(principal,ttl,new WebSessions.FencedSessionBinding() {
                    public boolean isValid(WebSessions.Principal current) { return core.valid(evidence,convert(current)); }
                    public java.util.function.BooleanSupplier prepare(WebSessions.Principal current) {
                        var proof=core.prepareForForum(evidence,convert(current));
                        return proof==null ? null : () -> core.reserveForForum(proof,convert(current));
                    }
                });
            }),Duration.ofHours(1),Duration.ofDays(1));
        session=new WebSessionApi(policy,sessions,p -> true);
        forum=new ForumActionApi(store,policy,(token,csrf,operation) -> {
            var preflight=sessions.prepareFenced(token,csrf);
            if (preflight==null) return null;
            var current=core.underRoleFence(() -> {
                synchronized (sessions) {
                    var p=sessions.reserveFenced(preflight,csrf);
                    if (p==null) return null;
                    var permission=core.forumPermission(convert(p));
                    return permission==null ? null : new ForumPrincipal(p,permission);
                }
            });
            if (current==null) return null;
            var p=current.principal();
            var identity=new CommunityStore.Identity(p.accountId(),p.playerName());
            try (var draft=store.stageOperation(() -> operation.apply(identity))) {
                staged.run();
                var second=sessions.prepareFenced(token,csrf);
                if (second==null) return null;
                final Boolean accepted;
                // Only safe in this isolated fixture: unlike LocalWebRuntime, no
                // other path takes Core and then waits for this store. Waiting for
                // the store therefore cannot hold Core. No I/O is done in the fence.
                synchronized (store) {
                    accepted=core.underRoleFence(() -> {
                        synchronized (sessions) {
                            var latest=sessions.reserveFenced(second,csrf);
                            if (!p.equals(latest) || !core.forumPermissionValid(current.permission(),convert(latest))) return false;
                            draft.reserve(); return true;
                        }
                    });
                }
                return Boolean.TRUE.equals(accepted) ? draft.finishReserved(reserved) : null;
            }
        });
    }
    private record ForumPrincipal(WebSessions.Principal principal,CoreWebGateway.ForumEvidence permission) { }
    private static CoreWebGateway.Principal convert(WebSessions.Principal p) {
        return new CoreWebGateway.Principal(p.accountId(),p.playerName(),p.securityRevision(),p.coreEpoch());
    }
    @Override public void close() { admission.close(); sessions.close(); }
}
