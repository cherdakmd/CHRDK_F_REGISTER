package ru.cherdakmd.chrdkweb;

import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

/** Cookie formatting and strict extraction only; not connected to HTTP or authentication. */
final class WebSessionCookie {
    static final String NAME = "__Host-chrdk_session";
    private static final int MAX_HEADER = 4096;
    private static final long MAX_SECONDS = Duration.ofDays(30).toSeconds();
    private static final Pattern COOKIE_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private WebSessionCookie() { }

    /** Browser-session cookie by default. Server-side expiry is still required. */
    static String issueSession(String token) {
        if (!validToken(token)) throw new IllegalArgumentException("Invalid cookie");
        return attributes(token);
    }
    /** Remember-me is opt-in; lifetime must not exceed the independently enforced session TTL. */
    static String issuePersistent(String token, Duration lifetime) {
        if (!validToken(token) || lifetime == null || lifetime.isNegative() || lifetime.isZero()
                || lifetime.compareTo(Duration.ofDays(30)) > 0 || lifetime.toSeconds() < 1)
            throw new IllegalArgumentException("Invalid cookie");
        long maxAge=lifetime.toSeconds();
        if (maxAge > MAX_SECONDS) throw new IllegalArgumentException("Invalid lifetime");
        return attributes(token) + "; Max-Age=" + maxAge;
    }
    static String clear() { return attributes("") + "; Max-Age=0"; }
    private static String attributes(String value) {
        return NAME + "=" + value + "; Path=/; Secure; HttpOnly; SameSite=Strict";
    }

    /**
     * Refuse ambiguous duplicate headers or duplicate session names. Never log the header or token.
     * Cookie presence alone is not authorization: check Core, expiration, Origin and CSRF separately.
     */
    static String extract(List<String> headers) {
        if (headers == null || headers.size() != 1) return null;
        String header = headers.getFirst();
        if (header == null || header.isEmpty() || header.length() > MAX_HEADER) return null;
        for (int i=0; i<header.length(); i++) {
            char c=header.charAt(i);
            if (c < 0x20 || c > 0x7e) return null;
        }
        String found=null;
        for (String part : header.split(";", -1)) {
            String pair=part.strip();
            int equals=pair.indexOf('=');
            if (equals < 1) return null;
            String name=pair.substring(0,equals), value=pair.substring(equals+1);
            if (!COOKIE_NAME.matcher(name).matches() || !cookieValue(value)) return null;
            if (name.equals(NAME)) {
                if (found != null || !validToken(value)) return null;
                found=value;
            }
        }
        return found;
    }
    private static boolean cookieValue(String value) {
        for (int i=0; i<value.length(); i++) {
            char c=value.charAt(i);
            // RFC 6265 cookie-octet, excluding DQUOTE, comma, semicolon and backslash.
            if (!(c == 0x21 || c >= 0x23 && c <= 0x2b || c >= 0x2d && c <= 0x3a
                    || c >= 0x3c && c <= 0x5b || c >= 0x5d && c <= 0x7e)) return false;
        }
        return true;
    }
    private static boolean validToken(String token) {
        if (token == null || token.length()!=43) return false;
        try {
            byte[] bytes=DECODER.decode(token);
            return bytes.length==32 && ENCODER.encodeToString(bytes).equals(token);
        } catch (IllegalArgumentException invalid) { return false; }
    }
}
