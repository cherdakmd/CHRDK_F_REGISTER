package ru.cherdakmd.chrdkweb;

import com.google.gson.Gson;
import java.net.InetAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * HTTPS login endpoint adapter, not installed in WebPlugin. Its gate must perform ALL
 * Core checks and issue the session atomically; the test gate is not production safe.
 * Do not expose until Core factor/throttle/revocation and trusted proxy issues are solved.
 */
final class WebLoginApi {
    static final int MAX_BODY=4096;
    private static final Gson JSON=new Gson();
    private final WebOriginPolicy origin;
    private final LoginAdmission admission;
    private final LoginGate gate;
    private final Duration ordinaryTtl, rememberedTtl;

    /**
     * Must perform game credential verification, applicable TOTP/CAPTCHA,
     * account and source throttle, and binding. A game ban must not prevent login or appeals. It must serialize
     * security changes against creation of the session, and return null on any denial.
     * Never log/store secrets. Implementations must not trust client-provided identity.
     * There is currently no production implementation of this contract.
     */
    @FunctionalInterface interface LoginGate {
        WebSessions.Issued login(String name, String password, String totp, InetAddress socketPeer, Duration ttl) throws Exception;
    }
    record Request(boolean secureTransport, List<String> origins, String contentType, byte[] body, InetAddress socketPeer) { }
    record Result(int status, String json, String setCookie) {
        @Override public String toString() { return "LoginResult[redacted]"; }
    }
    WebLoginApi(WebOriginPolicy origin, LoginAdmission admission, LoginGate gate, Duration ordinaryTtl, Duration rememberedTtl) {
        this.origin=Objects.requireNonNull(origin); this.admission=Objects.requireNonNull(admission); this.gate=Objects.requireNonNull(gate);
        this.ordinaryTtl=validTtl(ordinaryTtl); this.rememberedTtl=validTtl(rememberedTtl);
    }
    private static Duration validTtl(Duration ttl) {
        if (ttl==null || ttl.compareTo(Duration.ofSeconds(1))<0 || ttl.compareTo(Duration.ofDays(30))>0) throw new IllegalArgumentException("Invalid lifetime");
        return ttl;
    }
    Result post(Request request) {
        if (request==null || !origin.permits(request.secureTransport(),request.origins())) return denied();
        if (!"application/json".equalsIgnoreCase(request.contentType()) || request.body()==null || request.body().length>MAX_BODY) return bad();
        final Map<String,Object> fields;
        try { fields=ForumActionApi.parse(request.body()); }
        catch (Exception e) { return bad(); }
        if (!fields.keySet().equals(Set.of("name","password","totp","remember"))
                || !(fields.get("name") instanceof String name) || !(fields.get("password") instanceof String password)
                || !(fields.get("totp") instanceof String totp) || !(fields.get("remember") instanceof Boolean remember)
                || !name.matches("[A-Za-z0-9_]{1,16}") || password.isEmpty() || password.length()>1024
                || !(totp.isEmpty() || totp.matches("[0-9]{6}"))) return bad();
        try (var permit=admission.acquire(name,request.socketPeer())) {
            if (permit==null) return denied();
            Duration ttl=remember ? rememberedTtl : ordinaryTtl;
            WebSessions.Issued issued=gate.login(name,password,totp.isEmpty()?null:totp,request.socketPeer(),ttl);
            if (issued==null) return denied();
            String cookie=remember ? WebSessionCookie.issuePersistent(issued.sessionToken(),ttl) : WebSessionCookie.issueSession(issued.sessionToken());
            return new Result(200,JSON.toJson(Map.of("ok",true,"csrf",issued.csrfToken())),cookie);
        } catch (Exception unavailable) { return new Result(503,"{\"ok\":false}",null); }
    }
    private static Result denied() { return new Result(403,"{\"ok\":false}",null); }
    private static Result bad() { return new Result(400,"{\"ok\":false}",null); }
}
