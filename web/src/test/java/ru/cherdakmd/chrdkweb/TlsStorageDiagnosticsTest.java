package ru.cherdakmd.chrdkweb;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TlsStorageDiagnosticsTest {
    @TempDir Path dir;
    @Test void checksMetadataWithoutReadingOrModifyingFiles() throws Exception {
        Files.setPosixFilePermissions(dir,PosixFilePermissions.fromString("rwxr-xr-x"));
        Path probe=dir.resolve(TlsStorageDiagnostics.PROBE), store=dir.resolve("web-tls.p12");
        Files.writeString(probe,"marker"); Files.writeString(store,"not a real keystore");
        Files.setPosixFilePermissions(probe,PosixFilePermissions.fromString("rw-------"));
        Files.setPosixFilePermissions(store,PosixFilePermissions.fromString("rw-------"));
        assertEquals(new TlsStorageDiagnostics.Result("ok","ok","ok","missing"),TlsStorageDiagnostics.inspect(dir));
        assertEquals("not a real keystore",Files.readString(store));
        Files.setPosixFilePermissions(store,PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals("unsafe",TlsStorageDiagnostics.inspect(dir).keystore());
        Files.setPosixFilePermissions(probe,PosixFilePermissions.fromString("rw-r-----"));
        assertEquals("unsafe",TlsStorageDiagnostics.inspect(dir).probe());
        Files.setPosixFilePermissions(probe,PosixFilePermissions.fromString("---------"));
        assertEquals("unsafe",TlsStorageDiagnostics.inspect(dir).probe());
        Files.setPosixFilePermissions(dir,PosixFilePermissions.fromString("rwxrwx---"));
        assertEquals("unsafe",TlsStorageDiagnostics.inspect(dir).directory());
    }
    @Test void reportsMissingAndSymbolicLinksWithoutFollowingThem() throws Exception {
        Files.setPosixFilePermissions(dir,PosixFilePermissions.fromString("rwx------"));
        assertEquals(new TlsStorageDiagnostics.Result("ok","missing","missing","missing"),TlsStorageDiagnostics.inspect(dir));
        Path target=dir.resolve("target"); Files.writeString(target,"test");
        Files.createSymbolicLink(dir.resolve(TlsStorageDiagnostics.PROBE),target);
        Files.createSymbolicLink(dir.resolve("web-tls.p12"),target);
        assertEquals(new TlsStorageDiagnostics.Result("ok","unsafe","unsafe","missing"),TlsStorageDiagnostics.inspect(dir));
    }
}
