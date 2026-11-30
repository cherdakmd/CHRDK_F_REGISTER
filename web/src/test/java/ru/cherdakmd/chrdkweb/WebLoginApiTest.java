package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Uses a deliberately fake credential gate, never real credentials or production authentication. */
class WebLoginApiTest {
    static final String ORIGIN="https://example.org";
    static WebLoginApi.Request request(String body) throws Exception {
        return new WebLoginApi.Request(true,List.of(ORIGIN),"application/json",body.getBytes(StandardCharsets.UTF_8),InetAddress.getLoopbackAddress());
    }
    static String json(String name,String password,boolean remember) {
        return "{\"name\":\""+name+"\",\"password\":\""+password+"\",\"totp\":\"\",\"remember\":"+remember+"}";
    }
    @Test void validLoginIssuesSecureCookieAndSessionBoundCsrf() throws Exception {
        try (var sessions=new WebSessions(10,4); var admission=new LoginAdmission(2,30,10,20,30,Duration.ofMinutes(1))) {
            var api=new WebLoginApi(new WebOriginPolicy(ORIGIN),admission,(name,password,totp,peer,ttl) -> {
                if (!name.equals("Alice") || !password.equals("test-pass") || totp!=null) return null;
                return sessions.issue(new WebSessions.Principal(UUID.randomUUID(),"Alice",0,UUID.randomUUID()),ttl);
            },Duration.ofHours(1),Duration.ofDays(7));
            var response=api.post(request(json("Alice","test-pass",false)));
            assertEquals(200,response.status());
            assertTrue(response.setCookie().startsWith(WebSessionCookie.NAME+"="));
            assertTrue(response.setCookie().contains("; Path=/; Secure; HttpOnly; SameSite=Strict"));
            assertFalse(response.setCookie().contains("Max-Age"));
            String token=WebSessionCookie.extract(List.of(response.setCookie().split(";",2)[0]));
            String csrf=JsonParser.parseString(response.json()).getAsJsonObject().get("csrf").getAsString();
            assertNotNull(token); assertTrue(sessions.verifyCsrf(token,csrf));
            assertFalse(response.json().contains(token)); assertFalse(response.toString().contains(token));
            var remembered=api.post(request(json("Alice","test-pass",true)));
            assertEquals(200,remembered.status()); assertTrue(remembered.setCookie().contains("Max-Age=604800"));
            var wrong=api.post(request(json("Alice","wrong",false)));
            var unknown=api.post(request(json("Bob","wrong",false)));
            assertEquals(403,wrong.status()); assertEquals(wrong.json(),unknown.json()); assertNull(wrong.setCookie()); assertNull(unknown.setCookie());
        }
    }
    @Test void strictInputAndOriginRejectBeforeCallingGate() throws Exception {
        try (var admission=new LoginAdmission(2,30,10,20,30,Duration.ofMinutes(1))) {
            var calls=new AtomicInteger();
            var api=new WebLoginApi(new WebOriginPolicy(ORIGIN),admission,(name,password,totp,peer,ttl) -> { calls.incrementAndGet(); return null; },Duration.ofHours(1),Duration.ofDays(1));
            String body=json("Alice","test-pass",false);
            assertEquals(403,api.post(new WebLoginApi.Request(false,List.of(ORIGIN),"application/json",body.getBytes(StandardCharsets.UTF_8),InetAddress.getLoopbackAddress())).status());
            assertEquals(403,api.post(new WebLoginApi.Request(true,List.of("https://evil.test"),"application/json",body.getBytes(StandardCharsets.UTF_8),InetAddress.getLoopbackAddress())).status());
            assertEquals(403,api.post(new WebLoginApi.Request(true,List.of(ORIGIN,ORIGIN),"application/json",body.getBytes(StandardCharsets.UTF_8),InetAddress.getLoopbackAddress())).status());
            assertEquals(400,api.post(new WebLoginApi.Request(true,List.of(ORIGIN),"text/plain",body.getBytes(StandardCharsets.UTF_8),InetAddress.getLoopbackAddress())).status());
            for (String invalid: List.of("{}", "[]", body.substring(0,body.length()-1)+",\"name\":\"Bob\"}",
                    body.substring(0,body.length()-1)+",\"moderator\":true}", body.replace("false","\"true\""),
                    body.replace("\"totp\":\"\"","\"totp\":\"abc\""), body+"{}", " ".repeat(4097)))
                assertEquals(400,api.post(request(invalid)).status());
            assertEquals(400,api.post(new WebLoginApi.Request(true,List.of(ORIGIN),"application/json",new byte[]{(byte)0xc3,0x28},InetAddress.getLoopbackAddress())).status());
            assertEquals(0,calls.get());
        }
    }
    @Test void admissionAndGateErrorsFailClosedWithoutLeakingSecrets() throws Exception {
        try (var admission=new LoginAdmission(1,10,1,10,10,Duration.ofMinutes(1))) {
            var api=new WebLoginApi(new WebOriginPolicy(ORIGIN),admission,(name,password,totp,peer,ttl) -> { throw new IllegalStateException("secret detail"); },Duration.ofHours(1),Duration.ofDays(1));
            var first=api.post(request(json("Alice","private-password",false)));
            assertEquals(503,first.status()); assertNull(first.setCookie()); assertFalse(first.json().contains("secret"));
            var second=api.post(request(json("alice","private-password",false)));
            assertEquals(403,second.status()); assertNull(second.setCookie());
        }
    }
}
