package ru.cherdakmd.chrdkweb;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SecureTransportTest {
    @TempDir Path dir;
    // This is a newly generated throwaway test key, never a deployment credential.
    static final char[] PASS="unit-test-pass".toCharArray();
    static KeyStore makeKeys(Path path) throws Exception {
        String tool=Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process process=new ProcessBuilder(tool,"-genkeypair","-alias","test","-keyalg","RSA","-keysize","2048",
                "-validity","3","-dname","CN=site.example.test","-ext","SAN=dns:site.example.test,dns:*.example.test",
                "-storetype","PKCS12","-keystore",path.toString(),"-storepass",new String(PASS),"-keypass",new String(PASS),"-noprompt")
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(30,TimeUnit.SECONDS));
        assertEquals(0,process.exitValue(),new String(process.getInputStream().readAllBytes(),StandardCharsets.UTF_8));
        try { Files.setPosixFilePermissions(path,PosixFilePermissions.fromString("rw-------")); } catch (UnsupportedOperationException ignored) { }
        KeyStore keys=KeyStore.getInstance("PKCS12");
        try(var input=Files.newInputStream(path)) { keys.load(input,PASS); }
        return keys;
    }
    static KeyStore trust(X509Certificate certificate) throws Exception {
        KeyStore trust=KeyStore.getInstance(KeyStore.getDefaultType()); trust.load(null,null); trust.setCertificateEntry("test",certificate); return trust;
    }
    static SSLContext client(KeyStore trust) throws Exception {
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
        var result=SSLContext.getInstance("TLS"); result.init(null,tm.getTrustManagers(),null); return result;
    }
    static String request(SSLContext context, int port, String host, String request) throws Exception {
        Socket raw=new Socket(InetAddress.getLoopbackAddress(),port);
        try (SSLSocket socket=(SSLSocket)context.getSocketFactory().createSocket(raw,host,port,true)) {
            socket.setSoTimeout(4000); var options=socket.getSSLParameters(); options.setEndpointIdentificationAlgorithm("HTTPS"); socket.setSSLParameters(options);
            socket.startHandshake();
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        }
    }
    @Test void validatesCertificateAndServesOnlyHttpsReadOnly() throws Exception {
        Path key=dir.resolve("test.p12"); var keys=makeKeys(key); var cert=(X509Certificate)keys.getCertificate("test");
        var trust=trust(cert);
        assertTrue(SecureTransport.matchesHostname(cert,"site.example.test"));
        assertTrue(SecureTransport.matchesHostname(cert,"other.example.test"));
        assertFalse(SecureTransport.matchesHostname(cert,"deep.other.example.test"));
        assertFalse(SecureTransport.matchesHostname(cert,"evil.test"));
        assertFalse(SecureTransport.matchesHostname(cert,"127.0.0.1"));
        assertThrows(Exception.class, () -> SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,PASS,"evil.test",trust));
        assertThrows(Exception.class, () -> SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,"wrong-password".toCharArray(),"site.example.test",trust));
        // Self-signed test certificate must NOT pass the platform's production trust store.
        assertThrows(Exception.class, () -> SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,PASS,"site.example.test"));
        Files.setPosixFilePermissions(dir,PosixFilePermissions.fromString("rwx------"));
        Path passwordFile=dir.resolve("web-tls-password.txt"); Files.writeString(passwordFile,"unit-test-pass\n");
        Files.setPosixFilePermissions(passwordFile,PosixFilePermissions.fromString("rw-------"));
        char[] fromFile=TlsPasswordFile.read(dir);
        javax.net.ssl.SSLServerSocket listener;
        try { listener=SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,fromFile,"site.example.test",trust); }
        finally { java.util.Arrays.fill(fromFile,'\0'); }
        try (var server=new ReadOnlyHttpServer(listener, path -> new ReadOnlyHttpServer.Response(200,"text/plain; charset=utf-8","secure".getBytes(StandardCharsets.UTF_8)),3000,2000)) {
            server.start(); SSLContext client=client(trust);
            assertTrue(request(client,server.port(),"site.example.test","GET / HTTP/1.1\r\nHost: site.example.test\r\n\r\n").startsWith("HTTP/1.1 200"));
            assertTrue(request(client,server.port(),"site.example.test","POST / HTTP/1.1\r\nHost: site.example.test\r\nContent-Length: 0\r\n\r\n").startsWith("HTTP/1.1 405"));
            try (var raw=new Socket(InetAddress.getLoopbackAddress(),server.port())) {
                raw.setSoTimeout(4000); raw.getOutputStream().write("GET / HTTP/1.1\r\nHost: site.example.test\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                // JSSE may emit a TLS alert record (0x15) before closing; neither is HTTP.
                try { int first=raw.getInputStream().read(); assertTrue(first == -1 || first == 0x15); }
                catch (java.net.SocketException reset) { /* reset also refuses HTTP */ }
            }
        }
    }
    @Test void posixTlsListenerRestartsAfterClientConnectionButRejectsAnotherActiveListener() throws Exception {
        if (!java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) return;
        Path key=dir.resolve("restart.p12"); var keys=makeKeys(key);
        var trust=trust((X509Certificate)keys.getCertificate("test"));
        var address=InetAddress.getLoopbackAddress();
        var first=SecureTransport.bind(address,0,key,PASS,"site.example.test",trust);
        int port=first.getLocalPort();
        try (var server=new ReadOnlyHttpServer(first,path -> new ReadOnlyHttpServer.Response(200,"text/plain",new byte[]{'x'}),3000,2000)) {
            server.start();
            assertThrows(IOException.class,() -> SecureTransport.bind(address,port,key,PASS,"site.example.test",trust));
            assertTrue(request(client(trust),port,"site.example.test","GET / HTTP/1.1\r\nHost: site.example.test\r\n\r\n").startsWith("HTTP/1.1 200"));
        }
        try (var restarted=SecureTransport.bind(address,port,key,PASS,"site.example.test",trust)) {
            assertEquals(port,restarted.getLocalPort());
        }
    }
    @Test void refusesWorldReadablePrivateKeyFileOnPosix() throws Exception {
        Path key=dir.resolve("test.p12"); var keys=makeKeys(key);
        try { Files.setPosixFilePermissions(key,PosixFilePermissions.fromString("rw-r--r--")); }
        catch (UnsupportedOperationException unsupported) { return; }
        assertThrows(IOException.class, () -> SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,PASS,"site.example.test",trust((X509Certificate)keys.getCertificate("test"))));
    }
}
