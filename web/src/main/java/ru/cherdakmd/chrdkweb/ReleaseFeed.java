package ru.cherdakmd.chrdkweb;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Fetches only public GitHub releases. No user-controlled URL or GitHub token. */
final class ReleaseFeed {
    private static final URI SOURCE = URI.create("https://api.github.com/repos/cherdakmd/CHRDK_F_REGISTER/releases?per_page=10");
    private static final String TAG_PREFIX = "https://github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/";
    private static final Pattern TAG = Pattern.compile("[A-Za-z0-9._-]{1,100}");
    private static final Gson GSON = new Gson();
    private volatile String snapshot = "{\"releases\":[]}";

    String json() { return snapshot; }

    void refresh() {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) SOURCE.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            connection.setRequestProperty("User-Agent", "CHRDK-Web-Prototype/0.1");
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            if (connection.getResponseCode() != 200) return;
            byte[] bytes;
            try (var input = connection.getInputStream()) { bytes = input.readNBytes(1_048_577); }
            if (bytes.length > 1_048_576) return;
            snapshot = parse(new String(bytes, StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            // Retain last known good result; do not log response content or credentials.
        } finally { if (connection != null) connection.disconnect(); }
    }

    static String parse(String input) {
        JsonElement root = JsonParser.parseString(input);
        if (!root.isJsonArray()) throw new IllegalArgumentException("Expected release array");
        List<Release> result = new ArrayList<>();
        JsonArray array = root.getAsJsonArray();
        for (JsonElement entry : array) {
            if (!entry.isJsonObject()) continue;
            JsonObject item = entry.getAsJsonObject();
            if (!isBoolean(item, "draft") || !isBoolean(item, "prerelease") || bool(item, "draft")) continue;
            String tag = text(item, "tag_name");
            if (!TAG.matcher(tag).matches()) continue;
            String title = text(item, "name");
            if (title.isBlank()) title = tag;
            if (title.length() > 150) title = title.substring(0, 150);
            String publishedAt = text(item, "published_at");
            if (publishedAt.length() > 40) publishedAt = "";
            // Construct the URL ourselves; do not trust remote html_url.
            result.add(new Release(title, TAG_PREFIX + tag, publishedAt, bool(item, "prerelease")));
            if (result.size() == 3) break;
        }
        return GSON.toJson(new Payload(result));
    }
    private static String text(JsonObject o, String key) {
        try { return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : ""; }
        catch (RuntimeException e) { return ""; }
    }
    private static boolean isBoolean(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() && o.getAsJsonPrimitive(key).isBoolean();
    }
    private static boolean bool(JsonObject o, String key) {
        try { return o.has(key) && !o.get(key).isJsonNull() && o.get(key).getAsBoolean(); }
        catch (RuntimeException e) { return false; }
    }
    record Release(String title, String url, String publishedAt, boolean prerelease) { }
    record Payload(List<Release> releases) { }
}
