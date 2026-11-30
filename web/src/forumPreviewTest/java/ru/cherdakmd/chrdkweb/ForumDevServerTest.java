package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Loopback test of the demo adapter and actual CommunityStore/ForumActionApi. */
class ForumDevServerTest {
    @TempDir Path root;
    private final HttpClient client=HttpClient.newHttpClient();
    private String base;
    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base+path)).GET().build(),HttpResponse.BodyHandlers.ofString());
    }
    private HttpResponse<String> post(String body,String origin) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base+"/api/forum-demo"))
                .header("Origin",origin).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    @Test void isolatedPreviewWritesRealStoreAndSurvivesRestart() throws Exception {
        Path data=root.resolve("demo"); String id;
        try (var server=ForumDevServer.start("127.0.0.1",0,data,Path.of("src/main/resources/site"))) {
            base="http://127.0.0.1:"+server.port();
            var first=JsonParser.parseString(get("/api/forum?page=1").body()).getAsJsonObject();
            assertTrue(first.get("interactiveDemo").getAsBoolean()); assertEquals(0,first.get("totalTopics").getAsInt());
            String create="{\"action\":\"create\",\"actor\":\"Alice\",\"title\":\"Тема\",\"body\":\"Текст\",\"category\":\"IDEAS\"}";
            assertEquals(403,post(create,"https://evil.test").statusCode());
            var result=post(create,base); assertEquals(200,result.statusCode());
            id=JsonParser.parseString(result.body()).getAsJsonObject().get("id").getAsString();
            assertEquals(200,post("{\"action\":\"reply\",\"actor\":\"Bob\",\"id\":\""+id+"\",\"body\":\"Ответ\"}",base).statusCode());
            assertEquals(200,post("{\"action\":\"like\",\"actor\":\"Bob\",\"id\":\""+id+"\"}",base).statusCode());
            String edit="{\"action\":\"edit\",\"actor\":\"Alice\",\"id\":\""+id+"\",\"title\":\"Новая тема\",\"body\":\"Новый текст\"}";
            assertEquals(403,post(edit.replace("Alice","Bob"),base).statusCode());
            assertEquals(200,post(edit,base).statusCode());
            assertEquals(403,post("{\"action\":\"delete\",\"actor\":\"Bob\",\"id\":\""+id+"\"}",base).statusCode());
            assertEquals(400,post("{\"action\":\"delete\",\"actor\":\"Alice\",\"id\":\""+id+"\",\"moderator\":true}",base).statusCode());
            var topic=JsonParser.parseString(get("/api/forum?page=1").body()).getAsJsonObject().getAsJsonArray("topics").get(0).getAsJsonObject();
            assertEquals("Alice",topic.get("author").getAsString()); assertEquals("Новая тема",topic.get("title").getAsString()); assertEquals(1,topic.get("likes").getAsInt());
            assertEquals("Ответ",topic.getAsJsonArray("replies").get(0).getAsJsonObject().get("body").getAsString());
        }
        try (var server=ForumDevServer.start("127.0.0.1",0,data,Path.of("src/main/resources/site"))) {
            base="http://127.0.0.1:"+server.port();
            assertTrue(get("/api/forum?page=1").body().contains("Ответ"));
            assertEquals(200,post("{\"action\":\"delete\",\"actor\":\"Alice\",\"id\":\""+id+"\"}",base).statusCode());
            assertEquals(0,JsonParser.parseString(get("/api/forum?page=1").body()).getAsJsonObject().get("totalTopics").getAsInt());
        }
    }
}
