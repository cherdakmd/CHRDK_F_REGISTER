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
    private static final String SOURCE = "https://api.github.com/repos/cherdakmd/CHRDK_F_REGISTER/releases?per_page=10&page=";
    private static final int MAX_PAGES = 5;
    private static final String TAG_PREFIX = "https://github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/";
    private static final Pattern TAG = Pattern.compile("[A-Za-z0-9._-]{1,100}");
    private static final Gson GSON = new Gson();
    private volatile Payload snapshot = new Payload(List.of(), "loading");
    private long generation;

    String json() { return GSON.toJson(snapshot); }

    synchronized void disable() { generation++; snapshot = new Payload(List.of(), "disabled"); }
    synchronized void enable() { generation++; snapshot = new Payload(List.of(), "loading"); }
    void refresh() { refresh(ReleaseFeed::fetchPage); }
    @FunctionalInterface interface PageFetcher { String fetch(int page) throws Exception; }

    // Injection only for deterministic tests; the running plugin uses the fixed GitHub URL.
    void refresh(PageFetcher fetcher) {
        final long started;
        synchronized (this) {
            if ("disabled".equals(snapshot.status())) return;
            started = generation;
        }
        List<Release> releases = new ArrayList<>();
        boolean success = false;
        try {
            // Limit work and network requests even if a repository has many prereleases.
            for (int page = 1; page <= MAX_PAGES && releases.size() < 3; page++) {
                String response = fetcher.fetch(page);
                if (addPage(response, releases) < 10) break;
            }
            success = true;
        } catch (Exception ignored) {
            // A failed later page must not replace a complete last-known-good snapshot.
        }
        synchronized (this) {
            if (started != generation) return; // Disabled/re-enabled while the request was in flight.
            if (success) snapshot = new Payload(List.copyOf(releases), "ready");
            else {
                boolean hadSuccess = "ready".equals(snapshot.status()) || "stale".equals(snapshot.status());
                snapshot = new Payload(snapshot.releases(), hadSuccess ? "stale" : "unavailable");
            }
        }
    }

    private static String fetchPage(int page) throws java.io.IOException {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) URI.create(SOURCE + page).toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            connection.setRequestProperty("User-Agent", "CHRDK-Web/0.2");
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            if (connection.getResponseCode() != 200) throw new java.io.IOException("Release source unavailable");
            byte[] bytes;
            try (var input = connection.getInputStream()) { bytes = input.readNBytes(1_048_577); }
            if (bytes.length > 1_048_576) throw new java.io.IOException("Release response too large");
            return new String(bytes, StandardCharsets.UTF_8);
        } finally { if (connection != null) connection.disconnect(); }
    }

    static String parse(String input) {
        List<Release> releases = new ArrayList<>();
        addPage(input, releases);
        return GSON.toJson(new Payload(List.copyOf(releases), "ready"));
    }

    // Returns the number of entries on the page, not just the number accepted.
    static int addPage(String input, List<Release> result) {
        JsonElement root = JsonParser.parseString(input);
        if (!root.isJsonArray()) throw new IllegalArgumentException("Expected release array");
        JsonArray array = root.getAsJsonArray();
        for (JsonElement entry : array) {
            if (result.size() >= 3) break;
            if (!entry.isJsonObject()) continue;
            JsonObject item = entry.getAsJsonObject();
            if (!isBoolean(item, "draft") || !isBoolean(item, "prerelease") || bool(item, "draft") || bool(item, "prerelease")) continue;
            String tag = text(item, "tag_name");
            if (!TAG.matcher(tag).matches()) continue;
            String title = text(item, "name");
            if (title.isBlank()) title = tag;
            if (title.length() > 150) title = title.substring(0, 150);
            String publishedAt = text(item, "published_at");
            if (publishedAt.length() > 40) publishedAt = "";
            // Construct the URL ourselves; do not trust remote html_url.
            result.add(new Release(title, TAG_PREFIX + tag, publishedAt, false));
        }
        return array.size();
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
    record Payload(List<Release> releases, String status) { }
}
