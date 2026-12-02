package ru.cherdakmd.chrdkweb;

import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkweb.setup.WebCredentialSetup;
import static org.junit.jupiter.api.Assertions.*;

/** Checks generated identities with actual mTLS, always on a disposable loopback port. */
class GeneratedCredentialIntegrationTest {
    @TempDir Path root;
    @Test void generatedKeysWorkTogetherAndRejectMissingClientCertificate() throws Exception {
        Path output=WebCredentialSetup.generate(root,"web-api.chrdk.space");
        Path server=output.resolve("server"), website=output.resolve("website-private");
        char[] serverPassword=TlsPasswordFile.read(server);
        var trust=ProxyCertificateFile.readServerTrust(server);
        var proxy=ProxyCertificateFile.read(server);
        var listener=SecureTransport.bindProxyTest(InetAddress.getLoopbackAddress(),0,server.resolve("web-tls.p12"),
                serverPassword,"web-api.chrdk.space",trust,proxy);
        java.util.Arrays.fill(serverPassword,'\0');
        assertTrue(listener.getNeedClientAuth());
        try (var service=new ReadOnlyHttpServer(listener,path -> new ReadOnlyHttpServer.Response(200,"text/plain",new byte[]{'o','k'}),5000,3000)) {
            service.start();
            var client=client(trust,website,true);
            assertTrue(request(client,service.port()).startsWith("HTTP/1.1 200"));
            assertThrows(Exception.class,()->request(client(trust,website,false),service.port()));
        }
    }
    private static SSLContext client(KeyStore trust,Path website,boolean withKey) throws Exception {
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
        KeyManagerFactory km=null;
        if (withKey) {
            var keys=KeyStore.getInstance("PKCS12"); keys.load(null,null);
            X509Certificate cert;
            try(var input=Files.newInputStream(website.resolve("proxy-client.pem"))) { cert=(X509Certificate)CertificateFactory.getInstance("X.509").generateCertificate(input); }
            String pem=Files.readString(website.resolve("proxy-client.key")).replace("-----BEGIN PRIVATE KEY-----","").replace("-----END PRIVATE KEY-----","").replaceAll("\\s","");
            var key=KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
            char[] password="test-only".toCharArray(); keys.setKeyEntry("client",key,password,new java.security.cert.Certificate[]{cert});
            km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()); km.init(keys,password);
        }
        var context=SSLContext.getInstance("TLS"); context.init(km==null ? null : km.getKeyManagers(),tm.getTrustManagers(),null); return context;
    }
    private static String request(SSLContext context,int port) throws Exception {
        try (var raw=new Socket(InetAddress.getLoopbackAddress(),port);
             var socket=(SSLSocket)context.getSocketFactory().createSocket(raw,"web-api.chrdk.space",port,true)) {
            socket.setSoTimeout(4000); var options=socket.getSSLParameters(); options.setEndpointIdentificationAlgorithm("HTTPS"); socket.setSSLParameters(options);
            socket.startHandshake(); socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: web-api.chrdk.space\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        }
    }
}
