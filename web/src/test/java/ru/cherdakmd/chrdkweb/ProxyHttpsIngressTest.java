package ru.cherdakmd.chrdkweb;

import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Mutual TLS and forwarded IP are exercised only on a disposable loopback listener. */
class ProxyHttpsIngressTest {
    @TempDir Path dir;
    private static SSLContext client(KeyStore serverTrust,KeyStore clientKeys) throws Exception {
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(serverTrust);
        KeyManagerFactory km=null;
        if (clientKeys!=null) { km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()); km.init(clientKeys,SecureTransportTest.PASS); }
        var context=SSLContext.getInstance("TLS"); context.init(km==null ? null : km.getKeyManagers(),tm.getTrustManagers(),null); return context;
    }
    private static String send(SSLContext context,int port,String headers) throws Exception {
        String body="{\"name\":\"Alice\",\"password\":\"fake\",\"totp\":\"\",\"remember\":false}";
        String request="POST /api/auth/login HTTP/1.1\r\nHost: site.example.test\r\nOrigin: https://site.example.test\r\nContent-Type: application/json\r\n"+headers+
                "Content-Length: "+body.getBytes(StandardCharsets.UTF_8).length+"\r\n\r\n"+body;
        try (var raw=new Socket(InetAddress.getLoopbackAddress(),port);
             var socket=(SSLSocket)context.getSocketFactory().createSocket(raw,"site.example.test",port,true)) {
            socket.setSoTimeout(5000); var options=socket.getSSLParameters(); options.setEndpointIdentificationAlgorithm("HTTPS"); socket.setSSLParameters(options);
            socket.startHandshake(); socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            return new String(socket.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        }
    }
    private static String sendGet(SSLContext context,int port,String headers) throws Exception {
        String request="GET /api/news HTTP/1.1\r\nHost: site.example.test\r\n"+headers+"\r\n";
        try (var raw=new Socket(InetAddress.getLoopbackAddress(),port);
             var socket=(SSLSocket)context.getSocketFactory().createSocket(raw,"site.example.test",port,true)) {
            socket.setSoTimeout(5000); var options=socket.getSSLParameters(); options.setEndpointIdentificationAlgorithm("HTTPS"); socket.setSSLParameters(options);
            socket.startHandshake(); socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            return new String(socket.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        }
    }
    @Test void onlyPinnedProxyCanPassOneNumericVisitorAddressToLogin() throws Exception {
        var serverKey=dir.resolve("server.p12"); var serverKeys=SecureTransportTest.makeKeys(serverKey);
        var proxyKeys=SecureTransportTest.makeKeys(dir.resolve("proxy.p12"));
        var attackerKeys=SecureTransportTest.makeKeys(dir.resolve("attacker.p12"));
        var trust=SecureTransportTest.trust((X509Certificate)serverKeys.getCertificate("test"));
        var proxy=(X509Certificate)proxyKeys.getCertificate("test");
        var listener=SecureTransport.bindProxyTest(InetAddress.getLoopbackAddress(),0,serverKey,SecureTransportTest.PASS,"site.example.test",trust,proxy);
        assertTrue(listener.getNeedClientAuth());
        var seen=new AtomicReference<InetAddress>();
        try (var sessions=new WebSessions(10,4); var admission=new LoginAdmission(2,100,5,20,100,Duration.ofMinutes(10));
             var server=new ReadOnlyHttpServer(listener,path -> path.equals("/api/news") ? new ReadOnlyHttpServer.Response(200,"application/json", "{}".getBytes(StandardCharsets.UTF_8)) : null,null,
                new WebLoginApi(new WebOriginPolicy("https://site.example.test"),admission,(name,password,totp,peer,ttl) -> {
                    seen.set(peer); return sessions.issue(new WebSessions.Principal(UUID.randomUUID(),"Alice",0,UUID.randomUUID()),ttl);
                },Duration.ofHours(1),Duration.ofDays(1)),null,null,proxy,5000,3000)) {
            server.start(); int port=server.port();
            var good=client(trust,proxyKeys);
            assertTrue(sendGet(good,port,"X-Chrdk-Client-IP: 203.0.113.24\r\n").startsWith("HTTP/1.1 200"));
            assertTrue(sendGet(good,port,"").startsWith("HTTP/1.1 403"));
            assertTrue(sendGet(good,port,"X-Chrdk-Client-IP: localhost\r\n").startsWith("HTTP/1.1 403"));
            assertThrows(Exception.class,() -> sendGet(client(trust,null),port,"X-Chrdk-Client-IP: 203.0.113.24\r\n"));
            assertTrue(send(good,port,"X-Chrdk-Client-IP: 203.0.113.24\r\nX-Forwarded-For: 192.0.2.77\r\n").startsWith("HTTP/1.1 200"));
            assertEquals("203.0.113.24",seen.get().getHostAddress());
            assertTrue(send(good,port,"X-Chrdk-Client-IP: 2001:db8::1\r\n").startsWith("HTTP/1.1 200"));
            assertEquals(InetAddress.getByName("2001:db8::1"),seen.get());
            assertTrue(send(good,port,"").startsWith("HTTP/1.1 403"));
            assertTrue(send(good,port,"X-Chrdk-Client-IP: 010.0.0.1\r\n").startsWith("HTTP/1.1 403"));
            assertTrue(send(good,port,"X-Chrdk-Client-IP: localhost\r\n").startsWith("HTTP/1.1 403"));
            assertTrue(send(good,port,"X-Chrdk-Client-IP: 203.0.113.1\r\nX-Chrdk-Client-IP: 203.0.113.2\r\n").startsWith("HTTP/1.1 400"));
            assertThrows(Exception.class,() -> send(client(trust,null),port,"X-Chrdk-Client-IP: 203.0.113.24\r\n"));
            assertThrows(Exception.class,() -> send(client(trust,attackerKeys),port,"X-Chrdk-Client-IP: 203.0.113.24\r\n"));
        }
        assertThrows(Exception.class,() -> SecureTransport.bindProxyTest(InetAddress.getByName("0.0.0.0"),0,serverKey,SecureTransportTest.PASS,"site.example.test",trust,proxy));
    }
}
