package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises the product parser and real TLS; the identity fence remains synthetic. */
class ForumHttpsIngressTest {
    @TempDir Path directory;
    static final String ORIGIN="https://site.example.test";
    static final String BODY="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"A topic\",\"body\":\"Text\"}";
    static String request(String body, String headers) {
        return "POST /api/forum/actions HTTP/1.1\r\nHost: site.example.test\r\n"+headers+
                "Content-Length: "+body.getBytes(StandardCharsets.UTF_8).length+"\r\n\r\n"+body;
    }
    @Test void tlsIngressToSessionsAndFileStoreRejectsMalformedAndUnauthorizedRequests() throws Exception {
        var key=directory.resolve("test.p12"); var keys=SecureTransportTest.makeKeys(key);
        var trust=SecureTransportTest.trust((X509Certificate)keys.getCertificate("test"));
        var listener=SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,SecureTransportTest.PASS,"site.example.test",trust);
        UUID id=UUID.randomUUID();
        try (var store=new CommunityStore(directory.resolve("data")); var sessions=new WebSessions(10,3)) {
            var alice=sessions.issue(new WebSessions.Principal(id,"Alice",0,UUID.randomUUID()),Duration.ofHours(1));
            // Test-only fence; it does not authenticate real Core accounts or protect production.
            var actions=new ForumActionApi(store,new WebOriginPolicy(ORIGIN),(token,csrf,operation) -> {
                synchronized(sessions) {
                    var principal=sessions.authenticate(token,p -> true);
                    if (principal==null || !sessions.verifyCsrf(token,csrf)) return null;
                    return operation.apply(new CommunityStore.Identity(principal.accountId(),principal.playerName()));
                }
            });
            try (var server=new ReadOnlyHttpServer(listener,target -> ForumHttp.route(store,target),actions,5000,3000)) {
                server.start(); var client=SecureTransportTest.client(trust);
                String common="Origin: "+ORIGIN+"\r\nCookie: "+WebSessionCookie.NAME+"="+alice.sessionToken()+
                        "\r\nX-CSRF-Token: "+alice.csrfToken()+"\r\nContent-Type: application/json\r\n";
                java.util.function.Function<String,String> send=raw -> {
                    try { return SecureTransportTest.request(client,server.port(),"site.example.test",raw); }
                    catch(Exception e) { throw new RuntimeException(e); }
                };
                assertTrue(send.apply(request(BODY,common)).startsWith("HTTP/1.1 200"));
                assertTrue(store.publicJson().contains("A topic"));
                assertTrue(send.apply(request(BODY,common.replace(ORIGIN,"https://evil.test"))).startsWith("HTTP/1.1 403"));
                assertTrue(send.apply(request(BODY,common.replace(alice.csrfToken(),"x".repeat(43)))).startsWith("HTTP/1.1 403"));
                assertTrue(send.apply(request(BODY,common+"Origin: "+ORIGIN+"\r\n")).startsWith("HTTP/1.1 400"));
                assertTrue(send.apply(request(BODY,common+"Content-Length: 1\r\n")).startsWith("HTTP/1.1 400"));
                assertTrue(send.apply(request(BODY,common+"Transfer-Encoding: chunked\r\n")).startsWith("HTTP/1.1 400"));
                assertTrue(send.apply(request(BODY,common+"Content-Encoding: gzip\r\n")).startsWith("HTTP/1.1 400"));
                assertTrue(send.apply(request(BODY,common+"Expect: 100-continue\r\n")).startsWith("HTTP/1.1 400"));
                assertTrue(send.apply(request(BODY,common).replace("Content-Length: ","Content-Length: 0")).startsWith("HTTP/1.1 400"));
                assertTrue(send.apply("POST /api/forum/actions HTTP/1.1\r\nHost: site.example.test\r\n"+common+"Content-Length: 24001\r\n\r\n").startsWith("HTTP/1.1 400"));
                assertTrue(send.apply(request(BODY,common).replace("/api/forum/actions ","/api/forum/actions?x=1 ")).startsWith("HTTP/1.1 405"));
                assertTrue(send.apply(request(BODY,common+"X-Problem: value\nInjected: x\r\n")).startsWith("HTTP/1.1 400"));
                assertTrue(send.apply("GET /api/forum HTTP/1.1\r\nHost: site.example.test\r\n\r\n").contains("A topic"));
                sessions.revoke(alice.sessionToken());
                assertTrue(send.apply(request(BODY,common)).startsWith("HTTP/1.1 403"));
                assertEquals(1,JsonParser.parseString(store.publicJson()).getAsJsonObject().get("totalTopics").getAsInt());
                try (var raw=new Socket(InetAddress.getLoopbackAddress(),server.port())) {
                    raw.setSoTimeout(4000); raw.getOutputStream().write(request(BODY,common).getBytes(StandardCharsets.US_ASCII));
                    try { int first=raw.getInputStream().read(); assertTrue(first==-1 || first==0x15); }
                    catch(java.net.SocketException reset) { /* TLS refusal may reset. */ }
                }
            }
        }
        try (var restored=new CommunityStore(directory.resolve("data"))) {
            assertEquals(1,JsonParser.parseString(restored.publicJson()).getAsJsonObject().get("totalTopics").getAsInt());
        }
    }
}
