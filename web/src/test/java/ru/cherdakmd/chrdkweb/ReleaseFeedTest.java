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
    @Test void invalidResponseIsNotMistakenForAnEmptyFeed() {
        assertThrows(IllegalArgumentException.class, () -> ReleaseFeed.parse("{}"));
    }
}
