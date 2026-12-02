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

/** Real PHP/cURL -> pinned mTLS -> Core/Web; all addresses and credentials are disposable. */
class ProxyCoreHttpsIntegrationTest {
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
    @Test void phpProxyAuthenticatesRealCoreAndKeepsPrivateAppealPrivate() throws Exception {
        Path serverKey=root.resolve("server.p12"); var keys=keys(serverKey);
        var trust=KeyStore.getInstance(KeyStore.getDefaultType()); trust.load(null,null); trust.setCertificateEntry("test",(X509Certificate)keys.getCertificate("test"));
        String keytool=Path.of(System.getProperty("java.home"),"bin","keytool").toString();
        command(keytool,"-exportcert","-rfc","-alias","test","-keystore",serverKey.toString(),"-storepass",new String(PASS),"-file",root.resolve("server-ca.pem").toString());
        command("openssl","req","-x509","-newkey","rsa:2048","-nodes","-keyout","proxy.key","-out","proxy.pem","-days","1","-subj","/CN=Disposable Proxy","-addext","extendedKeyUsage=clientAuth");
        Files.setPosixFilePermissions(root.resolve("proxy.key"),PosixFilePermissions.fromString("rw-------"));
        X509Certificate proxy;
        try (var input=Files.newInputStream(root.resolve("proxy.pem"))) { proxy=(X509Certificate)CertificateFactory.getInstance("X.509").generateCertificate(input); }
        try (var core=new LocalCoreFixture(root,UUID.randomUUID(),false);
             var store=new CommunityStore(root.resolve("community"));
             var runtime=new LocalWebRuntime(core.gateway(),store,"https://chrdk.space")) {
            var listener=SecureTransport.bindProxyTest(InetAddress.getLoopbackAddress(),0,serverKey,PASS,HOST,trust,proxy);
            try (var server=new ReadOnlyHttpServer(listener,target -> null,runtime.forum,runtime.login,runtime.session,runtime.feedback,proxy,8000,5000)) {
                server.start();
                String source=Files.readString(Path.of("web/reg-hosting/api-private.php"));
                source=source.replace("const PRIVATE_BRIDGE_ENABLED = false;","const PRIVATE_BRIDGE_ENABLED = true;")
                        .replace("declare(strict_types=1);","declare(strict_types=1);\n$_SERVER['HTTPS']='on'; // test-only front TLS")
                        .replace("const UPSTREAM = 'https://web-api.chrdk.space:18566';","const UPSTREAM = 'https://"+HOST+":"+server.port()+"';")
                        .replace("    CURLOPT_POST => true,","    CURLOPT_CAINFO => '"+root.resolve("server-ca.pem")+"',\n    CURLOPT_RESOLVE => ['"+HOST+":"+server.port()+":127.0.0.1'],\n    CURLOPT_NOPROXY => '*',\n    CURLOPT_POST => true,");
                Path front=root.resolve("front"); Files.createDirectory(front); Files.writeString(front.resolve("private.php"),source);
                int phpPort; try (var port=new ServerSocket(0,1,InetAddress.getLoopbackAddress())) { phpPort=port.getLocalPort(); }
                var builder=new ProcessBuilder("php","-S","127.0.0.1:"+phpPort,"-t",front.toString()).redirectErrorStream(true);
                builder.environment().put("CHRDK_WEB_PROXY_CERT",root.resolve("proxy.pem").toString());
                builder.environment().put("CHRDK_WEB_PROXY_KEY",root.resolve("proxy.key").toString());
                builder.redirectOutput(root.resolve("php.log").toFile());
                Process php=builder.start();
                try {
                    boolean ready=false;
                    for (int i=0;i<100 && php.isAlive();i++) {
                        try (var probe=new Socket(InetAddress.getLoopbackAddress(),phpPort)) { ready=true; break; }
                        catch (java.io.IOException notReady) { Thread.sleep(50); }
                    }
                    assertTrue(ready,"PHP did not start");
                    String response=post(phpPort,"login","{\"name\":\"Alice\",\"password\":\"secret\",\"totp\":\"\",\"remember\":false}",null,null);
                    assertTrue(response.startsWith("HTTP/1.1 200"),response);
                    String cookie=response.lines().filter(line -> line.toLowerCase().startsWith("set-cookie:")).findFirst().orElseThrow().substring(11).trim().split(";",2)[0];
                    String csrf=JsonParser.parseString(response.substring(response.indexOf("\r\n\r\n")+4)).getAsJsonObject().get("csrf").getAsString();
                    assertTrue(post(phpPort,"forum","{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Proxy topic\",\"body\":\"Synthetic\"}",cookie,csrf).startsWith("HTTP/1.1 403"));
                    core.ban(false);
                    assertTrue(post(phpPort,"forum","{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Proxy topic\",\"body\":\"Synthetic\"}",cookie,csrf).startsWith("HTTP/1.1 200"));
                    core.ban(true);
                    assertTrue(post(phpPort,"feedback","{\"action\":\"create\",\"body\":\"Proxy private appeal\"}",cookie,csrf).startsWith("HTTP/1.1 200"));
                    assertTrue(post(phpPort,"feedback","{\"action\":\"list\"}",cookie,csrf).contains("Proxy private appeal"));
                    assertTrue(store.publicJson().contains("Proxy topic"));
                    assertFalse(store.publicJson().contains("Proxy private appeal"));
                    assertTrue(core.banned(),"A game ban does not prevent an appeal");
                    assertTrue(post(phpPort,"logout","{}",cookie,csrf).startsWith("HTTP/1.1 200"));
                    assertTrue(post(phpPort,"feedback","{\"action\":\"list\"}",cookie,csrf).startsWith("HTTP/1.1 403"));
                } finally { php.destroy(); if (!php.waitFor(5,TimeUnit.SECONDS)) php.destroyForcibly(); }
            }
        }
    }
}
