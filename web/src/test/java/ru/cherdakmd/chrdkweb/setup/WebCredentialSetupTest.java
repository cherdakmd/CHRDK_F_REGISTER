package ru.cherdakmd.chrdkweb.setup;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WebCredentialSetupTest {
    @TempDir Path root;
    @Test void createsUniqueMatchingCertificatePairsWithoutOverwriting() throws Exception {
        Path out=WebCredentialSetup.generate(root,"web-api.chrdk.space");
        Path server=out.resolve("server"), website=out.resolve("website-private");
        char[] pass=Files.readString(server.resolve("web-tls-password.txt")).trim().toCharArray();
        KeyStore store=KeyStore.getInstance("PKCS12");
        try(var input=Files.newInputStream(server.resolve("web-tls.p12"))) { store.load(input,pass); }
        var serverCert=(X509Certificate)store.getCertificate("server");
        assertTrue(serverCert.getSubjectAlternativeNames().stream().anyMatch(san -> san.get(0).equals(2) && san.get(1).equals("web-api.chrdk.space")));
        CertificateFactory factory=CertificateFactory.getInstance("X.509");
        X509Certificate serverCa,proxy;
        try(var input=Files.newInputStream(website.resolve("web-server-ca.pem"))) { serverCa=(X509Certificate)factory.generateCertificate(input); }
        try(var input=Files.newInputStream(website.resolve("proxy-client.pem"))) { proxy=(X509Certificate)factory.generateCertificate(input); }
        assertArrayEquals(serverCert.getEncoded(),serverCa.getEncoded());
        assertArrayEquals(Files.readAllBytes(website.resolve("web-server-ca.pem")),Files.readAllBytes(server.resolve("web-server-ca.pem")));
        assertArrayEquals(Files.readAllBytes(website.resolve("proxy-client.pem")),Files.readAllBytes(server.resolve("web-proxy-client.pem")));
        String pem=Files.readString(website.resolve("proxy-client.key")).replace("-----BEGIN PRIVATE KEY-----","").replace("-----END PRIVATE KEY-----","").replaceAll("\\s","");
        var privateKey=KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
        Signature signature=Signature.getInstance("SHA256withRSA"); signature.initSign(privateKey); signature.update(new byte[]{1,2,3}); var signed=signature.sign();
        signature.initVerify(proxy.getPublicKey()); signature.update(new byte[]{1,2,3}); assertTrue(signature.verify(signed));
        assertFalse(Files.exists(out.resolve("temporary")));
        if(Files.getFileStore(root).supportsFileAttributeView("posix")) assertEquals(PosixFilePermissions.fromString("rw-------"),Files.getPosixFilePermissions(website.resolve("proxy-client.key")));
        byte[] before=Files.readAllBytes(server.resolve("web-tls.p12"));
        assertThrows(Exception.class,()->WebCredentialSetup.generate(root,"web-api.chrdk.space"));
        assertArrayEquals(before,Files.readAllBytes(server.resolve("web-tls.p12")));
    }
    @Test void worksInUnicodeFolderWithSpaces() throws Exception {
        Path parent=Files.createDirectory(root.resolve("Папка Чердак с пробелами"));
        Path out=WebCredentialSetup.generate(parent,"web-api.chrdk.space");
        assertTrue(Files.isRegularFile(out.resolve("server/web-tls.p12")));
        assertTrue(Files.isRegularFile(out.resolve("website-private/proxy-client.key")));
    }
    @Test void rejectsAmbiguousHostBeforeCreatingAnything() throws Exception {
        for(String host:new String[]{"https://example.test","a.test:1234","127.0.0.1","example.test/evil","Example.test","example.test.","example test"})
            assertThrows(IllegalArgumentException.class,()->WebCredentialSetup.generate(root,host),host);
        assertFalse(Files.exists(root.resolve("CHRDK-web-credentials")));
    }
}
