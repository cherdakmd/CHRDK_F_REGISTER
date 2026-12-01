package ru.cherdakmd.chrdkweb;

/** Restricts the experimental Core bridge to a direct TLS loopback listener. */
final class LocalWebPolicy {
    private LocalWebPolicy() { }
    static boolean allows(String host,boolean tls,String hostname,int port,String origin) {
        if (!tls || !("127.0.0.1".equals(host) || "::1".equals(host)) || hostname==null
                || port<1024 || port>65535 || origin==null || !origin.equals("https://"+hostname+":"+port)) return false;
        try { new WebOriginPolicy(origin); return true; }
        catch (IllegalArgumentException invalid) { return false; }
    }
    static boolean allowsProxy(String host,boolean tls,int port,String origin) {
        if (!tls || !("127.0.0.1".equals(host) || "::1".equals(host)) || port<1024 || port>65535) return false;
        try { new WebOriginPolicy(origin); return true; }
        catch (IllegalArgumentException invalid) { return false; }
    }

}
