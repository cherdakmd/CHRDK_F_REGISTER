package ru.cherdakmd.chrdkweb;

import java.io.IOException;
import java.net.IDN;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/** Optional direct TLS for the read-only listener, NOT authorization. */
final class SecureTransport {
    private static final long MAX_KEYSTORE_BYTES = 1_048_576;
    private SecureTransport() { }

    static SSLServerSocket bind(InetAddress address, int port, Path store, char[] password, String hostname)
            throws IOException, GeneralSecurityException {
        return bind(address, port, store, password, hostname, null);
    }
    // The non-default trust store overload is exclusively for isolated tests.
    static SSLServerSocket bind(InetAddress address, int port, Path store, char[] password, String hostname, KeyStore trustStore)
            throws IOException, GeneralSecurityException {
        SSLContext context = context(store, password, hostname, trustStore, null);
        return bindListener(address,port,context,false);
    }
    // Isolated integration test only. The configured leaf cert is an exact pin,
    // not a CA authorizing an arbitrary certificate. No public mode enables this yet.
    static SSLServerSocket bindProxyTest(InetAddress address,int port,Path store,char[] password,String hostname,
                                         KeyStore trustStore,X509Certificate proxyCertificate)
            throws IOException,GeneralSecurityException {
        if (address==null || !address.isLoopbackAddress() || proxyCertificate==null)
            throw new GeneralSecurityException("Proxy test requires loopback and a client certificate");
        return bindPinnedProxy(address,port,store,password,hostname,trustStore,proxyCertificate);
    }
    /** Explicit read-only internet-facing proxy, always pinned mTLS; no authentication or write gate. */
    static SSLServerSocket bindReadOnlyProxy(InetAddress address,int port,Path store,char[] password,String hostname,
                                             KeyStore serverTrust,X509Certificate proxyCertificate)
            throws IOException,GeneralSecurityException {
        if (address==null || !address.isAnyLocalAddress() || serverTrust==null || proxyCertificate==null)
            throw new GeneralSecurityException("Read-only proxy requires an explicit wildcard bind and pinned certificates");
        return bindPinnedProxy(address,port,store,password,hostname,serverTrust,proxyCertificate);
    }
    private static SSLServerSocket bindPinnedProxy(InetAddress address,int port,Path store,char[] password,String hostname,
                                                  KeyStore trustStore,X509Certificate proxyCertificate)
            throws IOException,GeneralSecurityException {
        proxyCertificate.checkValidity();
        var pin=proxyCertificate.getEncoded();
        X509TrustManager proxyTrust=new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain,String authType) throws java.security.cert.CertificateException {
                if (chain==null || chain.length!=1 || authType==null || authType.isBlank()
                        || !java.security.MessageDigest.isEqual(pin,chain[0].getEncoded()))
                    throw new java.security.cert.CertificateException("Untrusted proxy");
                chain[0].checkValidity();
            }
            @Override public void checkServerTrusted(X509Certificate[] chain,String authType) throws java.security.cert.CertificateException {
                throw new java.security.cert.CertificateException("Not a server trust manager");
            }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[]{proxyCertificate}; }
        };
        return bindListener(address,port,context(store,password,hostname,trustStore,proxyTrust),true);
    }
    private static SSLServerSocket bindListener(InetAddress address,int port,SSLContext context,boolean requireClient)
            throws IOException {
        SSLServerSocket listener=(SSLServerSocket) context.getServerSocketFactory().createServerSocket();
        try {
            // Unix SO_REUSEADDR permits an immediate restart after connections
            // enter TIME_WAIT, but still rejects a second active listener.
            // Windows has different address-sharing semantics; keep its
            // previous exclusive default rather than enabling port hijacking.
            listener.setReuseAddress(java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
            listener.setEnabledProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
            listener.setNeedClientAuth(requireClient);
            listener.bind(new InetSocketAddress(address,port),32);
            return listener;
        } catch (IOException | RuntimeException e) { listener.close(); throw e; }
    }
    private static SSLContext context(Path path, char[] password, String hostname, KeyStore trustStore, X509TrustManager proxyTrust)
            throws IOException, GeneralSecurityException {
        if (password == null || password.length == 0 || password.length > 1024 || !validHostname(hostname))
            throw new GeneralSecurityException("Invalid TLS configuration");
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_KEYSTORE_BYTES)
            throw new IOException("Invalid TLS key file");
        try {
            Set<PosixFilePermission> permissions=Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
            if (permissions.stream().anyMatch(p -> p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_")))
                throw new IOException("TLS key file must be owner-only");
        } catch (UnsupportedOperationException ignored) { /* operator must check ACL on non-POSIX systems */ }
        byte[] contents;
        try (var stream=Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) { contents=stream.readNBytes((int)MAX_KEYSTORE_BYTES + 1); }
        if (contents.length > MAX_KEYSTORE_BYTES) throw new IOException("Invalid TLS key file");
        KeyStore keys=KeyStore.getInstance("PKCS12");
        try (var stream=new java.io.ByteArrayInputStream(contents)) { keys.load(stream, password); }
        finally { java.util.Arrays.fill(contents, (byte)0); }
        String alias=null; Enumeration<String> aliases=keys.aliases();
        while (aliases.hasMoreElements()) {
            String next=aliases.nextElement();
            if (keys.isKeyEntry(next)) {
                if (alias != null) throw new GeneralSecurityException("Expected exactly one TLS key");
                alias=next;
            }
        }
        if (alias == null || !(keys.getKey(alias,password) instanceof PrivateKey privateKey)) throw new GeneralSecurityException("TLS private key missing");
        Certificate[] rawChain=keys.getCertificateChain(alias);
        if (rawChain == null || rawChain.length == 0 || rawChain.length > 10) throw new GeneralSecurityException("Invalid TLS certificate chain");
        X509Certificate[] chain=new X509Certificate[rawChain.length];
        for (int i=0; i<rawChain.length; i++) {
            if (!(rawChain[i] instanceof X509Certificate x)) throw new GeneralSecurityException("Invalid TLS certificate");
            x.checkValidity(); chain[i]=x;
        }
        if (!matchesHostname(chain[0], hostname)) throw new GeneralSecurityException("TLS certificate does not match configured hostname");
        String keyAlgorithm=chain[0].getPublicKey().getAlgorithm();
        String signatureAlgorithm=switch (keyAlgorithm) { case "RSA" -> "SHA256withRSA"; case "EC" -> "SHA256withECDSA"; default -> throw new GeneralSecurityException("Unsupported TLS key algorithm"); };
        byte[] challenge=new byte[32]; new SecureRandom().nextBytes(challenge);
        Signature signature=Signature.getInstance(signatureAlgorithm);
        signature.initSign(privateKey); signature.update(challenge); byte[] signed=signature.sign();
        signature.initVerify(chain[0].getPublicKey()); signature.update(challenge);
        if (!signature.verify(signed)) throw new GeneralSecurityException("TLS private key mismatch");
        TrustManagerFactory tmf=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore); boolean trusted=false;
        for (var manager : tmf.getTrustManagers()) if (manager instanceof X509TrustManager x509) {
            x509.checkServerTrusted(chain,keyAlgorithm); trusted=true; break;
        }
        if (!trusted) throw new GeneralSecurityException("TLS certificate is not trusted");
        KeyManagerFactory kmf=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keys,password);
        SSLContext context=SSLContext.getInstance("TLS"); context.init(kmf.getKeyManagers(), proxyTrust==null ? null : new javax.net.ssl.TrustManager[]{proxyTrust}, null); return context;
    }
    private static boolean validHostname(String name) {
        if (name == null || name.isEmpty() || name.length()>253 || name.endsWith(".")) return false;
        final String ascii;
        try { ascii=IDN.toASCII(name, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT); }
        catch (IllegalArgumentException e) { return false; }
        if (ascii.length()>253 || !ascii.contains(".")) return false;
        String[] labels=ascii.split("\\.",-1);
        for (String label : labels) if (label.isEmpty() || label.length()>63 || !label.matches("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")) return false;
        // Do not permit a raw IPv4 address; certificates must contain a DNS SAN.
        return !ascii.matches("[0-9.]+");
    }
    static boolean matchesHostname(X509Certificate certificate, String hostname) throws GeneralSecurityException {
        if (!validHostname(hostname)) return false;
        String host=IDN.toASCII(hostname, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        Collection<List<?>> names=certificate.getSubjectAlternativeNames();
        if (names == null) return false;
        for (List<?> name : names) {
            if (name.size()<2 || !(name.get(0) instanceof Integer type) || type != 2 || !(name.get(1) instanceof String value)) continue;
            String pattern=value.toLowerCase(Locale.ROOT);
            if (pattern.startsWith("*.")) {
                String suffix=pattern.substring(2);
                if (!validHostname(suffix) || !host.endsWith("."+suffix)) continue;
                String prefix=host.substring(0,host.length()-suffix.length()-1);
                if (!prefix.isEmpty() && !prefix.contains(".") && !prefix.startsWith("xn--")) return true;
            } else {
                try { if (IDN.toASCII(pattern, IDN.USE_STD3_ASCII_RULES).equalsIgnoreCase(host)) return true; }
                catch (IllegalArgumentException ignored) { }
            }
        }
        return false;
    }
}
