package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ReleaseFeedTest {
    @Test void draftsAndUnsafeTagsAreExcludedAndUrlsAreNotTrusted() {
        String json = ReleaseFeed.parse("""
            [{"tag_name":"draft","draft":true,"prerelease":false},
             {"tag_name":"missing-flags"},
             {"tag_name":"../../bad","name":"bad","draft":false,"prerelease":false},
             {"tag_name":"rc.63","name":"Test","draft":false,"prerelease":true},
             {"tag_name":"v2.0.25","name":"Stable","draft":false,"prerelease":false,
              "html_url":"https://evil.invalid/","published_at":"2026-01-01T00:00:00Z"}]
            """);
        var list = JsonParser.parseString(json).getAsJsonObject().getAsJsonArray("releases");
        assertEquals(1, list.size());
        var release = list.get(0).getAsJsonObject();
        assertEquals("https://github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/v2.0.25", release.get("url").getAsString());
        assertFalse(release.get("prerelease").getAsBoolean());
    }
    @Test void skipsPrereleasesAcrossPagesAndLimitsResults() {
        var result = new java.util.ArrayList<ReleaseFeed.Release>();
        assertEquals(2, ReleaseFeed.addPage("""
            [{"tag_name":"rc1","draft":false,"prerelease":true},
             {"tag_name":"rc2","draft":false,"prerelease":true}]
            """, result));
        assertTrue(result.isEmpty());
        ReleaseFeed.addPage("""
            [{"tag_name":"v1","draft":false,"prerelease":false},
             {"tag_name":"v2","draft":false,"prerelease":false},
             {"tag_name":"v3","draft":false,"prerelease":false},
             {"tag_name":"v4","draft":false,"prerelease":false}]
            """, result);
        assertEquals(3, result.size());
        assertEquals("https://github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/v1", result.get(0).url());
    }
    @Test void statusDistinguishesLoadingFailureStaleAndRecovery() {
        var feed=new ReleaseFeed();
        assertEquals("loading",payload(feed).get("status").getAsString());
        feed.refresh(page -> { throw new java.io.IOException("offline"); });
        assertEquals("unavailable",payload(feed).get("status").getAsString());
        feed.refresh(page -> "[{\"tag_name\":\"v1\",\"draft\":false,\"prerelease\":false}]");
        assertEquals("ready",payload(feed).get("status").getAsString());
        assertEquals(1,payload(feed).getAsJsonArray("releases").size());
        String fullPage="[" + "{\"tag_name\":\"rc\",\"draft\":false,\"prerelease\":true},".repeat(9)
                + "{\"tag_name\":\"v2\",\"draft\":false,\"prerelease\":false}]";
        feed.refresh(page -> { if (page == 1) return fullPage; throw new java.io.IOException("second page"); });
        assertEquals("stale",payload(feed).get("status").getAsString());
        assertTrue(payload(feed).getAsJsonArray("releases").get(0).getAsJsonObject().get("url").getAsString().endsWith("/v1"));
        feed.refresh(page -> "[]");
        assertEquals("ready",payload(feed).get("status").getAsString());
        assertEquals(0,payload(feed).getAsJsonArray("releases").size());
        feed.refresh(page -> { throw new java.io.IOException("offline"); });
        assertEquals("stale",payload(feed).get("status").getAsString()); // Empty can be a successful snapshot.
    }
    @Test void disablingDuringFetchDiscardsTheOldResult() throws Exception {
        var feed=new ReleaseFeed();
        var started=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        try (var executor=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var pending=executor.submit(() -> feed.refresh(page -> {
                started.countDown();
                if (!release.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
                return "[{\"tag_name\":\"v1\",\"draft\":false,\"prerelease\":false}]";
            }));
            try {
                assertTrue(started.await(5,java.util.concurrent.TimeUnit.SECONDS));
                feed.disable();
                assertEquals("disabled",payload(feed).get("status").getAsString());
                feed.enable();
                assertEquals("loading",payload(feed).get("status").getAsString());
            } finally { release.countDown(); }
            pending.get(5,java.util.concurrent.TimeUnit.SECONDS);
            assertEquals("loading",payload(feed).get("status").getAsString());
            feed.refresh(page -> "[]");
            assertEquals("ready",payload(feed).get("status").getAsString());
            feed.disable();
            feed.refresh(page -> { throw new AssertionError("disabled source fetched"); });
            assertEquals("disabled",payload(feed).get("status").getAsString());
        }
    }
    private static com.google.gson.JsonObject payload(ReleaseFeed feed) {
        return JsonParser.parseString(feed.json()).getAsJsonObject();
    }
    @Test void invalidResponseIsNotMistakenForAnEmptyFeed() {
        assertThrows(IllegalArgumentException.class, () -> ReleaseFeed.parse("{}"));
    }
}
