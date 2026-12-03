package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.AsyncWebsiteSessionTestGateway;
import static org.junit.jupiter.api.Assertions.*;

/** Disposable PHP/cURL -> pinned mTLS -> async Core fixture. Not installed on a server. */
class AsyncWebsiteForumProxyIntegrationTest {
    @TempDir Path root;
    private static final String HOST="site.example.test";
    private static final char[] PASS="synthetic-test-pass".toCharArray();
    private void command(String... args) throws Exception {
        var p=new ProcessBuilder(args).directory(root.toFile()).redirectErrorStream(true).start();
        assertTrue(p.waitFor(30,TimeUnit.SECONDS));
        assertEquals(0,p.exitValue(),new String(p.getInputStream().readAllBytes(),StandardCharsets.UTF_8));
    }
    private static String request(int port,String method,String route,String body,String cookie) throws Exception {
        return request(port,method,route,body,cookie,null);
    }
    private static String request(int port,String method,String route,String body,String cookie,String csrf) throws Exception {
        byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
        String raw=method+" /private.php"+(route==null ? "" : "?route="+route)+" HTTP/1.1\r\nHost: chrdk.space\r\nOrigin: https://chrdk.space\r\nContent-Type: application/json\r\nConnection: close\r\nX-Chrdk-Client-IP: 203.0.113.100\r\nX-Forwarded-For: 203.0.113.100\r\nContent-Length: "+bytes.length+"\r\n"+
                (cookie==null ? "" : "Cookie: "+cookie+"\r\n")+(csrf==null ? "" : "X-CSRF-Token: "+csrf+"\r\n")+"\r\n"+body;
        try (var socket=new Socket(InetAddress.getLoopbackAddress(),port)) {
            socket.setSoTimeout(10000); socket.getOutputStream().write(raw.getBytes(StandardCharsets.UTF_8));
            return new String(socket.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        }
    }
    private static String body(String response) { return response.substring(response.indexOf("\r\n\r\n")+4); }
    private static String cookie(String response) {
        return response.lines().filter(line -> line.toLowerCase(java.util.Locale.ROOT).startsWith("set-cookie:"))
                .findFirst().orElseThrow().substring(11).trim().split(";",2)[0];
    }
    @Test void boundForumWritesThroughPhpAndPinnedMutualTls() throws Exception {
        Path serverKey=root.resolve("server.p12"); String keytool=Path.of(System.getProperty("java.home"),"bin","keytool").toString();
        command(keytool,"-genkeypair","-alias","test","-keyalg","RSA","-keysize","2048","-validity","3",
                "-dname","CN="+HOST,"-ext","SAN=dns:"+HOST,"-storetype","PKCS12","-keystore",serverKey.toString(),
                "-storepass",new String(PASS),"-keypass",new String(PASS),"-noprompt");
        Files.setPosixFilePermissions(serverKey,PosixFilePermissions.fromString("rw-------"));
        var keys=KeyStore.getInstance("PKCS12"); try (var in=Files.newInputStream(serverKey)) { keys.load(in,PASS); }
        var trust=KeyStore.getInstance(KeyStore.getDefaultType()); trust.load(null,null);
        trust.setCertificateEntry("server",(X509Certificate)keys.getCertificate("test"));
        command(keytool,"-exportcert","-rfc","-alias","test","-keystore",serverKey.toString(),"-storepass",new String(PASS),"-file",root.resolve("server-ca.pem").toString());
        command("openssl","req","-x509","-newkey","rsa:2048","-nodes","-keyout","proxy.key","-out","proxy.pem","-days","1","-subj","/CN=Disposable Proxy","-addext","extendedKeyUsage=clientAuth");
        Files.setPosixFilePermissions(root.resolve("proxy.key"),PosixFilePermissions.fromString("rw-------"));
        X509Certificate proxy; try (var input=Files.newInputStream(root.resolve("proxy.pem"))) {
            proxy=(X509Certificate)CertificateFactory.getInstance("X.509").generateCertificate(input);
        }
        try (var core=new AsyncWebsiteSessionTestGateway(root,UUID.randomUUID(),false);
             var forum=new CommunityStore(root.resolve("forum"));
             var runtime=new AsyncWebsiteForumTestRuntime(core,forum,"https://chrdk.space",() -> { },() -> { });
             var admission=new LoginAdmission(2,100,5,20,100,Duration.ofMinutes(10))) {
            var seenPeer=new java.util.concurrent.atomic.AtomicReference<InetAddress>();
            var binding=new SeparateWebsiteBindingApi(new WebOriginPolicy("https://chrdk.space"),admission,(name,code,password,peer) -> {
                seenPeer.set(peer); return core.bind(name,code,password);
            });
            var listener=SecureTransport.bindProxyTest(InetAddress.getLoopbackAddress(),0,serverKey,PASS,HOST,trust,proxy);
            try (var server=ReadOnlyHttpServer.withForumAndBinding(listener,target -> null,runtime.forum,runtime.login,runtime.session,binding,proxy,8000,5000)) {
                server.start();
                String source=Files.readString(Path.of("web/reg-hosting/api-private.php"));
                source=source.replace("const PRIVATE_BRIDGE_ENABLED = false;","const PRIVATE_BRIDGE_ENABLED = true;")
                        .replace("declare(strict_types=1);","declare(strict_types=1);\n$_SERVER['HTTPS']='on'; // synthetic frontend, not a TLS test")
                        .replace("const UPSTREAM = 'https://web-api.chrdk.space:18566';","const UPSTREAM = 'https://"+HOST+":"+server.port()+"';")
                        .replace("    CURLOPT_POST => true,","    CURLOPT_CAINFO => '"+root.resolve("server-ca.pem")+"',\n    CURLOPT_RESOLVE => ['"+HOST+":"+server.port()+":127.0.0.1'],\n    CURLOPT_NOPROXY => '*',\n    CURLOPT_POST => true,");
                Path front=root.resolve("front"); Files.createDirectory(front); Files.writeString(front.resolve("private.php"),source);
                int phpPort; try (var port=new ServerSocket(0,1,InetAddress.getLoopbackAddress())) { phpPort=port.getLocalPort(); }
                var builder=new ProcessBuilder("php","-S","127.0.0.1:"+phpPort,"-t",front.toString()).redirectErrorStream(true);
                builder.environment().put("CHRDK_WEB_PROXY_CERT",root.resolve("proxy.pem").toString());
                builder.environment().put("CHRDK_WEB_PROXY_KEY",root.resolve("proxy.key").toString());
                builder.redirectOutput(root.resolve("php.log").toFile()); Process php=builder.start();
                try {
                    boolean ready=false;
                    for (int i=0;i<100 && php.isAlive();i++) {
                        try { ready=request(phpPort,"GET",null,"",null).startsWith("HTTP/1.1 405"); if (ready) break; }
                        catch (java.io.IOException notReady) { Thread.sleep(50); }
                    }
                    assertTrue(ready,"PHP did not start");
                    String code=core.simulateGameCode(); assertNotNull(code);
                    String bind="{\"name\":\"Alice\",\"code\":\""+code+"\",\"password\":\"synthetic-site-password\"}";
                    var result=request(phpPort,"POST","bind",bind,null);
                    assertTrue(result.startsWith("HTTP/1.1 200")); assertEquals("{\"ok\":true}",body(result));
                    assertFalse(result.contains(code)); assertFalse(result.contains("synthetic-site-password"));
                    assertEquals("127.0.0.1",seenPeer.get().getHostAddress());
                    assertTrue(request(phpPort,"POST","bind",bind,null).startsWith("HTTP/1.1 403"));
                    String game="{\"name\":\"Alice\",\"password\":\"synthetic-game-password\",\"totp\":\"\",\"remember\":false}";
                    String site="{\"name\":\"Alice\",\"password\":\"synthetic-site-password\",\"totp\":\"\",\"remember\":false}";
                    assertTrue(request(phpPort,"POST","login",game,null).startsWith("HTTP/1.1 403"));
                    var logged=request(phpPort,"POST","login",site,null); assertTrue(logged.startsWith("HTTP/1.1 200"));
                    assertNotNull(JsonParser.parseString(body(logged)).getAsJsonObject().get("csrf"));
                    String cookie=cookie(logged);
                    assertTrue(request(phpPort,"POST","session","{}",cookie).contains("Alice"));
                    String csrf=JsonParser.parseString(body(logged)).getAsJsonObject().get("csrf").getAsString();
                    String create="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Synthetic idea\",\"body\":\"Text\"}";
                    assertTrue(request(phpPort,"POST","forum",create,cookie).startsWith("HTTP/1.1 403"));
                    var created=request(phpPort,"POST","forum",create,cookie,csrf); assertTrue(created.startsWith("HTTP/1.1 200"));
                    String topic=JsonParser.parseString(body(created)).getAsJsonObject().get("id").getAsString();
                    String reply="{\"action\":\"reply\",\"topicId\":\""+topic+"\",\"body\":\"Synthetic reply\"}";
                    assertTrue(request(phpPort,"POST","forum",reply,cookie,csrf).startsWith("HTTP/1.1 200"));
                    assertTrue(forum.publicJson().contains("Synthetic reply"));
                    core.setForumBanned(true);
                    assertTrue(request(phpPort,"POST","forum",reply,cookie,csrf).startsWith("HTTP/1.1 403"));
                    core.setForumBanned(false);
                    String second=core.simulateGameCode(); assertNotNull(second);
                    String rebind="{\"name\":\"Alice\",\"code\":\""+second+"\",\"password\":\"replacement-site-password\"}";
                    assertTrue(request(phpPort,"POST","bind",rebind,null).startsWith("HTTP/1.1 200"));
                    assertTrue(request(phpPort,"POST","session","{}",cookie).startsWith("HTTP/1.1 403"));
                    assertTrue(request(phpPort,"POST","forum",reply,cookie,csrf).startsWith("HTTP/1.1 403"));
                    assertTrue(request(phpPort,"POST","login",site,null).startsWith("HTTP/1.1 403"));
                    String replacement="{\"name\":\"Alice\",\"password\":\"replacement-site-password\",\"totp\":\"\",\"remember\":false}";
                    assertTrue(request(phpPort,"POST","login",replacement,null).startsWith("HTTP/1.1 200"));
                } finally { php.destroy(); if (!php.waitFor(5,TimeUnit.SECONDS)) php.destroyForcibly(); }
            }
        }
        try (var reopened=new CommunityStore(root.resolve("forum"))) {
            assertTrue(reopened.publicJson().contains("Synthetic idea"));
            assertTrue(reopened.publicJson().contains("Synthetic reply"));
        }
    }
}
