package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChatHttpTest {
    private static String body(ReadOnlyHttpServer.Response response) { return new String(response.body(), StandardCharsets.UTF_8); }
    @Test void unavailableAndStrictRouteHandling() {
        assertNull(ChatHttp.route(null, "/api/forum"));
        assertEquals(503, ChatHttp.route(null, "/api/chat").status());
        assertEquals(400, ChatHttp.route(null, "/api/chat?anything=1").status());
        assertEquals(400, ChatHttp.route(null, "/api/chat?").status());
    }
    @Test void serializesOnlyBufferedPublicMessagesAndExpires() {
        var clock = new java.util.concurrent.atomic.AtomicLong();
        try (var buffer = new GlobalChatBuffer(2, Duration.ofSeconds(1), clock::get)) {
            assertTrue(buffer.append("Alice", "Привет <script>alert(1)</script>"));
            var result = ChatHttp.route(buffer, "/api/chat");
            assertEquals(200, result.status());
            assertEquals("application/json; charset=utf-8", result.type());
            var root = JsonParser.parseString(body(result)).getAsJsonObject();
            assertTrue(root.get("available").getAsBoolean());
            var messages = root.getAsJsonArray("messages");
            assertEquals(1, messages.size());
            var message = messages.get(0).getAsJsonObject();
            assertEquals(2, message.size());
            assertEquals("Alice", message.get("playerName").getAsString());
            assertEquals("Привет <script>alert(1)</script>", message.get("text").getAsString());
            clock.set(Duration.ofSeconds(1).toNanos());
            assertTrue(JsonParser.parseString(body(ChatHttp.route(buffer, "/api/chat"))).getAsJsonObject().getAsJsonArray("messages").isEmpty());
            buffer.close();
            assertEquals(503, ChatHttp.route(buffer, "/api/chat").status());
        }
    }
}
