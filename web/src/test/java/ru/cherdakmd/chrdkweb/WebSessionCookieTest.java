package ru.cherdakmd.chrdkweb;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WebSessionCookieTest {
    @Test void cookiesAreHostOnlySecureHttpOnlyStrictAndBrowserSessionByDefault() {
        try (var sessions=new WebSessions(2,2)) {
            var principal=new WebSessions.Principal(UUID.randomUUID(),"Alice",0,UUID.randomUUID());
            var issued=sessions.issue(principal,Duration.ofHours(1));
            var cookie=WebSessionCookie.issueSession(issued.sessionToken());
            assertEquals("__Host-chrdk_session="+issued.sessionToken()+"; Path=/; Secure; HttpOnly; SameSite=Strict",cookie);
            assertFalse(cookie.contains("Max-Age=")); assertFalse(cookie.contains("Domain="));
            var remembered=WebSessionCookie.issuePersistent(issued.sessionToken(),Duration.ofHours(1));
            assertEquals(cookie+"; Max-Age=3600",remembered);
            assertEquals("__Host-chrdk_session=; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=0",WebSessionCookie.clear());
            String token=WebSessionCookie.extract(List.of("theme=dark; __Host-chrdk_session="+issued.sessionToken()+"; other=value"));
            assertEquals(principal,sessions.authenticate(token,p -> true));
            sessions.revoke(token);
            assertNull(sessions.authenticate(token,p -> true));
        }
    }
    @Test void rejectsMissingDuplicatesMalformedAndNoncanonicalTokens() {
        try (var sessions=new WebSessions(1,1)) {
            var issued=sessions.issue(new WebSessions.Principal(UUID.randomUUID(),"Alice",0,UUID.randomUUID()),Duration.ofMinutes(1));
            String token=issued.sessionToken(), pair=WebSessionCookie.NAME+"="+token;
            assertEquals(token,WebSessionCookie.extract(List.of(pair)));
            for (List<String> headers : List.of(List.<String>of(),List.of(pair,pair),List.of(pair+"; "+pair),
                    List.of(pair+"; "+WebSessionCookie.NAME+"=bad"),List.of(pair+"; malformed"),
                    List.of(pair+"; invalid name=x"),List.of(pair+"; other=two words"),List.of(pair+";"),
                    List.of(pair+"\r\nX: injection"),List.of(WebSessionCookie.NAME+"="+token+"="),
                    List.of(WebSessionCookie.NAME+"="+token.substring(0,42)+"!"),
                    List.of("x="+"a".repeat(4097)+"; "+pair),List.of("other=value")))
                assertNull(WebSessionCookie.extract(headers));
            assertNull(WebSessionCookie.extract(null));
            assertNull(WebSessionCookie.extract(Arrays.asList((String)null)));
        }
    }
    @Test void persistentLifetimeAndTokenAreBounded() {
        try (var sessions=new WebSessions(1,1)) {
            var issued=sessions.issue(new WebSessions.Principal(UUID.randomUUID(),"Alice",0,UUID.randomUUID()),Duration.ofMinutes(1));
            String token=issued.sessionToken();
            assertTrue(WebSessionCookie.issuePersistent(token,Duration.ofDays(30)).endsWith("Max-Age=2592000"));
            for (Duration duration:List.of(Duration.ZERO,Duration.ofNanos(1),Duration.ofSeconds(-1),Duration.ofDays(31)))
                assertThrows(IllegalArgumentException.class,() -> WebSessionCookie.issuePersistent(token,duration));
            assertThrows(IllegalArgumentException.class,() -> WebSessionCookie.issuePersistent(token,null));
            assertThrows(IllegalArgumentException.class,() -> WebSessionCookie.issueSession("bad"));
            assertThrows(IllegalArgumentException.class,() -> WebSessionCookie.issuePersistent(token+"=",Duration.ofSeconds(1)));
        }
    }
}
