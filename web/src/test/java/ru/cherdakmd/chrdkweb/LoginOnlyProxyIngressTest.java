package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.UUID;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Only synthetic credentials; this does not enable WebPlugin or prove production Core security. */
class LoginOnlyProxyIngressTest {
    @TempDir Path dir;
    private static SSLContext client(KeyStore trust,KeyStore keys) throws Exception {
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
        KeyManagerFactory km=null;
        if(keys!=null) { km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()); km.init(keys,SecureTransportTest.PASS); }
        var ctx=SSLContext.getInstance("TLS"); ctx.init(km==null?null:km.getKeyManagers(),tm.getTrustManagers(),null); return ctx;
    }
    private static String request(SSLContext context,int port,String method,String path,String headers,String body) throws Exception {
        String request=method+" "+path+" HTTP/1.1\r\nHost: site.example.test\r\nOrigin: https://site.example.test\r\n"
                +"Content-Type: application/json\r\nX-Chrdk-Client-IP: 203.0.113.8\r\n"+headers
                +"Content-Length: "+body.getBytes(StandardCharsets.UTF_8).length+"\r\n\r\n"+body;
        try(var raw=new Socket(InetAddress.getLoopbackAddress(),port);
            var socket=(SSLSocket)context.getSocketFactory().createSocket(raw,"site.example.test",port,true)) {
            socket.setSoTimeout(5000); var options=socket.getSSLParameters(); options.setEndpointIdentificationAlgorithm("HTTPS"); socket.setSSLParameters(options);
            socket.startHandshake(); socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            return new String(socket.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        }
    }
    private static String header(String response,String name) {
        return response.lines().filter(line -> line.startsWith(name+": ")).map(line -> line.substring(name.length()+2)).findFirst().orElseThrow();
    }
    private static String json(String response,String field) {
        return JsonParser.parseString(response.substring(response.indexOf("\r\n\r\n")+4)).getAsJsonObject().get(field).getAsString();
    }
    @Test void bindingRouteRequiresOptInAndPinnedProxyWithoutIssuingCookie() throws Exception {
        var keyPath=dir.resolve("server-bind.p12"); var serverKeys=SecureTransportTest.makeKeys(keyPath);
        var proxyKeys=SecureTransportTest.makeKeys(dir.resolve("proxy-bind.p12"));
        var otherKeys=SecureTransportTest.makeKeys(dir.resolve("other-bind.p12"));
        var trust=SecureTransportTest.trust((X509Certificate)serverKeys.getCertificate("test"));
        var proxy=(X509Certificate)proxyKeys.getCertificate("test");
        var listener=SecureTransport.bindProxyTest(InetAddress.getLoopbackAddress(),0,keyPath,SecureTransportTest.PASS,"site.example.test",trust,proxy);
        var policy=new WebOriginPolicy("https://site.example.test");
        var consumed=new java.util.concurrent.atomic.AtomicBoolean(); var peer=new java.util.concurrent.atomic.AtomicReference<InetAddress>();
        try(var sessions=new WebSessions(10,4); var admission=new LoginAdmission(2,100,5,20,100,Duration.ofMinutes(10));
            var bindAdmission=new LoginAdmission(2,100,5,20,100,Duration.ofMinutes(10));
            var server=new ReadOnlyHttpServer(listener,path -> null,
                    new WebLoginApi(policy,admission,(name,password,totp,client,ttl) -> null,Duration.ofHours(1),Duration.ofHours(1)),
                    new WebSessionApi(policy,sessions,p -> true),
                    new SeparateWebsiteBindingApi(policy,bindAdmission,(name,code,password,client) -> {
                        peer.set(client);
                        return name.equals("Alice") && code.equals("A".repeat(32)) && password.equals("synthetic-site-password")
                                && consumed.compareAndSet(false,true);
                    }),proxy,5000,3000)) {
            server.start(); int port=server.port(); var good=client(trust,proxyKeys);
            String body="{\"name\":\"Alice\",\"code\":\""+"A".repeat(32)+"\",\"password\":\"synthetic-site-password\"}";
            assertThrows(Exception.class,() -> request(client(trust,null),port,"POST","/api/auth/bind","",body));
            assertThrows(Exception.class,() -> request(client(trust,otherKeys),port,"POST","/api/auth/bind","",body));
            assertFalse(consumed.get());
            var bound=request(good,port,"POST","/api/auth/bind","",body);
            assertTrue(bound.startsWith("HTTP/1.1 200"),bound);
            assertFalse(bound.toLowerCase(java.util.Locale.ROOT).contains("set-cookie:"));
            assertFalse(bound.contains("synthetic-site-password"));
            assertEquals("203.0.113.8",peer.get().getHostAddress());
            assertTrue(request(good,port,"POST","/api/auth/bind","",body).startsWith("HTTP/1.1 403"));
            assertTrue(request(good,port,"POST","/api/forum/actions","","{}").startsWith("HTTP/1.1 405"));
            assertTrue(request(good,port,"POST","/api/feedback/actions","","{}").startsWith("HTTP/1.1 405"));
        }
    }
    @Test void loginSessionAndLogoutWorkWithoutEnablingAnyForumOrFeedbackWrite() throws Exception {
        var keyPath=dir.resolve("server.p12"); var serverKeys=SecureTransportTest.makeKeys(keyPath);
        var proxyKeys=SecureTransportTest.makeKeys(dir.resolve("proxy.p12"));
        var otherKeys=SecureTransportTest.makeKeys(dir.resolve("other.p12"));
        var trust=SecureTransportTest.trust((X509Certificate)serverKeys.getCertificate("test"));
        var proxy=(X509Certificate)proxyKeys.getCertificate("test");
        var listener=SecureTransport.bindProxyTest(InetAddress.getLoopbackAddress(),0,keyPath,SecureTransportTest.PASS,"site.example.test",trust,proxy);
        var policy=new WebOriginPolicy("https://site.example.test");
        try(var sessions=new WebSessions(10,4); var admission=new LoginAdmission(2,100,5,20,100,Duration.ofMinutes(10));
            var server=new ReadOnlyHttpServer(listener,path -> path.equals("/api/news")
                        ? new ReadOnlyHttpServer.Response(200,"application/json","{}".getBytes(StandardCharsets.UTF_8)) : null,
                    new WebLoginApi(policy,admission,(name,password,totp,peer,ttl) -> {
                        if (!name.equals("Alice") || !password.equals("synthetic")) return null;
                        return sessions.issue(new WebSessions.Principal(UUID.randomUUID(),"Alice",0,UUID.randomUUID()),ttl);
                    },Duration.ofHours(1),Duration.ofHours(1)),
                    new WebSessionApi(policy,sessions,p -> true),proxy,5000,3000)) {
            server.start(); int port=server.port(); var good=client(trust,proxyKeys);
            String body="{\"name\":\"Alice\",\"password\":\"synthetic\",\"totp\":\"\",\"remember\":false}";
            String login=request(good,port,"POST","/api/auth/login","",body);
            assertTrue(login.startsWith("HTTP/1.1 200"),login);
            String cookie=header(login,"Set-Cookie").split(";",2)[0], csrf=json(login,"csrf");
            String who=request(good,port,"POST","/api/auth/session","Cookie: "+cookie+"\r\n","{}");
            assertTrue(who.startsWith("HTTP/1.1 200"),who); assertEquals("Alice",json(who,"name"));
            assertTrue(request(good,port,"POST","/api/auth/bind","","{}").startsWith("HTTP/1.1 405"));
            assertTrue(request(good,port,"POST","/api/forum/actions","Cookie: "+cookie+"\r\nX-CSRF-Token: "+csrf+"\r\n","{}").startsWith("HTTP/1.1 405"));
            assertTrue(request(good,port,"POST","/api/feedback/actions","Cookie: "+cookie+"\r\nX-CSRF-Token: "+csrf+"\r\n","{}").startsWith("HTTP/1.1 405"));
            assertTrue(request(good,port,"POST","/api/auth/logout","Cookie: "+cookie+"\r\n","{}").startsWith("HTTP/1.1 403"));
            assertTrue(request(good,port,"POST","/api/auth/logout","Cookie: "+cookie+"\r\nX-CSRF-Token: "+csrf+"\r\n","{}").startsWith("HTTP/1.1 200"));
            assertTrue(request(good,port,"POST","/api/auth/session","Cookie: "+cookie+"\r\n","{}").startsWith("HTTP/1.1 403"));
            assertThrows(Exception.class,() -> request(client(trust,null),port,"POST","/api/auth/login","",body));
            assertThrows(Exception.class,() -> request(client(trust,otherKeys),port,"POST","/api/auth/login","",body));
        }
    }
}
