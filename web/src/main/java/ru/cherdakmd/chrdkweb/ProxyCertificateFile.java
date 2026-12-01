package ru.cherdakmd.chrdkweb;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

/** Exact client-certificate pin for the loopback-only proxy integration test. */
final class ProxyCertificateFile {
    private static final int MAX_BYTES=16384;
    private ProxyCertificateFile() { }
    static X509Certificate read(Path directory) throws IOException,GeneralSecurityException {
        if (directory==null || !Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Proxy certificate directory unavailable");
        Path file=directory.resolve("web-proxy-client.pem");
        if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Proxy certificate unavailable");
        try {
            var dir=Files.getPosixFilePermissions(directory,LinkOption.NOFOLLOW_LINKS);
            var mode=Files.getPosixFilePermissions(file,LinkOption.NOFOLLOW_LINKS);
            if (dir.contains(PosixFilePermission.GROUP_WRITE) || dir.contains(PosixFilePermission.OTHERS_WRITE)
                    || mode.contains(PosixFilePermission.GROUP_WRITE) || mode.contains(PosixFilePermission.OTHERS_WRITE)
                    || !Files.getOwner(directory,LinkOption.NOFOLLOW_LINKS).equals(Files.getOwner(file,LinkOption.NOFOLLOW_LINKS)))
                throw new IOException("Proxy certificate permissions are unsafe");
        } catch (UnsupportedOperationException e) { throw new IOException("Proxy test requires POSIX permissions",e); }
        byte[] bytes;
        try (var input=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) { bytes=input.readNBytes(MAX_BYTES+1); }
        if (bytes.length==0 || bytes.length>MAX_BYTES) throw new IOException("Invalid proxy certificate size");
        var certificates=CertificateFactory.getInstance("X.509").generateCertificates(new ByteArrayInputStream(bytes));
        if (certificates.size()!=1 || !(certificates.iterator().next() instanceof X509Certificate certificate))
            throw new GeneralSecurityException("Expected one proxy certificate");
        certificate.checkValidity();
        return certificate;
    }
}
