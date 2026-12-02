package ru.cherdakmd.chrdkweb;

import java.time.Duration;
import java.util.Objects;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/**
 * Isolated identity-only composition, not installed in WebPlugin. The injected
 * Core gateway is experimental and does not establish production readiness.
 * No forum or feedback write API is constructed by this runtime.
 */
final class LoginOnlyWebRuntime implements AutoCloseable {
    private final WebSessions sessions=new WebSessions(500,4);
    private final LoginAdmission admission=new LoginAdmission(2,100,5,20,500,Duration.ofMinutes(10));
    final WebLoginApi login;
    final WebSessionApi session;

    LoginOnlyWebRuntime(CoreWebGateway core,String origin) {
        Objects.requireNonNull(core);
        var policy=new WebOriginPolicy(origin);
        login=new WebLoginApi(policy,admission,(name,password,totp,peer,ttl) ->
            core.login(name,password,totp,peer,evidence -> {
                var p=evidence.principal();
                var principal=new WebSessions.Principal(p.accountId(),p.playerName(),p.revision(),p.epoch());
                return sessions.issueBound(principal,ttl,current -> core.valid(evidence,new CoreWebGateway.Principal(
                        current.accountId(),current.playerName(),current.securityRevision(),current.coreEpoch())));
            }),Duration.ofHours(1),Duration.ofDays(1));
        session=new WebSessionApi(policy,sessions,p -> true); // Core evidence is retained by each entry.
    }
    @Override public void close() { admission.close(); sessions.close(); }
}
