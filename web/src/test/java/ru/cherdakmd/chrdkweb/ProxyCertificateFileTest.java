package ru.cherdakmd.chrdkweb;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.cert.X509Certificate;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ProxyCertificateFileTest {
    @TempDir Path directory;
    @Test void acceptsSingleProtectedCertificateAndRejectsUnsafeInputs() throws Exception {
        var key=directory.resolve("test.p12"); var keys=SecureTransportTest.makeKeys(key);
        Files.setPosixFilePermissions(directory,PosixFilePermissions.fromString("rwx------"));
        Path cert=directory.resolve("web-proxy-client.pem");
        String tool=Path.of(System.getProperty("java.home"),"bin","keytool").toString();
        Process process=new ProcessBuilder(tool,"-exportcert","-rfc","-alias","test","-keystore",key.toString(),
                "-storepass",new String(SecureTransportTest.PASS),"-file",cert.toString()).redirectErrorStream(true).start();
        assertTrue(process.waitFor(30,TimeUnit.SECONDS)); assertEquals(0,process.exitValue());
        Files.setPosixFilePermissions(cert,PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals(keys.getCertificate("test"),ProxyCertificateFile.read(directory));
        String pem=Files.readString(cert);
        Files.writeString(cert,pem+pem); assertThrows(Exception.class,() -> ProxyCertificateFile.read(directory));
        Files.writeString(cert,pem); Files.setPosixFilePermissions(cert,PosixFilePermissions.fromString("rw-rw-r--"));
        assertThrows(Exception.class,() -> ProxyCertificateFile.read(directory));
        Files.setPosixFilePermissions(cert,PosixFilePermissions.fromString("rw-------"));
        Files.setPosixFilePermissions(directory,PosixFilePermissions.fromString("rwxrwx---"));
        assertThrows(Exception.class,() -> ProxyCertificateFile.read(directory));
        Files.setPosixFilePermissions(directory,PosixFilePermissions.fromString("rwx------"));
        Path target=directory.resolve("actual.pem"); Files.move(cert,target); Files.createSymbolicLink(cert,target);
        assertThrows(Exception.class,() -> ProxyCertificateFile.read(directory));
    }
}
