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
    LocalWebRuntime(CoreWebGateway core,CommunityStore store,String origin) {
        Objects.requireNonNull(core); Objects.requireNonNull(store);
        var policy=new WebOriginPolicy(origin);
        login=new WebLoginApi(policy,admission,(name,password,totp,peer,ttl) ->
            core.login(name,password,totp,peer,evidence -> {
                var p=evidence.principal();
                var principal=new WebSessions.Principal(p.accountId(),p.playerName(),p.revision(),p.epoch());
                return sessions.issueBound(principal,ttl,current -> core.valid(evidence,new CoreWebGateway.Principal(
                        current.accountId(),current.playerName(),current.securityRevision(),current.coreEpoch())));
            }),Duration.ofHours(1),Duration.ofDays(1));
        session=new WebSessionApi(policy,sessions,p -> true); // Session entry checks its Core evidence.
        forum=new ForumActionApi(store,policy,(token,csrf,operation) -> core.underCoreFence(() -> {
            synchronized (sessions) {
                var player=sessions.authenticate(token,p -> true);
                if (player==null || !sessions.verifyCsrf(token,csrf)) return null;
                return operation.apply(new CommunityStore.Identity(player.accountId(),player.playerName()));
            }
        }));
        feedback=new FeedbackActionApi(store,policy,(token,csrf,operation) -> core.underCoreFence(() -> {
            synchronized (sessions) {
                var player=sessions.authenticate(token,p -> true);
                if (player==null || !sessions.verifyCsrf(token,csrf)) return null;
                // No moderator authority is provided by this local-only adapter.
                return operation.apply(new CommunityStore.Actor(new CommunityStore.Identity(player.accountId(),player.playerName()),false));
            }
        }));
    }
    @Override public void close() { admission.close(); sessions.close(); }
}
