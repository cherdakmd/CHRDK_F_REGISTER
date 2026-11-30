package ru.cherdakmd.chrdkweb;

import com.google.gson.Gson;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Session bootstrap/logout, not registered in WebPlugin; verifier is not a publication fence. */
final class WebSessionApi {
    static final int MAX_BODY=256;
    private static final Gson JSON=new Gson();
    private final WebOriginPolicy origin;
    private final WebSessions sessions;
    private final WebSessions.AccountVerifier verifier;
    record Request(boolean secureTransport, List<String> origins, List<String> cookies, List<String> csrfHeaders,
                   String contentType, byte[] body) { }
    record Result(int status, String json, String setCookie) {
        @Override public String toString() { return "SessionResult[redacted]"; }
    }
    WebSessionApi(WebOriginPolicy origin, WebSessions sessions, WebSessions.AccountVerifier verifier) {
        this.origin=Objects.requireNonNull(origin); this.sessions=Objects.requireNonNull(sessions); this.verifier=Objects.requireNonNull(verifier);
    }
    Result post(boolean logout, Request request) {
        if (request==null || !origin.permits(request.secureTransport(),request.origins())) return denied();
        if (!"application/json".equalsIgnoreCase(request.contentType()) || request.body()==null || request.body().length>MAX_BODY) return bad();
        try { if (!ForumActionApi.parse(request.body()).isEmpty()) return bad(); }
        catch (Exception invalid) { return bad(); }
        String token=WebSessionCookie.extract(request.cookies());
        if (token==null) return denied();
        try {
            if (logout) {
                if (request.csrfHeaders()==null || request.csrfHeaders().size()!=1 || !sessions.revokeWithCsrf(token,request.csrfHeaders().getFirst())) return denied();
                return new Result(200,"{\"ok\":true}",WebSessionCookie.clear());
            }
            var refreshed=sessions.refreshCsrf(token,verifier);
            if (refreshed==null) return denied();
            return new Result(200,JSON.toJson(Map.of("ok",true,"name",refreshed.principal().playerName(),"csrf",refreshed.csrfToken())),null);
        } catch (Exception unavailable) { return new Result(503,"{\"ok\":false}",null); }
    }
    private static Result denied() { return new Result(403,"{\"ok\":false}",null); }
    private static Result bad() { return new Result(400,"{\"ok\":false}",null); }
}
