package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.WebCoreTestBridge;
import static org.junit.jupiter.api.Assertions.*;

/** Isolated HTTPS/Core exercise. Neither the fixture nor its blocking fence is production. */
class AppealHttpsCoreIntegrationTest {
    @TempDir Path root;
    private static final String HOST="site.example.test", ORIGIN="https://site.example.test", SECRET="JBSWY3DPEHPK3PXP";
    private static final char[] PASS="unit-test-pass".toCharArray();
    private static final long NOW=1_800_000_000_000L;

    private record Cookie(String value,String csrf) { }
    private static String body(String response) { return response.substring(response.indexOf("\r\n\r\n")+4); }
    private static String raw(String path,String json,Cookie cookie) {
        byte[] data=json.getBytes(StandardCharsets.UTF_8);
        return "POST "+path+" HTTP/1.1\r\nHost: "+HOST+"\r\nOrigin: "+ORIGIN+"\r\nContent-Type: application/json\r\n"+
                (cookie==null ? "" : "Cookie: "+cookie.value()+"\r\nX-CSRF-Token: "+cookie.csrf()+"\r\n")+
                "Content-Length: "+data.length+"\r\n\r\n"+json;
    }
    private static Cookie cookie(String response) {
        var csrf=JsonParser.parseString(body(response)).getAsJsonObject().get("csrf").getAsString();
        for (String line:response.split("\r\n"))
            if (line.startsWith("Set-Cookie: ")) return new Cookie(line.substring("Set-Cookie: ".length()).split(";",2)[0],csrf);
        throw new AssertionError("Missing cookie");
    }
    private static String login(String password,String code) {
        return "{\"name\":\"Alice\",\"password\":\""+password+"\",\"totp\":\""+code+"\",\"remember\":false}";
    }
    private static KeyStore keys(Path file) throws Exception {
        String tool=Path.of(System.getProperty("java.home"),"bin","keytool").toString();
        var process=new ProcessBuilder(tool,"-genkeypair","-alias","test","-keyalg","RSA","-keysize","2048",
                "-validity","3","-dname","CN="+HOST,"-ext","SAN=dns:"+HOST,"-storetype","PKCS12",
                "-keystore",file.toString(),"-storepass",new String(PASS),"-keypass",new String(PASS),"-noprompt")
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(30,TimeUnit.SECONDS));
        assertEquals(0,process.exitValue(),new String(process.getInputStream().readAllBytes(),StandardCharsets.UTF_8));
        try { Files.setPosixFilePermissions(file,PosixFilePermissions.fromString("rw-------")); } catch (UnsupportedOperationException ignored) { }
        var keys=KeyStore.getInstance("PKCS12"); try (var in=Files.newInputStream(file)) { keys.load(in,PASS); } return keys;
    }
    private static String send(SSLContext context,int port,String request) throws Exception {
        var raw=new Socket(InetAddress.getLoopbackAddress(),port);
        try (var socket=(SSLSocket)context.getSocketFactory().createSocket(raw,HOST,port,true)) {
            socket.setSoTimeout(5000); var options=socket.getSSLParameters(); options.setEndpointIdentificationAlgorithm("HTTPS"); socket.setSSLParameters(options);
            socket.startHandshake(); socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            return new String(socket.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        }
    }
    @Test void coreCredentialsTotpSessionAndAppealSurviveRestartWithoutGameLogin() throws Exception {
        Path key=root.resolve("local.p12"); var keys=keys(key); var trust=KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null,null); trust.setCertificateEntry("test",(X509Certificate)keys.getCertificate("test"));
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
        var client=SSLContext.getInstance("TLS"); client.init(null,tm.getTrustManagers(),null);
        UUID gameId=UUID.randomUUID(); Cookie old;
        try (var core=new WebCoreTestBridge(root,gameId)) {
            core.enableTestTotp(SECRET); core.invalidateBinding();
            try (var checkpoint=core.testSecurityCheckpoint(root.resolve("security-checkpoint"),false);
                 var moderation=core.composite(root.resolve("moderation-fixture"));
                 var security=core.appealSecurity(root.resolve("web-attempts"),false)) {
                moderation.banned(true); // Isolated ledger: NOT a real server ban provider.
                security.testClock(NOW); String code=security.testCode(SECRET,NOW);
                try (var web=new Environment(core,security,key,trust)) {
                    String wrong=send(client,web.server.port(),raw("/api/auth/login",login("wrong",code),null));
                    assertTrue(wrong.startsWith("HTTP/1.1 403")); assertFalse(wrong.contains("Set-Cookie:"));
                    var response=send(client,web.server.port(),raw("/api/auth/login",login("secret",code),null));
                    assertTrue(response.startsWith("HTTP/1.1 200")); old=cookie(response);
                    assertTrue(send(client,web.server.port(),raw("/api/feedback/actions","{\"action\":\"create\",\"body\":\"Private ban appeal\"}",old)).startsWith("HTTP/1.1 200"));
                    assertFalse(web.store.publicJson().contains("Private ban appeal"));
                }
            }
        }
        try (var core=new WebCoreTestBridge(root,gameId)) {
            core.invalidateBinding();
            try (var checkpoint=core.testSecurityCheckpoint(root.resolve("security-checkpoint"),true);
                 var moderation=core.reopenComposite(root.resolve("moderation-fixture"));
                 var security=core.appealSecurity(root.resolve("web-attempts"),true)) {
                moderation.banned(true);
                security.testClock(NOW);
                try (var web=new Environment(core,security,key,trust)) {
                    assertTrue(send(client,web.server.port(),raw("/api/feedback/actions","{\"action\":\"list\"}",old)).startsWith("HTTP/1.1 403"));
                    assertTrue(send(client,web.server.port(),raw("/api/auth/login",login("secret",security.testCode(SECRET,NOW)),null)).startsWith("HTTP/1.1 403"));
                    security.testClock(NOW+30_000L);
                    var response=send(client,web.server.port(),raw("/api/auth/login",login("secret",security.testCode(SECRET,NOW+30_000L)),null));
                    assertTrue(response.startsWith("HTTP/1.1 200")); var fresh=cookie(response);
                    assertTrue(send(client,web.server.port(),raw("/api/feedback/actions","{\"action\":\"list\"}",fresh)).contains("Private ban appeal"));
                    core.changePassword();
                    assertTrue(send(client,web.server.port(),raw("/api/feedback/actions","{\"action\":\"list\"}",fresh)).startsWith("HTTP/1.1 403"));
                }
            }
        }
    }
    private final class Environment implements AutoCloseable {
        final CommunityStore store;
        final WebSessions sessions;
        final LoginAdmission admission;
        final ReadOnlyHttpServer server;
        Environment(WebCoreTestBridge core,WebCoreTestBridge.AppealSecurity security,Path key,KeyStore trust) throws Exception {
            store=new CommunityStore(root.resolve("forum")); sessions=new WebSessions(10,2);
            admission=new LoginAdmission(2,30,10,20,30,Duration.ofMinutes(1));
            var policy=new WebOriginPolicy(ORIGIN);
            var login=new WebLoginApi(policy,admission,(name,password,totp,peer,ttl) -> security.login(name,password,totp,peer,evidence -> {
                var i=evidence.identity();
                var principal=new WebSessions.Principal(i.id(),i.name(),i.revision(),i.epoch());
                return sessions.issueBound(principal,ttl,p -> security.valid(evidence,
                        new WebCoreTestBridge.Identity(p.accountId(),p.playerName(),p.securityRevision(),p.coreEpoch())));
            }),Duration.ofHours(1),Duration.ofDays(1));
            var session=new WebSessionApi(policy,sessions,p -> true);
            var forum=new ForumActionApi(store,policy,(token,csrf,operation) -> null);
            var feedback=new FeedbackActionApi(store,policy,(token,csrf,operation) -> core.probeWithCoreMonitor(() -> {
                synchronized (sessions) {
                    var p=sessions.authenticate(token,v -> true);
                    if (p==null || !sessions.verifyCsrf(token,csrf)) return null;
                    // This blocking fence is only for tests; live production requires a different design.
                    return operation.apply(new CommunityStore.Actor(new CommunityStore.Identity(p.accountId(),p.playerName()),false));
                }
            }));
            var listener=SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,PASS,HOST,trust);
            server=new ReadOnlyHttpServer(listener,target -> null,forum,login,session,feedback,8000,5000); server.start();
        }
        @Override public void close() throws Exception { server.close(); admission.close(); sessions.close(); store.close(); }
    }
}
