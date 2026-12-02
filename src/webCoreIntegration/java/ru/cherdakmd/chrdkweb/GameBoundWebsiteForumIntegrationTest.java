package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.GameBoundSeparateWebsiteTestGateway;
import static org.junit.jupiter.api.Assertions.*;

/** Real Core store + mock game connection + test journal + real forum, in-process only. */
class GameBoundWebsiteForumIntegrationTest {
    @TempDir Path root;
    private static final String ORIGIN="https://site.example.test";
    private static WebLoginApi.Result login(LocalWebRuntime runtime,String password) {
        String body="{\"name\":\"Alice\",\"password\":\""+password+"\",\"totp\":\"\",\"remember\":false}";
        return runtime.login.post(new WebLoginApi.Request(true,List.of(ORIGIN),"application/json",body.getBytes(StandardCharsets.UTF_8),InetAddress.getLoopbackAddress()));
    }
    private static ForumActionApi.Request request(WebLoginApi.Result logged,String body) {
        String cookie=logged.setCookie().split(";",2)[0];
        String csrf=JsonParser.parseString(logged.json()).getAsJsonObject().get("csrf").getAsString();
        return new ForumActionApi.Request(true,List.of(ORIGIN),List.of(cookie),List.of(csrf),"application/json",body.getBytes(StandardCharsets.UTF_8));
    }
    @Test void gameBindingSeparateLoginAndForumSurviveRestartAndRespectRevocation() throws Exception {
        UUID gameId=UUID.randomUUID(); String create="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Связанная тема\",\"body\":\"Текст\"}";
        String topic;
        try (var core=new GameBoundSeparateWebsiteTestGateway(root,gameId,false); var store=new CommunityStore(root.resolve("forum"));
             var runtime=new LocalWebRuntime(core,store,ORIGIN)) {
            assertTrue(core.simulateGameBinding("separate-website-password"));
            assertEquals(403,login(runtime,"synthetic-game-password").status());
            var logged=login(runtime,"separate-website-password"); assertEquals(200,logged.status());
            var result=runtime.forum.post(request(logged,create)); assertEquals(200,result.status());
            topic=JsonParser.parseString(result.json()).getAsJsonObject().get("id").getAsString();
        }
        try (var core=new GameBoundSeparateWebsiteTestGateway(root,gameId,true); var store=new CommunityStore(root.resolve("forum"));
             var runtime=new LocalWebRuntime(core,store,ORIGIN)) {
            assertTrue(store.publicJson().contains("Связанная тема"));
            var logged=login(runtime,"separate-website-password"); assertEquals(200,logged.status());
            String reply="{\"action\":\"reply\",\"topicId\":\""+topic+"\",\"body\":\"Ответ после перезапуска\"}";
            assertEquals(200,runtime.forum.post(request(logged,reply)).status());
            core.setForumBanned(true); assertEquals(403,runtime.forum.post(request(logged,reply)).status());
            core.setForumBanned(false); core.resetGameAccount();
            assertEquals(403,runtime.forum.post(request(logged,reply)).status());
        }
        try (var restored=new CommunityStore(root.resolve("forum"))) {
            assertTrue(restored.publicJson().contains("Ответ после перезапуска"));
        }
    }
}
