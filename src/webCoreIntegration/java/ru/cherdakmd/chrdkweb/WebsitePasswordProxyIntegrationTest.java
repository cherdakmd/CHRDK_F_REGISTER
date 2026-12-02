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
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.WebsitePasswordCoreTestGateway;
import static org.junit.jupiter.api.Assertions.*;

/** Disposable PHP/cURL -> pinned mTLS -> website-only test gateway; never installed on a server. */
class WebsitePasswordProxyIntegrationTest {
    @TempDir Path root;
    private static final String HOST="site.example.test";
    private static final char[] PASS="synthetic-test-pass".toCharArray();
    private static final long NOW=1_800_000_000_000L;
    private void command(String... args) throws Exception {
        var p=new ProcessBuilder(args).directory(root.toFile()).redirectErrorStream(true).start();
        assertTrue(p.waitFor(30,TimeUnit.SECONDS));
        assertEquals(0,p.exitValue(),new String(p.getInputStream().readAllBytes(),StandardCharsets.UTF_8));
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
    private static String login(String pass,String code) { return loginAs("Alice",pass,code); }
    private static String loginAs(String name,String pass,String code) {
        return "{\"name\":\""+name+"\",\"password\":\""+pass+"\",\"totp\":\""+code+"\",\"remember\":false}";
    }
    private static String body(String response) { return response.substring(response.indexOf("\r\n\r\n")+4); }
    private static String cookie(String response) {
        return response.lines().filter(line -> line.toLowerCase(java.util.Locale.ROOT).startsWith("set-cookie:"))
                .findFirst().orElseThrow().substring(11).trim().split(";",2)[0];
    }
    private static String csrf(String response) {
        return JsonParser.parseString(response.substring(response.indexOf("\r\n\r\n")+4)).getAsJsonObject().get("csrf").getAsString();
    }
    @Test void gameTotpIsNotUsedByWebsitePasswordLoginThroughPinnedProxy() throws Exception {
        Path serverKey=root.resolve("server.p12");
        String keytool=Path.of(System.getProperty("java.home"),"bin","keytool").toString();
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
        X509Certificate proxy;
        try (var input=Files.newInputStream(root.resolve("proxy.pem"))) {
            proxy=(X509Certificate)CertificateFactory.getInstance("X.509").generateCertificate(input);
        }
        try (var core=new WebsitePasswordCoreTestGateway(root,UUID.randomUUID(),false,NOW);
             var runtime=new LoginOnlyWebRuntime(core,"https://chrdk.space")) {
            var listener=SecureTransport.bindProxyTest(InetAddress.getLoopbackAddress(),0,serverKey,PASS,HOST,trust,proxy);
            try (var server=new ReadOnlyHttpServer(listener,target -> null,runtime.login,runtime.session,proxy,8000,5000)) {
                server.start();
                String source=Files.readString(Path.of("web/reg-hosting/api-login-only.php"));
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
                        try {
                            // A complete request avoids probe-only sockets; this route never reaches Core.
                            ready=request(phpPort,"GET",null,"",null,null).startsWith("HTTP/1.1 405");
                            if (ready) break;
                        } catch (java.io.IOException notReady) { Thread.sleep(50); }
                    }
                    assertTrue(ready,"PHP did not start");
                    String unknown=request(phpPort,"POST","login",loginAs("Unknown","wrong",""),null,null);
                    String wrong=request(phpPort,"POST","login",login("wrong",""),null,null);
                    assertTrue(unknown.startsWith("HTTP/1.1 403")); assertTrue(wrong.startsWith("HTTP/1.1 403"));
                    assertEquals("{\"ok\":false}",body(unknown)); assertEquals(body(unknown),body(wrong));
                    assertFalse(unknown.toLowerCase(java.util.Locale.ROOT).contains("set-cookie:"));
                    assertFalse(wrong.toLowerCase(java.util.Locale.ROOT).contains("set-cookie:"));
                    assertTrue(request(phpPort,"POST","login",login("secret","123456"),null,null).startsWith("HTTP/1.1 403"));
                    String first=request(phpPort,"POST","login",login("secret",""),null,null);
                    assertTrue(first.startsWith("HTTP/1.1 200"),first); String old=cookie(first),oldCsrf=csrf(first);
                    assertTrue(request(phpPort,"POST","session","{}",old,null).contains("Alice"));
                    assertTrue(request(phpPort,"POST","forum","{}",old,oldCsrf).startsWith("HTTP/1.1 400"));
                    assertTrue(request(phpPort,"POST","feedback","{}",old,oldCsrf).startsWith("HTTP/1.1 400"));
                    core.changePassword();
                    assertTrue(request(phpPort,"POST","session","{}",old,null).startsWith("HTTP/1.1 403"));
                    assertTrue(request(phpPort,"POST","login",login("secret",""),null,null).startsWith("HTTP/1.1 403"));
                    String next=request(phpPort,"POST","login",login("changed",""),null,null);
                    assertTrue(next.startsWith("HTTP/1.1 200"),next); String fresh=cookie(next),freshCsrf=csrf(next);
                    assertTrue(request(phpPort,"POST","logout","{}",fresh,freshCsrf).startsWith("HTTP/1.1 200"));
                    assertTrue(request(phpPort,"POST","session","{}",fresh,null).startsWith("HTTP/1.1 403"));
                    // Five admitted attempts for Alice include failures and successes.
                    String limited=request(phpPort,"POST","login",login("changed",""),null,null);
                    assertTrue(limited.startsWith("HTTP/1.1 403")); assertEquals("{\"ok\":false}",body(limited));
                    assertFalse(limited.toLowerCase(java.util.Locale.ROOT).contains("set-cookie:"));
                    // Verify the persisted budget uses PHP's socket peer, not either spoofed header.
                    String journal=Files.readString(root.resolve("attempts/web-attempts.log"));
                    assertEquals(6L,journal.lines().count(),"Only five admitted attempts reach the durable test journal");
                    String realPeer=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                            .digest("peer|7f000001".getBytes(StandardCharsets.US_ASCII)));
                    String spoofedPeer=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                            .digest("peer|cb007164".getBytes(StandardCharsets.US_ASCII)));
                    assertTrue(journal.contains(realPeer)); assertFalse(journal.contains(spoofedPeer));
                    assertFalse(journal.contains("Alice")); assertFalse(journal.contains("changed"));
                    assertTrue(core.gameAttemptsAbsent("127.0.0.1"),"Test-only site budget must not modify game attempts");
                    assertTrue(core.gamePasswordValid("changed"),"Site throttling did not change the synthetic game password");
                    assertTrue(core.gameTotpEnabled()); assertEquals(0,core.gameSessionCount());
                    assertTrue(core.consumeSyntheticGameCode(NOW),"Website must not consume game TOTP");
                    assertFalse(core.consumeSyntheticGameCode(NOW),"Game replay protection remains in effect");
                } finally { php.destroy(); if (!php.waitFor(5,TimeUnit.SECONDS)) php.destroyForcibly(); }
            }
        }
    }
}
