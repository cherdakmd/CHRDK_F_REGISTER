package ru.cherdakmd.chrdkweb;

import java.time.Duration;
import java.util.Objects;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/**
 * Core adapter for the explicitly enabled TLS loopback-only integration mode.
 * Lock order for staged forum and feedback reservations is CommunityStore ->
 * Core role fence -> sessions. No code sharing that store may acquire it while
 * holding a Core or session lock. This does not make Core's existing session
 * validation nonblocking or turn the local gateway into public authorization.
 */
final class LocalWebRuntime implements AutoCloseable {
    private final WebSessions sessions=new WebSessions(500,4);
    private final LoginAdmission admission=new LoginAdmission(2,100,5,20,500,Duration.ofMinutes(10));
    final ForumActionApi forum;
    final WebLoginApi login;
    final WebSessionApi session;
    final FeedbackActionApi feedback;
    LocalWebRuntime(CoreWebGateway core,CommunityStore store,String origin) { this(core,store,origin,() -> { },() -> { }); }
    // Test-only hooks deterministically exercise revocation before and after authorization.
    LocalWebRuntime(CoreWebGateway core,CommunityStore store,String origin,Runnable stagedHook) { this(core,store,origin,stagedHook,() -> { }); }
    LocalWebRuntime(CoreWebGateway core,CommunityStore store,String origin,Runnable stagedHook,Runnable reservedHook) {
        Objects.requireNonNull(core); Objects.requireNonNull(store); Objects.requireNonNull(stagedHook); Objects.requireNonNull(reservedHook);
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
            var current=core.underRoleFence(() -> {
                synchronized (sessions) {
                    var principal=authorizeInsideFence(token,csrf);
                    if (principal==null) return null;
                    var permission=core.forumPermission(corePrincipal(principal));
                    return permission==null ? null : new ForumPrincipal(principal,permission);
                }
            });
            if (current==null) return null;
            var principal=current.principal();
            var identity=new CommunityStore.Identity(principal.accountId(),principal.playerName());
            // Validation, serialization and file force happen outside Core's monitor.
            try (var draft=store.stageOperation(() -> operation.apply(identity))) {
                stagedHook.run();
                final Boolean reserved;
                // All paths using this store must respect store -> Core -> session.
                // In particular, never wait for the store with Core already held.
                synchronized (store) {
                    reserved=core.underRoleFence(() -> {
                        synchronized (sessions) {
                            var latest=authorizeInsideFence(token,csrf);
                            if (!principal.equals(latest) || !core.forumPermissionValid(current.permission(),corePrincipal(latest))) return false;
                            draft.reserve(); return true;
                        }
                    });
                }
                return Boolean.TRUE.equals(reserved) ? draft.finishReserved(reservedHook) : null;
            }
        });
        feedback=new FeedbackActionApi(store,policy,(token,csrf,operation) -> {
            var current=core.underRoleFence(() -> {
                synchronized (sessions) {
                    var principal=authorizeInsideFence(token,csrf);
                    if (principal==null) return null;
                    var role=core.role(corePrincipal(principal));
                    return role==null ? null : new ModerationPrincipal(principal,role);
                }
            });
            if (current==null) return null;
            var principal=current.principal();
            var actor=new CommunityStore.Actor(new CommunityStore.Identity(principal.accountId(),principal.playerName()),current.role().moderator());
            try (var draft=store.stageOperation(() -> operation.apply(actor))) {
                stagedHook.run();
                final Boolean reserved;
                synchronized (store) {
                    reserved=core.underRoleFence(() -> {
                        synchronized (sessions) {
                            var latest=authorizeInsideFence(token,csrf);
                            if (!principal.equals(latest) || !core.roleValid(current.role(),corePrincipal(latest))) return false;
                            draft.reserve(); return true;
                        }
                    });
                }
                return Boolean.TRUE.equals(reserved) ? draft.finishReserved(reservedHook) : null;
            }
        });
    }
    private record ForumPrincipal(WebSessions.Principal principal,CoreWebGateway.ForumEvidence permission) { }
    private record ModerationPrincipal(WebSessions.Principal principal,CoreWebGateway.RoleEvidence role) { }
    private static CoreWebGateway.Principal corePrincipal(WebSessions.Principal p) {
        return new CoreWebGateway.Principal(p.accountId(),p.playerName(),p.securityRevision(),p.coreEpoch());
    }
    // Caller holds both Core and session monitors in that order.
    private WebSessions.Principal authorizeInsideFence(String token,String csrf) {
        var principal=sessions.authenticate(token,p -> true);
        return principal!=null && sessions.verifyCsrf(token,csrf) ? principal : null;
    }
    @Override public void close() { admission.close(); sessions.close(); }
}
