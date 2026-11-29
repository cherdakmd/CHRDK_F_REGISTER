package ru.cherdakmd.chrdkweb;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Public GET-only forum routing. Authentication and mutations are not exposed. */
final class ForumHttp {
    private ForumHttp() { }
    static ReadOnlyHttpServer.Response route(CommunityStore store, String target) {
        int separator=target.indexOf('?');
        String path=separator < 0 ? target : target.substring(0,separator);
        if (!path.equals("/api/forum")) return null;
        try {
            String value=separator < 0 ? store.publicJson() : store.publicJson(ForumQuery.parse(target.substring(separator+1)));
            return new ReadOnlyHttpServer.Response(200,"application/json; charset=utf-8",value.getBytes(StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            return new ReadOnlyHttpServer.Response(400,"text/plain; charset=utf-8","Invalid forum query".getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            return new ReadOnlyHttpServer.Response(503,"text/plain; charset=utf-8","Forum unavailable".getBytes(StandardCharsets.UTF_8));
        }
    }
}
