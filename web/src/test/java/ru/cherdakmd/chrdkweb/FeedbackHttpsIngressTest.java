package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Real TLS and persistence; sessions and moderator role here are synthetic. */
class FeedbackHttpsIngressTest {
    @TempDir Path directory;
    private static final String ORIGIN="https://site.example.test";
    private static String request(WebSessions.Issued session,String body) {
        return "POST /api/feedback/actions HTTP/1.1\r\nHost: site.example.test\r\nOrigin: "+ORIGIN+"\r\n"+
                "Cookie: "+WebSessionCookie.NAME+"="+session.sessionToken()+"\r\nX-CSRF-Token: "+session.csrfToken()+
                "\r\nContent-Type: application/json\r\nContent-Length: "+body.getBytes(StandardCharsets.UTF_8).length+"\r\n\r\n"+body;
    }
    private static String body(String response) { return response.substring(response.indexOf("\r\n\r\n")+4); }
    @Test void privateAppealAndStaffReplyOverTlsEnforceSessionAndRole() throws Exception {
        var key=directory.resolve("test.p12"); var keys=SecureTransportTest.makeKeys(key);
        var trust=SecureTransportTest.trust((X509Certificate)keys.getCertificate("test"));
        var listener=SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,SecureTransportTest.PASS,"site.example.test",trust);
        UUID aliceId=UUID.randomUUID(), bobId=UUID.randomUUID(), staffId=UUID.randomUUID(), epoch=UUID.randomUUID();
        var staffAllowed=new AtomicBoolean(true);
        try (var store=new CommunityStore(directory.resolve("data")); var sessions=new WebSessions(10,2);
             var admission=new LoginAdmission(2,30,10,20,30,Duration.ofMinutes(1))) {
            var alice=sessions.issue(new WebSessions.Principal(aliceId,"Alice",0,epoch),Duration.ofHours(1));
            var bob=sessions.issue(new WebSessions.Principal(bobId,"Bob",0,epoch),Duration.ofHours(1));
            var staff=sessions.issue(new WebSessions.Principal(staffId,"Mod",0,epoch),Duration.ofHours(1));
            var policy=new WebOriginPolicy(ORIGIN);
            // Test-only fences. In production these must be serialized with real Core and role revocation.
            var feedback=new FeedbackActionApi(store,policy,(token,csrf,operation) -> {
                synchronized(sessions) {
                    var player=sessions.authenticate(token,p -> true);
                    if (player==null || !sessions.verifyCsrf(token,csrf)) return null;
                    return operation.apply(new CommunityStore.Actor(new CommunityStore.Identity(player.accountId(),player.playerName()),
                            player.accountId().equals(staffId) && staffAllowed.get()));
                }
            });
            var forum=new ForumActionApi(store,policy,(token,csrf,operation) -> null);
            var login=new WebLoginApi(policy,admission,(name,password,totp,peer,ttl) -> null,Duration.ofHours(1),Duration.ofDays(1));
            var sessionApi=new WebSessionApi(policy,sessions,p -> true);
            try (var server=new ReadOnlyHttpServer(listener,target -> ForumHttp.route(store,target),forum,login,sessionApi,feedback,5000,3000)) {
                server.start(); var client=SecureTransportTest.client(trust);
                java.util.function.Function<String,String> send=raw -> {
                    try { return SecureTransportTest.request(client,server.port(),"site.example.test",raw); }
                    catch(Exception error) { throw new RuntimeException(error); }
                };
                String create="{\"action\":\"create\",\"body\":\"Private appeal\"}";
                String created=send.apply(request(alice,create));
                assertTrue(created.startsWith("HTTP/1.1 200")); assertTrue(created.contains("Cache-Control: no-store"));
                String id=JsonParser.parseString(body(created)).getAsJsonObject().get("id").getAsString();
                String list="{\"action\":\"list\"}";
                assertTrue(send.apply(request(alice,list)).contains("Private appeal"));
                assertFalse(send.apply(request(bob,list)).contains("Private appeal"));
                assertTrue(send.apply(request(staff,list)).contains("Private appeal"));
                String reply="{\"action\":\"reply\",\"ticketId\":\""+id+"\",\"body\":\"Staff answer\"}";
                assertTrue(send.apply(request(bob,reply)).startsWith("HTTP/1.1 403"));
                assertTrue(send.apply(request(staff,reply)).startsWith("HTTP/1.1 200"));
                assertTrue(send.apply(request(alice,list)).contains("Staff answer"));
                staffAllowed.set(false);
                assertFalse(send.apply(request(staff,list)).contains("Private appeal"));
                assertTrue(send.apply(request(staff,reply)).startsWith("HTTP/1.1 403"));
                assertTrue(send.apply(request(alice,list).replace(ORIGIN,"https://evil.test")).startsWith("HTTP/1.1 403"));
                assertTrue(send.apply(request(alice,list).replace(alice.csrfToken(),"x".repeat(43))).startsWith("HTTP/1.1 403"));
                assertFalse(store.publicJson().contains("Private appeal"));
                sessions.revoke(alice.sessionToken());
                assertTrue(send.apply(request(alice,list)).startsWith("HTTP/1.1 403"));
            }
        }
        try (var reopened=new CommunityStore(directory.resolve("data"))) {
            String own=reopened.ticketsJson(new CommunityStore.Actor(new CommunityStore.Identity(aliceId,"Alice"),false));
            assertTrue(own.contains("Private appeal")); assertTrue(own.contains("Staff answer"));
            assertFalse(reopened.ticketsJson(new CommunityStore.Actor(new CommunityStore.Identity(bobId,"Bob"),false)).contains("Private appeal"));
        }
    }
}
