package ru.cherdakmd.chrdkweb;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Real TLS transport, synthetic identity: still not a production login gate. */
class ForumRateLimitHttpsTest {
    @TempDir Path directory;
    @Test void rateLimitIsReportedThroughHttpsWithoutPublishingExtraTopic() throws Exception {
        var key=directory.resolve("test.p12"); var keys=SecureTransportTest.makeKeys(key);
        var trust=SecureTransportTest.trust((X509Certificate)keys.getCertificate("test"));
        var listener=SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,SecureTransportTest.PASS,"site.example.test",trust);
        try (var store=new CommunityStore(directory.resolve("data")); var sessions=new WebSessions(10,3)) {
            var session=sessions.issue(new WebSessions.Principal(UUID.randomUUID(),"Alice",0,UUID.randomUUID()),Duration.ofHours(1));
            var api=new ForumActionApi(store,new WebOriginPolicy("https://site.example.test"),(token,csrf,operation) -> {
                synchronized(sessions) {
                    var identity=sessions.authenticate(token,p -> true);
                    if (identity==null || !sessions.verifyCsrf(token,csrf)) return null;
                    return operation.apply(new CommunityStore.Identity(identity.accountId(),identity.playerName()));
                }
            });
            try (var server=new ReadOnlyHttpServer(listener,target -> ForumHttp.route(store,target),api,5000,3000)) {
                server.start(); var client=SecureTransportTest.client(trust);
                String body="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Topic\",\"body\":\"Text\"}";
                String request="POST /api/forum/actions HTTP/1.1\r\nHost: site.example.test\r\nOrigin: https://site.example.test\r\n"+
                        "Cookie: "+WebSessionCookie.NAME+"="+session.sessionToken()+"\r\nX-CSRF-Token: "+session.csrfToken()+
                        "\r\nContent-Type: application/json\r\nContent-Length: "+body.getBytes(StandardCharsets.UTF_8).length+"\r\n\r\n"+body;
                for(int i=0;i<5;i++) assertTrue(SecureTransportTest.request(client,server.port(),"site.example.test",request).startsWith("HTTP/1.1 200"));
                String denied=SecureTransportTest.request(client,server.port(),"site.example.test",request);
                assertTrue(denied.startsWith("HTTP/1.1 429 Too Many Requests"));
                assertTrue(denied.contains("{\"ok\":false}"));
                assertEquals(5,com.google.gson.JsonParser.parseString(store.publicJson()).getAsJsonObject().get("totalTopics").getAsInt());
            }
        }
    }
}
