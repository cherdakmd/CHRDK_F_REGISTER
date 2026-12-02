package ru.cherdakmd.chrdkweb;

/** The public read-only proxy is explicitly opt-in and cannot expose the local test runtime. */
final class PublicProxyPolicy {
    private PublicProxyPolicy() { }
    static boolean allows(String host,boolean tls,boolean publicOptIn,boolean localTest,boolean proxyTest) {
        return tls && publicOptIn && !localTest && !proxyTest && ("0.0.0.0".equals(host) || "::".equals(host));
    }
}
