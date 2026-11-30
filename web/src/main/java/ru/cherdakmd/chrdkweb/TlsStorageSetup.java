package ru.cherdakmd.chrdkweb;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Set;

/** Explicit one-time local TLS setup; never prints or exposes generated password contents. */
final class TlsStorageSetup {
    static final String REQUEST="web-tls-setup-request.txt";
    private static final Set<PosixFilePermission> PRIVATE=PosixFilePermissions.fromString("rw-------");
    private TlsStorageSetup() { }

    static void prepare(Path dir) throws IOException {
        if (dir == null || !Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)) throw new IOException("unsafe directory");
        try {
            var perms=Files.getPosixFilePermissions(dir,LinkOption.NOFOLLOW_LINKS);
            if (perms.contains(PosixFilePermission.GROUP_WRITE) || perms.contains(PosixFilePermission.OTHERS_WRITE))
                throw new IOException("unsafe directory permissions");
            var owner=Files.getOwner(dir,LinkOption.NOFOLLOW_LINKS);
            Path request=dir.resolve(REQUEST), key=dir.resolve("web-tls.p12"), pass=dir.resolve("web-tls-password.txt");
            if (!Files.isRegularFile(request,LinkOption.NOFOLLOW_LINKS)
                    || !Files.getOwner(request,LinkOption.NOFOLLOW_LINKS).equals(owner)) throw new IOException("invalid request marker");
            if (!Files.isRegularFile(key,LinkOption.NOFOLLOW_LINKS)
                    || !Files.getOwner(key,LinkOption.NOFOLLOW_LINKS).equals(owner)) throw new IOException("invalid keystore");
            // Re-running protects a replacement keystore, but never overwrites a credential.
            boolean passwordExists=Files.exists(pass,LinkOption.NOFOLLOW_LINKS);
            if (passwordExists && (!Files.isRegularFile(pass,LinkOption.NOFOLLOW_LINKS)
                    || !Files.getPosixFilePermissions(pass,LinkOption.NOFOLLOW_LINKS).equals(PRIVATE)
                    || !Files.getOwner(pass,LinkOption.NOFOLLOW_LINKS).equals(owner))) throw new IOException("unsafe existing password file");
            Files.setPosixFilePermissions(key,PRIVATE);
            if (!Files.getPosixFilePermissions(key,LinkOption.NOFOLLOW_LINKS).equals(PRIVATE)) throw new IOException("cannot protect keystore");
            if (passwordExists) return;
            byte[] random=new byte[32], encoded=null;
            try {
                new SecureRandom().nextBytes(random);
                encoded=Base64.getEncoder().encode(random);
                try (SeekableByteChannel out=Files.newByteChannel(pass,
                        Set.of(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS),
                        PosixFilePermissions.asFileAttribute(PRIVATE))) {
                    ByteBuffer buffer=ByteBuffer.wrap(encoded);
                    while(buffer.hasRemaining()) out.write(buffer);
                }
                if (!Files.isRegularFile(pass,LinkOption.NOFOLLOW_LINKS)
                        || !Files.getPosixFilePermissions(pass,LinkOption.NOFOLLOW_LINKS).equals(PRIVATE)
                        || !Files.getOwner(pass,LinkOption.NOFOLLOW_LINKS).equals(owner)) throw new IOException("cannot protect password file");
            } finally { Arrays.fill(random,(byte)0); if (encoded!=null) Arrays.fill(encoded,(byte)0); }
        } catch (UnsupportedOperationException | SecurityException error) {
            throw new IOException("POSIX permissions unavailable",error);
        }
    }
}
