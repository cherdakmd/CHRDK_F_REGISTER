package ru.cherdakmd.chrdkweb;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.Set;

/** Optional fixed-path key password file for TLS. Never logs the file contents. */
final class TlsPasswordFile {
    private static final int MAX_BYTES=4096;
    private TlsPasswordFile() { }

    /** Caller must clear the returned array. Any error must abort TLS startup, not downgrade to HTTP. */
    static char[] read(Path directory) throws IOException {
        if (directory == null || !Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("TLS password directory unavailable");
        Path file=directory.resolve("web-tls-password.txt");
        if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) throw new IOException("TLS password file unavailable");
        try {
            Set<PosixFilePermission> dirPermissions=Files.getPosixFilePermissions(directory,LinkOption.NOFOLLOW_LINKS);
            Set<PosixFilePermission> filePermissions=Files.getPosixFilePermissions(file,LinkOption.NOFOLLOW_LINKS);
            if (dirPermissions.contains(PosixFilePermission.GROUP_WRITE) || dirPermissions.contains(PosixFilePermission.OTHERS_WRITE)
                    || filePermissions.stream().anyMatch(p -> p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_"))
                    || !Files.getOwner(directory,LinkOption.NOFOLLOW_LINKS).equals(Files.getOwner(file,LinkOption.NOFOLLOW_LINKS)))
                throw new IOException("TLS password file permissions are unsafe");
        } catch (UnsupportedOperationException unsupported) {
            throw new IOException("TLS password file requires POSIX permissions",unsupported);
        }
        byte[] bytes;
        try (var input=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) { bytes=input.readNBytes(MAX_BYTES+1); }
        try {
            if (bytes.length==0 || bytes.length>MAX_BYTES) throw new IOException("Invalid TLS password file size");
            CharBuffer decoded;
            try {
                decoded=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes));
            } catch (CharacterCodingException invalid) { throw new IOException("Invalid TLS password encoding",invalid); }
            try {
                int count=decoded.remaining();
                if (count>0 && decoded.get(count-1)=='\n') { count--; if (count>0 && decoded.get(count-1)=='\r') count--; }
                if (count<1 || count>1024) throw new IOException("Invalid TLS password length");
                char[] result=new char[count];
                for (int i=0;i<count;i++) {
                    char c=decoded.get(i);
                    if (c=='\0' || c=='\n' || c=='\r') { Arrays.fill(result,'\0'); throw new IOException("Invalid TLS password characters"); }
                    result[i]=c;
                }
                return result;
            } finally { if (decoded.hasArray()) Arrays.fill(decoded.array(),'\0'); }
        } finally { Arrays.fill(bytes,(byte)0); }
    }
}
