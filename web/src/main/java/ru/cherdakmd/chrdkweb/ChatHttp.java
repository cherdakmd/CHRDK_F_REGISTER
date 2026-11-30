package ru.cherdakmd.chrdkweb;

import com.google.gson.Gson;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Read-only chat snapshot endpoint. The running plugin supplies no source until it is verified. */
final class ChatHttp {
    private static final Gson GSON = new Gson();
    private ChatHttp() { }
    private record Payload(boolean available, List<GlobalChatBuffer.Message> messages) { }

    static ReadOnlyHttpServer.Response route(GlobalChatBuffer source, String target) {
        int separator = target.indexOf('?');
        String path = separator < 0 ? target : target.substring(0, separator);
        if (!path.equals("/api/chat")) return null;
        if (separator >= 0) return response(400, "{\"error\":\"invalid query\"}");
        List<GlobalChatBuffer.Message> messages = source == null ? null : source.snapshotIfOpen();
        if (messages == null) return response(503, "{\"error\":\"unavailable\"}");
        return response(200, GSON.toJson(new Payload(true, messages)));
    }
    private static ReadOnlyHttpServer.Response response(int status, String body) {
        return new ReadOnlyHttpServer.Response(status, "application/json; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }
}
