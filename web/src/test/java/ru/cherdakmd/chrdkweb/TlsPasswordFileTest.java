package ru.cherdakmd.chrdkweb;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TlsPasswordFileTest {
    @TempDir Path dir;
    private Path write(byte[] value) throws IOException {
        Files.setPosixFilePermissions(dir,PosixFilePermissions.fromString("rwx------"));
        Path file=dir.resolve("web-tls-password.txt");
        Files.write(file,value); Files.setPosixFilePermissions(file,PosixFilePermissions.fromString("rw-------"));
        return file;
    }
    private Path write(String value) throws IOException { return write(value.getBytes(StandardCharsets.UTF_8)); }
    @Test void readsUnicodePasswordWithOptionalTerminalLineEnding() throws Exception {
        for (String suffix : new String[]{"", "\n", "\r\n"}) {
            write("test-пароль !"+suffix);
            char[] pass=TlsPasswordFile.read(dir);
            try { assertArrayEquals("test-пароль !".toCharArray(),pass); }
            finally { Arrays.fill(pass,'\0'); }
        }
    }
    @Test void rejectsMissingOversizedEmptyMalformedAndMultilineFiles() throws Exception {
        assertThrows(IOException.class,() -> TlsPasswordFile.read(dir));
        for (byte[] value : new byte[][] {new byte[0],new byte[4097],"\n".getBytes(StandardCharsets.UTF_8),
                "bad\nline".getBytes(StandardCharsets.UTF_8),"bad\0password".getBytes(StandardCharsets.UTF_8),
                "a".repeat(1025).getBytes(StandardCharsets.UTF_8),new byte[]{(byte)0xc3,(byte)0x28}}) {
            write(value); assertThrows(IOException.class,() -> TlsPasswordFile.read(dir));
        }
    }
    @Test void refusesSharedAccessOrWritableDirectory() throws Exception {
        Path file=write("test-secret");
        Files.setPosixFilePermissions(file,PosixFilePermissions.fromString("rw-r-----"));
        IOException error=assertThrows(IOException.class,() -> TlsPasswordFile.read(dir));
        assertFalse(error.getMessage().contains("test-secret"));
        Files.setPosixFilePermissions(file,PosixFilePermissions.fromString("rw-------"));
        Files.setPosixFilePermissions(dir,PosixFilePermissions.fromString("rwxrwx---"));
        assertThrows(IOException.class,() -> TlsPasswordFile.read(dir));
    }
    @Test void refusesSymbolicLinksEvenWhenTargetIsPrivate() throws Exception {
        Path file=write("test-secret"), target=dir.resolve("secret-copy");
        Files.move(file,target); Files.createSymbolicLink(file,target);
        assertThrows(IOException.class,() -> TlsPasswordFile.read(dir));
        Path link=dir.resolveSibling(dir.getFileName()+"-link");
        try { Files.createSymbolicLink(link,dir); assertThrows(IOException.class,() -> TlsPasswordFile.read(link)); }
        finally { Files.deleteIfExists(link); }
    }
}
