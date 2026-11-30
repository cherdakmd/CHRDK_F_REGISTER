package ru.cherdakmd.chrdkweb;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

/** Opt-in metadata-only diagnostic. Does not open, create, modify or disclose file contents. */
final class TlsStorageDiagnostics {
    static final String PROBE = "web-tls-permissions-probe.txt";
    private TlsStorageDiagnostics() { }

    record Result(String directory, String probe, String keystore, String password) { }

    static Result inspect(Path directory) {
        try {
            if (directory == null || !Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS))
                return new Result("unsafe", "unknown", "unknown", "unknown");
            Set<PosixFilePermission> permissions=Files.getPosixFilePermissions(directory,LinkOption.NOFOLLOW_LINKS);
            boolean directorySafe=!permissions.contains(PosixFilePermission.GROUP_WRITE)
                    && !permissions.contains(PosixFilePermission.OTHERS_WRITE);
            return new Result(directorySafe ? "ok" : "unsafe", file(directory, PROBE), file(directory, "web-tls.p12"), file(directory, "web-tls-password.txt"));
        } catch (IOException | UnsupportedOperationException | SecurityException error) {
            return new Result("unknown", "unknown", "unknown", "unknown");
        }
    }
    private static String file(Path directory, String name) throws IOException {
        Path path=directory.resolve(name);
        if (!Files.exists(path,LinkOption.NOFOLLOW_LINKS)) return "missing";
        if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) return "unsafe";
        Set<PosixFilePermission> permissions=Files.getPosixFilePermissions(path,LinkOption.NOFOLLOW_LINKS);
        if (!permissions.contains(PosixFilePermission.OWNER_READ) || !Files.isReadable(path)
                || permissions.stream().anyMatch(p -> p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_"))
                || !Files.getOwner(path,LinkOption.NOFOLLOW_LINKS).equals(Files.getOwner(directory,LinkOption.NOFOLLOW_LINKS))) return "unsafe";
        return "ok";
    }
}
