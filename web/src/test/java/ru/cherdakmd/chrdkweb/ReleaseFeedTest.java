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
             {"tag_name":"rc.63","name":"Test","draft":false,"prerelease":true,
              "html_url":"https://evil.invalid/","published_at":"2026-01-01T00:00:00Z"}]
            """);
        var list = JsonParser.parseString(json).getAsJsonObject().getAsJsonArray("releases");
        assertEquals(1, list.size());
        var release = list.get(0).getAsJsonObject();
        assertEquals("https://github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/rc.63", release.get("url").getAsString());
        assertTrue(release.get("prerelease").getAsBoolean());
    }
    @Test void invalidResponseIsNotMistakenForAnEmptyFeed() {
        assertThrows(IllegalArgumentException.class, () -> ReleaseFeed.parse("{}"));
    }
}
