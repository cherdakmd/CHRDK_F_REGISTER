package ru.cherdakmd.chrdkweb;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WebOriginPolicyTest {
    @Test void pinnedSecureOriginAllowsOnlyExactlyOneMatchingOrigin() {
        var policy = new WebOriginPolicy("https://chrdk.ru-mc.ru:8443");
        assertTrue(policy.permits(true,List.of("https://CHRDK.ru-mc.ru:8443")));
        for (String bad : List.of("null", "http://chrdk.ru-mc.ru:8443", "https://chrdk.ru-mc.ru",
                "https://chrdk.ru-mc.ru:443", "https://chrdk.ru-mc.ru:8444", "https://other.ru:8443",
                "https://chrdk.ru-mc.ru.evil.example:8443", "https://chrdk.ru-mc.ru:8443.evil.example",
                "https://chrdk.ru-mc.ru:8443/", "https://chrdk.ru-mc.ru:8443/?x=y",
                "https://chrdk.ru-mc.ru:8443#fragment", "https://x@chrdk.ru-mc.ru:8443",
                "https://chrdk.ru-mc.ru:08443", "https://chrdk.ru-mc.ru:8443 https://evil.example",
                "https://chrdk.ru-mc.ru:8443,https://evil.example", "https://chrdk.ru-mc.ru:8443\r\nX: a"))
            assertFalse(policy.permits(true,List.of(bad)),bad);
        assertFalse(policy.permits(false,List.of("https://chrdk.ru-mc.ru:8443")));
        assertFalse(policy.permits(true,null));
        assertFalse(policy.permits(true,List.of()));
        assertFalse(policy.permits(true,Arrays.asList((String)null)));
        assertFalse(policy.permits(true,List.of("https://chrdk.ru-mc.ru:8443","https://chrdk.ru-mc.ru:8443")));
    }
    @Test void defaultPortIsEquivalentButInvalidConfigurationFailsClosed() {
        var policy=new WebOriginPolicy("https://example.org:443");
        assertTrue(policy.permits(true,List.of("https://example.org")));
        assertTrue(policy.permits(true,List.of("https://example.org:443")));
        for (String invalid : List.of("http://example.org", "https://example.org/", "https://example.org:",
                "https://example.org:0", "https://example.org:65536", "https://example.org:0443",
                "https://example.org.", "https://localhost", "https://example.org@evil.test", "null"))
            assertThrows(IllegalArgumentException.class,() -> new WebOriginPolicy(invalid),invalid);
    }
    @Test void originNeverReplacesSessionOrCsrfAndLogoutRevokes() {
        var policy=new WebOriginPolicy("https://example.org");
        try (var sessions=new WebSessions(2,2)) {
            var principal=new WebSessions.Principal(UUID.randomUUID(),"Steve",0,UUID.randomUUID());
            var issued=sessions.issue(principal,Duration.ofMinutes(2));
            assertTrue(policy.permits(true,List.of("https://example.org")));
            var denied=sessions.issue(principal,Duration.ofMinutes(2));
            assertNull(sessions.authenticate(denied.sessionToken(), ignored -> false));
            assertNull(sessions.authenticate(denied.sessionToken(), ignored -> true));
            assertFalse(sessions.verifyCsrf(issued.sessionToken(),"wrong"));
            assertEquals(principal,sessions.authenticate(issued.sessionToken(), ignored -> true));
            assertTrue(sessions.verifyCsrf(issued.sessionToken(),issued.csrfToken()));
            sessions.revoke(issued.sessionToken());
            assertFalse(sessions.verifyCsrf(issued.sessionToken(),issued.csrfToken()));
            assertNull(sessions.authenticate(issued.sessionToken(), ignored -> true));
        }
    }
}
