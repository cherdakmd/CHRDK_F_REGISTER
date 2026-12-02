package ru.cherdakmd.chrdkweb;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Opt-in adapter only; no production Core gate or WebPlugin registration exists. */
final class SeparateWebsiteBindingApi {
    static final int MAX_BODY=4096;
    private final WebOriginPolicy origin;
    private final LoginAdmission admission;
    private final BindingGate gate;
    @FunctionalInterface interface BindingGate { boolean bind(String name,String code,String password,InetAddress peer) throws Exception; }
    record Request(boolean secureTransport,List<String> origins,String contentType,byte[] body,InetAddress peer) {
        @Override public String toString() { return "BindingRequest[redacted]"; }
    }
    record Result(int status,String json) { }
    SeparateWebsiteBindingApi(WebOriginPolicy origin,LoginAdmission admission,BindingGate gate) {
        this.origin=Objects.requireNonNull(origin); this.admission=Objects.requireNonNull(admission); this.gate=Objects.requireNonNull(gate);
    }
    Result post(Request request) {
        if (request==null || !origin.permits(request.secureTransport(),request.origins())) return denied();
        if (!"application/json".equalsIgnoreCase(request.contentType()) || request.body()==null || request.body().length>MAX_BODY)
            return bad();
        Map<String,Object> fields;
        try { fields=ForumActionApi.parse(request.body()); } catch (Exception invalid) { return bad(); }
        if (!fields.keySet().equals(Set.of("name","code","password")) || !(fields.get("name") instanceof String name)
                || !(fields.get("code") instanceof String code) || !(fields.get("password") instanceof String password)
                || !name.matches("[A-Za-z0-9_]{1,16}") || !code.matches("[A-Za-z0-9_-]{32}")
                || password.length()<12 || password.length()>128) return bad();
        try (var permit=admission.acquire(name,request.peer())) {
            if (permit==null || !gate.bind(name,code,password,request.peer())) return denied();
            return new Result(200,"{\"ok\":true}"); // Binding does not create a session.
        } catch (Exception unavailable) { return new Result(503,"{\"ok\":false}"); }
    }
    private static Result bad() { return new Result(400,"{\"ok\":false}"); }
    private static Result denied() { return new Result(403,"{\"ok\":false}"); }
}
