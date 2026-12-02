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
import ru.cherdakmd.chrdkregister.LocalCoreFixture;
import static org.junit.jupiter.api.Assertions.*;
import static ru.cherdakmd.chrdkweb.AppealHttpsCoreIntegrationTest.*;

/** Disposable PHP/cURL -> pinned mTLS -> Core/Web identity, with no write routes. */
class LoginOnlyCoreProxyIntegrationTest {
    @TempDir Path root;
    private void command(String... args) throws Exception {
        var p=new ProcessBuilder(args).directory(root.toFile()).redirectErrorStream(true).start();
        assertTrue(p.waitFor(30,TimeUnit.SECONDS));
        assertEquals(0,p.exitValue(),new String(p.getInputStream().readAllBytes(),StandardCharsets.UTF_8));
    }
    private static String post(int port,String route,String body,String cookie,String csrf) throws Exception {
        byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
        String raw="POST /private.php?route="+route+" HTTP/1.1\r\nHost: chrdk.space\r\nOrigin: https://chrdk.space\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: "+bytes.length+"\r\n"+
                (cookie==null ? "" : "Cookie: "+cookie+"\r\n")+(csrf==null ? "" : "X-CSRF-Token: "+csrf+"\r\n")+
                "X-Chrdk-Client-IP: 203.0.113.100\r\n\r\n"+body;
        try (var socket=new Socket(InetAddress.getLoopbackAddress(),port)) {
            socket.setSoTimeout(10000); socket.getOutputStream().write(raw.getBytes(StandardCharsets.UTF_8));
            return new String(socket.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        }
    }
    private static String cookieFrom(String response) {
        return response.lines().filter(line -> line.toLowerCase().startsWith("set-cookie:"))
                .findFirst().orElseThrow().substring(11).trim().split(";",2)[0];
    }
    private static String csrfFrom(String response) {
        return JsonParser.parseString(response.substring(response.indexOf("\r\n\r\n")+4)).getAsJsonObject().get("csrf").getAsString();
    }
    @Test void realPasswordSessionRevocationAndLogoutThroughLoginOnlyProxy() throws Exception {
        Path serverKey=root.resolve("server.p12"); var keys=keys(serverKey);
        var trust=KeyStore.getInstance(KeyStore.getDefaultType()); trust.load(null,null); trust.setCertificateEntry("test",(X509Certificate)keys.getCertificate("test"));
        String keytool=Path.of(System.getProperty("java.home"),"bin","keytool").toString();
        command(keytool,"-exportcert","-rfc","-alias","test","-keystore",serverKey.toString(),"-storepass",new String(PASS),"-file",root.resolve("server-ca.pem").toString());
        command("openssl","req","-x509","-newkey","rsa:2048","-nodes","-keyout","proxy.key","-out","proxy.pem","-days","1","-subj","/CN=Disposable Proxy","-addext","extendedKeyUsage=clientAuth");
        Files.setPosixFilePermissions(root.resolve("proxy.key"),PosixFilePermissions.fromString("rw-------"));
        X509Certificate proxy;
        try(var input=Files.newInputStream(root.resolve("proxy.pem"))) { proxy=(X509Certificate)CertificateFactory.getInstance("X.509").generateCertificate(input); }
        try(var core=new LocalCoreFixture(root,UUID.randomUUID(),false); var runtime=new LoginOnlyWebRuntime(core.gateway(),"https://chrdk.space")) {
            var listener=SecureTransport.bindProxyTest(InetAddress.getLoopbackAddress(),0,serverKey,PASS,HOST,trust,proxy);
            try(var server=new ReadOnlyHttpServer(listener,target -> null,runtime.login,runtime.session,proxy,8000,5000)) {
                server.start();
                String source=Files.readString(Path.of("web/reg-hosting/api-login-only.php"));
                source=source.replace("const PRIVATE_BRIDGE_ENABLED = false;","const PRIVATE_BRIDGE_ENABLED = true;")
                        .replace("declare(strict_types=1);","declare(strict_types=1);\n$_SERVER['HTTPS']='on'; // synthetic frontend")
                        .replace("const UPSTREAM = 'https://web-api.chrdk.space:18566';","const UPSTREAM = 'https://"+HOST+":"+server.port()+"';")
                        .replace("    CURLOPT_POST => true,","    CURLOPT_CAINFO => '"+root.resolve("server-ca.pem")+"',\n    CURLOPT_RESOLVE => ['"+HOST+":"+server.port()+":127.0.0.1'],\n    CURLOPT_NOPROXY => '*',\n    CURLOPT_POST => true,");
                Path front=root.resolve("front"); Files.createDirectory(front); Files.writeString(front.resolve("private.php"),source);
                int phpPort; try(var port=new ServerSocket(0,1,InetAddress.getLoopbackAddress())) { phpPort=port.getLocalPort(); }
                var builder=new ProcessBuilder("php","-S","127.0.0.1:"+phpPort,"-t",front.toString()).redirectErrorStream(true);
                builder.environment().put("CHRDK_WEB_PROXY_CERT",root.resolve("proxy.pem").toString());
                builder.environment().put("CHRDK_WEB_PROXY_KEY",root.resolve("proxy.key").toString());
                builder.redirectOutput(root.resolve("php.log").toFile()); Process php=builder.start();
                try {
                    boolean ready=false;
                    for(int i=0;i<100 && php.isAlive();i++) {
                        try(var probe=new Socket(InetAddress.getLoopbackAddress(),phpPort)) { ready=true; break; }
                        catch(java.io.IOException notReady) { Thread.sleep(50); }
                    }
                    assertTrue(ready,"PHP did not start");
                    assertTrue(post(phpPort,"login",login("wrong",""),null,null).startsWith("HTTP/1.1 403"));
                    String first=post(phpPort,"login",login("secret",""),null,null);
                    assertTrue(first.startsWith("HTTP/1.1 200"),first); String old=cookieFrom(first), oldCsrf=csrfFrom(first);
                    assertTrue(post(phpPort,"session","{}",old,null).contains("Alice"));
                    assertTrue(post(phpPort,"forum","{}",old,oldCsrf).startsWith("HTTP/1.1 400"));
                    assertTrue(post(phpPort,"feedback","{}",old,oldCsrf).startsWith("HTTP/1.1 400"));
                    core.changePassword();
                    assertTrue(post(phpPort,"session","{}",old,null).startsWith("HTTP/1.1 403"));
                    assertTrue(post(phpPort,"login",login("secret",""),null,null).startsWith("HTTP/1.1 403"));
                    String second=post(phpPort,"login",login("changed",""),null,null);
                    assertTrue(second.startsWith("HTTP/1.1 200"),second); String fresh=cookieFrom(second), csrf=csrfFrom(second);
                    assertTrue(post(phpPort,"logout","{}",fresh,csrf).startsWith("HTTP/1.1 200"));
                    assertTrue(post(phpPort,"session","{}",fresh,null).startsWith("HTTP/1.1 403"));
                    assertTrue(core.banned(),"Synthetic game ban does not itself prevent login");
                } finally { php.destroy(); if(!php.waitFor(5,TimeUnit.SECONDS)) php.destroyForcibly(); }
            }
        }
    }

    @Test void totpRequiredAndReplayRejectedThroughPhpAfterRestart() throws Exception {
        Path serverKey=root.resolve("server.p12"); var keys=keys(serverKey);
        var trust=KeyStore.getInstance(KeyStore.getDefaultType()); trust.load(null,null);
        trust.setCertificateEntry("test",(X509Certificate)keys.getCertificate("test"));
        String keytool=Path.of(System.getProperty("java.home"),"bin","keytool").toString();
        command(keytool,"-exportcert","-rfc","-alias","test","-keystore",serverKey.toString(),"-storepass",new String(PASS),"-file",root.resolve("server-ca.pem").toString());
        command("openssl","req","-x509","-newkey","rsa:2048","-nodes","-keyout","proxy.key","-out","proxy.pem","-days","1","-subj","/CN=Disposable Proxy","-addext","extendedKeyUsage=clientAuth");
        Files.setPosixFilePermissions(root.resolve("proxy.key"),PosixFilePermissions.fromString("rw-------"));
        X509Certificate proxy;
        try (var input=Files.newInputStream(root.resolve("proxy.pem"))) {
            proxy=(X509Certificate)CertificateFactory.getInstance("X.509").generateCertificate(input);
        }
        UUID gameId=UUID.randomUUID(); String usedCode=null,oldCookie=null;
        for (boolean reopen:new boolean[]{false,true}) {
            try (var core=new LocalCoreFixture(root,gameId,reopen,true);
                 var runtime=new LoginOnlyWebRuntime(core.gateway(),"https://chrdk.space")) {
                var listener=SecureTransport.bindProxyTest(InetAddress.getLoopbackAddress(),0,serverKey,PASS,HOST,trust,proxy);
                try (var server=new ReadOnlyHttpServer(listener,target -> null,runtime.login,runtime.session,proxy,8000,5000)) {
                    server.start();
                    String source=Files.readString(Path.of("web/reg-hosting/api-login-only.php"));
                    source=source.replace("const PRIVATE_BRIDGE_ENABLED = false;","const PRIVATE_BRIDGE_ENABLED = true;")
                            .replace("declare(strict_types=1);","declare(strict_types=1);\n$_SERVER['HTTPS']='on'; // synthetic frontend")
                            .replace("const UPSTREAM = 'https://web-api.chrdk.space:18566';","const UPSTREAM = 'https://"+HOST+":"+server.port()+"';")
                            .replace("    CURLOPT_POST => true,","    CURLOPT_CAINFO => '"+root.resolve("server-ca.pem")+"',\n    CURLOPT_RESOLVE => ['"+HOST+":"+server.port()+":127.0.0.1'],\n    CURLOPT_NOPROXY => '*',\n    CURLOPT_POST => true,");
                    Path front=root.resolve(reopen ? "front-restart" : "front-first");
                    Files.createDirectory(front); Files.writeString(front.resolve("private.php"),source);
                    int phpPort; try (var port=new ServerSocket(0,1,InetAddress.getLoopbackAddress())) { phpPort=port.getLocalPort(); }
                    var builder=new ProcessBuilder("php","-S","127.0.0.1:"+phpPort,"-t",front.toString()).redirectErrorStream(true);
                    builder.environment().put("CHRDK_WEB_PROXY_CERT",root.resolve("proxy.pem").toString());
                    builder.environment().put("CHRDK_WEB_PROXY_KEY",root.resolve("proxy.key").toString());
                    builder.redirectOutput(root.resolve(reopen ? "php-restart.log" : "php-first.log").toFile());
                    Process php=builder.start();
                    try {
                        boolean ready=false;
                        for (int i=0;i<100 && php.isAlive();i++) {
                            try (var probe=new Socket(InetAddress.getLoopbackAddress(),phpPort)) { ready=true; break; }
                            catch (java.io.IOException notReady) { Thread.sleep(50); }
                        }
                        assertTrue(ready,"PHP did not start");
                        if (!reopen) {
                            String missing=post(phpPort,"login",login("secret",""),null,null);
                            assertTrue(missing.startsWith("HTTP/1.1 403"));
                            assertFalse(missing.toLowerCase(java.util.Locale.ROOT).contains("set-cookie:"));
                            // Choose a value outside a wide range of nearby synthetic TOTP steps,
                            // avoiding a random collision and tolerating a step boundary.
                            long now=System.currentTimeMillis();
                            var nearby=new java.util.HashSet<String>();
                            for (int i=-12;i<=12;i++) nearby.add(LocalCoreFixture.code(now+i*30_000L));
                            String invalid="000000";
                            while (nearby.contains(invalid)) invalid=String.format(java.util.Locale.ROOT,"%06d",Integer.parseInt(invalid)+1);
                            String wrong=post(phpPort,"login",login("secret",invalid),null,null);
                            assertTrue(wrong.startsWith("HTTP/1.1 403"));
                            assertFalse(wrong.toLowerCase(java.util.Locale.ROOT).contains("set-cookie:"));
                            usedCode=LocalCoreFixture.code(System.currentTimeMillis());
                            String accepted=post(phpPort,"login",login("secret",usedCode),null,null);
                            assertTrue(accepted.startsWith("HTTP/1.1 200"),accepted);
                            oldCookie=cookieFrom(accepted);
                            assertTrue(post(phpPort,"session","{}",oldCookie,null).contains("Alice"));
                            String replay=post(phpPort,"login",login("secret",usedCode),null,null);
                            assertTrue(replay.startsWith("HTTP/1.1 403"));
                            assertFalse(replay.toLowerCase(java.util.Locale.ROOT).contains("set-cookie:"));
                        } else {
                            assertTrue(post(phpPort,"session","{}",oldCookie,null).startsWith("HTTP/1.1 403"));
                            // Replay must be rejected while still in Core's configured time window;
                            // an expired code alone would not prove replay protection persisted.
                            assertTrue(ru.cherdakmd.chrdkregister.TotpService.verifyCode(SECRET,usedCode,System.currentTimeMillis(),1),
                                    "Fixture was too slow to test replay within the valid window");
                            Path journal=root.resolve("local-web-state/attempts/web-attempts.log");
                            long before;
                            try (var lines=Files.lines(journal)) { before=lines.count(); }
                            String replay=post(phpPort,"login",login("secret",usedCode),null,null);
                            long after;
                            try (var lines=Files.lines(journal)) { after=lines.count(); }
                            assertEquals(before+1,after,"The restart attempt must reach Core, not be denied by its attempt budget");
                            assertTrue(ru.cherdakmd.chrdkregister.TotpService.verifyCode(SECRET,usedCode,System.currentTimeMillis(),1),
                                    "Code expired during the replay attempt");
                            assertTrue(replay.startsWith("HTTP/1.1 403"));
                            assertFalse(replay.toLowerCase(java.util.Locale.ROOT).contains("set-cookie:"));
                        }
                    } finally { php.destroy(); if (!php.waitFor(5,TimeUnit.SECONDS)) php.destroyForcibly(); }
                }
            }
        }
    }
}
