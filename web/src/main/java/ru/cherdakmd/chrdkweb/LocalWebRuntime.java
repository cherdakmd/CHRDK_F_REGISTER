package ru.cherdakmd.chrdkweb;

import java.time.Duration;
import java.util.Objects;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/** Real Core adapter for the explicitly enabled, TLS loopback-only integration mode. */
final class LocalWebRuntime implements AutoCloseable {
    private final WebSessions sessions=new WebSessions(500,4);
    private final LoginAdmission admission=new LoginAdmission(2,100,5,20,500,Duration.ofMinutes(10));
    final ForumActionApi forum;
    final WebLoginApi login;
    final WebSessionApi session;
    final FeedbackActionApi feedback;
    LocalWebRuntime(CoreWebGateway core,CommunityStore store,String origin) { this(core,store,origin,() -> { }); }
    // Test-only hook to deterministically pause after staging and exercise revocation races.
    LocalWebRuntime(CoreWebGateway core,CommunityStore store,String origin,Runnable stagedHook) {
        Objects.requireNonNull(core); Objects.requireNonNull(store); Objects.requireNonNull(stagedHook);
        var policy=new WebOriginPolicy(origin);
        login=new WebLoginApi(policy,admission,(name,password,totp,peer,ttl) ->
            core.login(name,password,totp,peer,evidence -> {
                var p=evidence.principal();
                var principal=new WebSessions.Principal(p.accountId(),p.playerName(),p.revision(),p.epoch());
                return sessions.issueBound(principal,ttl,current -> core.valid(evidence,new CoreWebGateway.Principal(
                        current.accountId(),current.playerName(),current.securityRevision(),current.coreEpoch())));
            }),Duration.ofHours(1),Duration.ofDays(1));
        session=new WebSessionApi(policy,sessions,p -> true); // Session entry checks its Core evidence.
        forum=new ForumActionApi(store,policy,(token,csrf,operation) -> {
            var principal=authorize(core,token,csrf);
            if (principal==null) return null;
            var identity=new CommunityStore.Identity(principal.accountId(),principal.playerName());
            // Validation, serialization and file force happen outside Core's monitor.
            try (var draft=store.stageOperation(() -> operation.apply(identity))) {
                stagedHook.run();
                return core.underCoreFence(() -> {
                    synchronized (sessions) {
                        return principal.equals(authorizeInsideFence(token,csrf)) ? draft.commit() : null;
                    }
                });
            }
        });
        feedback=new FeedbackActionApi(store,policy,(token,csrf,operation) -> {
            var principal=authorize(core,token,csrf);
            if (principal==null) return null;
            // No moderator authority is provided by this local-only adapter.
            var actor=new CommunityStore.Actor(new CommunityStore.Identity(principal.accountId(),principal.playerName()),false);
            try (var draft=store.stageOperation(() -> operation.apply(actor))) {
                stagedHook.run();
                return core.underCoreFence(() -> {
                    synchronized (sessions) {
                        return principal.equals(authorizeInsideFence(token,csrf)) ? draft.commit() : null;
                    }
                });
            }
        });
    }
    private WebSessions.Principal authorize(CoreWebGateway core,String token,String csrf) throws Exception {
        return core.underCoreFence(() -> {
            synchronized (sessions) { return authorizeInsideFence(token,csrf); }
        });
    }
    // Caller holds both Core and session monitors in that order.
    private WebSessions.Principal authorizeInsideFence(String token,String csrf) {
        var principal=sessions.authenticate(token,p -> true);
        return principal!=null && sessions.verifyCsrf(token,csrf) ? principal : null;
    }
    @Override public void close() { admission.close(); sessions.close(); }
}
