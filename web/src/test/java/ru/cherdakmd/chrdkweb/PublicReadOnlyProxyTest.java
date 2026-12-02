package ru.cherdakmd.chrdkweb;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkweb.setup.WebCredentialSetup;
import static org.junit.jupiter.api.Assertions.*;

/** Real TLS and HTTP over a non-loopback interface; synthetic credentials and data only. */
class PublicReadOnlyProxyTest {
    @TempDir Path root;
    private static InetAddress nonLoopback() throws Exception {
        var networks=NetworkInterface.getNetworkInterfaces();
        while (networks.hasMoreElements()) {
            var network=networks.nextElement();
            if (!network.isUp() || network.isLoopback()) continue;
            var addresses=network.getInetAddresses();
            while (addresses.hasMoreElements()) {
                var address=addresses.nextElement();
                if (address instanceof Inet4Address && !address.isLoopbackAddress() && !address.isLinkLocalAddress()) return address;
            }
        }
        throw new IllegalStateException("Non-loopback IPv4 interface required for this test");
    }
    @Test void explicitPolicyNeverCombinesPublicProxyWithLocalOrPlaintextModes() {
        assertTrue(PublicProxyPolicy.allows("0.0.0.0",true,true,false,false));
        assertTrue(PublicProxyPolicy.allows("::",true,true,false,false));
        assertFalse(PublicProxyPolicy.allows("0.0.0.0",false,true,false,false));
        assertFalse(PublicProxyPolicy.allows("0.0.0.0",true,false,false,false));
        assertFalse(PublicProxyPolicy.allows("0.0.0.0",true,true,true,false));
        assertFalse(PublicProxyPolicy.allows("0.0.0.0",true,true,false,true));
        assertFalse(PublicProxyPolicy.allows("127.0.0.1",true,true,false,false));
        assertFalse(PublicProxyPolicy.allows("example.com",true,true,false,false));
    }
    @Test void onlyPinnedClientReadsPublicRoutesAndAllWritesStayDisabled() throws Exception {
        Path parent=Files.createDirectory(root.resolve("one")), attackerParent=Files.createDirectory(root.resolve("two"));
        Path output=WebCredentialSetup.generate(parent,"web-api.chrdk.space"), attacker=WebCredentialSetup.generate(attackerParent,"web-api.chrdk.space");
        Path server=output.resolve("server"), website=output.resolve("website-private");
        char[] password=TlsPasswordFile.read(server);
        var trust=ProxyCertificateFile.readServerTrust(server);
        var pin=ProxyCertificateFile.read(server);
        InetAddress wildcard=InetAddress.getByName("0.0.0.0"), network=nonLoopback();
        assertThrows(Exception.class,()->SecureTransport.bindReadOnlyProxy(wildcard,0,server.resolve("web-tls.p12"),password,"web-api.chrdk.space",null,pin));
        assertThrows(Exception.class,()->SecureTransport.bindReadOnlyProxy(InetAddress.getLoopbackAddress(),0,server.resolve("web-tls.p12"),password,"web-api.chrdk.space",trust,pin));
        assertThrows(Exception.class,()->SecureTransport.bindProxyTest(wildcard,0,server.resolve("web-tls.p12"),password,"web-api.chrdk.space",trust,pin));
        var listener=SecureTransport.bindReadOnlyProxy(wildcard,0,server.resolve("web-tls.p12"),password,"web-api.chrdk.space",trust,pin);
        java.util.Arrays.fill(password,'\0');
        try (var store=new CommunityStore(root.resolve("community"));
             var service=new ReadOnlyHttpServer(listener,path -> {
                 if (path.equals("/api/news")) return new ReadOnlyHttpServer.Response(200,"application/json","{}".getBytes(StandardCharsets.UTF_8));
                 try { return ForumHttp.route(store,path); } catch (Exception failure) { return null; }
             },pin,5000,3000)) {
            service.start(); var valid=GeneratedCredentialIntegrationTest.client(trust,website,true);
            assertTrue(send(valid,network,service.port(),"GET /api/news HTTP/1.1", "X-Chrdk-Client-IP: 203.0.113.2\r\n").startsWith("HTTP/1.1 200"));
            assertTrue(send(valid,network,service.port(),"GET /api/forum?page=1 HTTP/1.1", "X-Chrdk-Client-IP: 203.0.113.2\r\n").startsWith("HTTP/1.1 200"));
            assertTrue(send(valid,network,service.port(),"GET /api/news HTTP/1.1", "").startsWith("HTTP/1.1 403"));
            assertTrue(send(valid,network,service.port(),"GET /api/news HTTP/1.1", "X-Chrdk-Client-IP: localhost\r\n").startsWith("HTTP/1.1 403"));
            assertTrue(send(valid,network,service.port(),"POST /api/auth/login HTTP/1.1", "X-Chrdk-Client-IP: 203.0.113.2\r\nContent-Length: 2\r\n").startsWith("HTTP/1.1 405"));
            assertThrows(Exception.class,()->send(GeneratedCredentialIntegrationTest.client(trust,website,false),network,service.port(),"GET /api/news HTTP/1.1","X-Chrdk-Client-IP: 203.0.113.2\r\n"));
            assertThrows(Exception.class,()->send(GeneratedCredentialIntegrationTest.client(trust,attacker.resolve("website-private"),true),network,service.port(),"GET /api/news HTTP/1.1","X-Chrdk-Client-IP: 203.0.113.2\r\n"));
        }
    }
    private static String send(SSLContext context,InetAddress host,int port,String request,String headers) throws Exception {
        try (var raw=new Socket(host,port); var socket=(SSLSocket)context.getSocketFactory().createSocket(raw,"web-api.chrdk.space",port,true)) {
            socket.setSoTimeout(5000); var settings=socket.getSSLParameters(); settings.setEndpointIdentificationAlgorithm("HTTPS"); socket.setSSLParameters(settings);
            socket.startHandshake(); socket.getOutputStream().write((request+"\r\nHost: web-api.chrdk.space\r\n"+headers+"\r\n").getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        }
    }
}
