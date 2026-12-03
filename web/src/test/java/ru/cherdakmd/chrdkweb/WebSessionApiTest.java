package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WebSessionApiTest {
    static final String ORIGIN="https://example.org";
    static WebSessionApi.Request req(WebSessions.Issued session,String csrf) {
        return new WebSessionApi.Request(true,List.of(ORIGIN),List.of(WebSessionCookie.NAME+"="+session.sessionToken()),
                csrf==null ? List.of() : List.of(csrf),"application/json","{}".getBytes(StandardCharsets.UTF_8));
    }
    @Test void refreshRestoresCsrfAndLogoutRevokesAndClearsCookie() {
        try(var sessions=new WebSessions(3,3)) {
            var principal=new WebSessions.Principal(UUID.randomUUID(),"Alice",1,UUID.randomUUID());
            var issued=sessions.issue(principal,Duration.ofHours(1));
            var api=new WebSessionApi(new WebOriginPolicy(ORIGIN),sessions,p -> p.equals(principal));
            var refresh=api.post(false,req(issued,null));
            assertEquals(200,refresh.status()); assertNull(refresh.setCookie());
            var body=JsonParser.parseString(refresh.json()).getAsJsonObject();
            assertEquals("Alice",body.get("name").getAsString());
            String newCsrf=body.get("csrf").getAsString();
            assertTrue(sessions.verifyCsrf(issued.sessionToken(),newCsrf));
            assertTrue(sessions.verifyCsrf(issued.sessionToken(),issued.csrfToken()));
            assertFalse(refresh.toString().contains(newCsrf));
            assertEquals(403,api.post(true,req(issued,"x".repeat(43))).status());
            assertNotNull(sessions.authenticate(issued.sessionToken(),p -> true));
            var logout=api.post(true,req(issued,newCsrf));
            assertEquals(200,logout.status()); assertEquals(WebSessionCookie.clear(),logout.setCookie());
            assertNull(sessions.authenticate(issued.sessionToken(),p -> true));
            assertEquals(403,api.post(false,req(issued,null)).status());
        }
    }
    @Test void refusesInvalidOriginBodyOrUnverifiedAccount() {
        try(var sessions=new WebSessions(3,3)) {
            var principal=new WebSessions.Principal(UUID.randomUUID(),"Alice",1,UUID.randomUUID());
            var issued=sessions.issue(principal,Duration.ofHours(1));
            var api=new WebSessionApi(new WebOriginPolicy(ORIGIN),sessions,p -> false);
            assertEquals(403,api.post(false,req(issued,null)).status());
            assertEquals(403,api.post(false,new WebSessionApi.Request(false,List.of(ORIGIN),List.of(),List.of(),"application/json",new byte[]{'{','}'})).status());
            assertEquals(403,api.post(false,new WebSessionApi.Request(true,List.of("https://evil.test"),List.of(),List.of(),"application/json",new byte[]{'{','}'})).status());
            assertEquals(400,api.post(false,new WebSessionApi.Request(true,List.of(ORIGIN),List.of(),List.of(),"application/json","{\"x\":1}".getBytes(StandardCharsets.UTF_8))).status());
            assertEquals(400,api.post(false,new WebSessionApi.Request(true,List.of(ORIGIN),List.of(),List.of(),"text/plain",new byte[]{'{','}'})).status());
            assertEquals(403,api.post(true,req(issued,null)).status());
            assertNull(sessions.authenticate(issued.sessionToken(),p -> true));
        }
    }
    @Test void temporaryIoFailureReturns503WithoutClearingOrRevokingCookie() {
        try (var sessions=new WebSessions(3,3)) {
            var principal=new WebSessions.Principal(UUID.randomUUID(),"Alice",1,UUID.randomUUID());
            var busy=new java.util.concurrent.atomic.AtomicBoolean(true);
            var issued=sessions.issueBound(principal,Duration.ofHours(1),p -> {
                if (busy.get()) throw new java.io.UncheckedIOException(new java.io.IOException("private diagnostic"));
                return true;
            });
            var api=new WebSessionApi(new WebOriginPolicy(ORIGIN),sessions,p -> true);
            var failure=api.post(false,req(issued,null));
            assertEquals(503,failure.status()); assertNull(failure.setCookie());
            assertEquals("{\"ok\":false}",failure.json()); assertFalse(failure.json().contains("private diagnostic"));
            busy.set(false); assertEquals(200,api.post(false,req(issued,null)).status());
        }
    }

}
