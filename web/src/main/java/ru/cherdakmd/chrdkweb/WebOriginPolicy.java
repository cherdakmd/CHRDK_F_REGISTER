package ru.cherdakmd.chrdkweb;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Isolated future write-request guard. Not wired to the read-only HTTP server. */
final class WebOriginPolicy {
    private static final Pattern HOST = Pattern.compile("(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");
    private record Origin(String host, int port) { }
    private final Origin expected;

    /** Configuration is an explicitly trusted public HTTPS origin, never a request Host header. */
    WebOriginPolicy(String configuredOrigin) {
        expected = parse(configuredOrigin);
        if (expected == null) throw new IllegalArgumentException("Invalid configured HTTPS origin");
    }

    /**
     * secureTransport is a server-side transport property, never a forwarded request header.
     * Reject absent, duplicated, multiple or opaque Origins; callers must also authenticate,
     * verify a session-bound CSRF token, enforce permissions and handle concurrent revocation.
     */
    boolean permits(boolean secureTransport, List<String> originHeaders) {
        if (!secureTransport || originHeaders == null || originHeaders.size() != 1) return false;
        return expected.equals(parse(originHeaders.getFirst()));
    }

    private static Origin parse(String value) {
        if (value == null || value.length() > 300 || value.isEmpty()) return null;
        try {
            URI uri = new URI(value);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || uri.getRawPath() == null || !uri.getRawPath().isEmpty()) return null;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (!HOST.matcher(host).matches()) return null;
            int port = uri.getPort();
            if (port < -1 || port == 0 || port > 65535) return null;
            // Reject ambiguous authority, empty port, escaping and noncanonical numeric ports.
            String authority = host + (port == -1 ? "" : ":" + port);
            if (!authority.equalsIgnoreCase(uri.getRawAuthority())) return null;
            return new Origin(host, port == -1 ? 443 : port);
        } catch (java.net.URISyntaxException | IllegalArgumentException invalid) { return null; }
    }
}
