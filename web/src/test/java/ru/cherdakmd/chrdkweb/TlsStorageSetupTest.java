package ru.cherdakmd.chrdkweb;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TlsStorageSetupTest {
    @TempDir Path dir;
    private void files() throws IOException {
        Files.setPosixFilePermissions(dir,PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.writeString(dir.resolve(TlsStorageSetup.REQUEST),"non-secret");
        Files.writeString(dir.resolve("web-tls.p12"),"dummy");
        Files.setPosixFilePermissions(dir.resolve("web-tls.p12"),PosixFilePermissions.fromString("rw-r--r--"));
    }
    @Test void createsPrivatePasswordOnceAndProtectsReplacementKeystore() throws Exception {
        files(); TlsStorageSetup.prepare(dir);
        Path pass=dir.resolve("web-tls-password.txt"), key=dir.resolve("web-tls.p12");
        var privatePerms=PosixFilePermissions.fromString("rw-------");
        assertEquals(privatePerms,Files.getPosixFilePermissions(pass));
        assertEquals(privatePerms,Files.getPosixFilePermissions(key));
        byte[] original=Files.readAllBytes(pass);
        assertEquals(32,java.util.Base64.getDecoder().decode(original).length);
        Files.setPosixFilePermissions(key,PosixFilePermissions.fromString("rw-r--r--"));
        TlsStorageSetup.prepare(dir);
        assertArrayEquals(original,Files.readAllBytes(pass));
        assertEquals(privatePerms,Files.getPosixFilePermissions(key));
    }
    @Test void refusesUnsafeDirectoryAndExistingPasswordWithoutChangingAnything() throws Exception {
        files(); Path pass=dir.resolve("web-tls-password.txt"), key=dir.resolve("web-tls.p12");
        Files.writeString(pass,"existing"); Files.setPosixFilePermissions(pass,PosixFilePermissions.fromString("rw-r--r--"));
        assertThrows(IOException.class,() -> TlsStorageSetup.prepare(dir));
        assertEquals("existing",Files.readString(pass));
        assertEquals(PosixFilePermissions.fromString("rw-r--r--"),Files.getPosixFilePermissions(key));
        Files.delete(pass); Files.setPosixFilePermissions(dir,PosixFilePermissions.fromString("rwxrwx---"));
        assertThrows(IOException.class,() -> TlsStorageSetup.prepare(dir));
        assertFalse(Files.exists(pass));
    }
    @Test void rejectsLinksAndMissingMarker() throws Exception {
        files(); Path marker=dir.resolve(TlsStorageSetup.REQUEST), key=dir.resolve("web-tls.p12"), pass=dir.resolve("web-tls-password.txt");
        Files.delete(marker); assertThrows(IOException.class,() -> TlsStorageSetup.prepare(dir));
        Files.writeString(marker,"ok"); Files.delete(key); Files.createSymbolicLink(key,marker);
        assertThrows(IOException.class,() -> TlsStorageSetup.prepare(dir));
        Files.delete(key); Files.writeString(key,"dummy"); Files.createSymbolicLink(pass,marker);
        assertThrows(IOException.class,() -> TlsStorageSetup.prepare(dir));
    }
}
