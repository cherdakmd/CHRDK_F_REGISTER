package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.SeparateWebsitePasswordTestGateway;
import static org.junit.jupiter.api.Assertions.*;

/** Synthetic in-process site password, web session and disk forum. Not production or HTTP. */
class SeparateWebsiteForumIntegrationTest {
    @TempDir Path root;
    private static final String ORIGIN="https://site.example.test";
    private static WebLoginApi.Result login(LocalWebRuntime runtime,String password) {
        String body="{\"name\":\"Alice\",\"password\":\""+password+"\",\"totp\":\"\",\"remember\":false}";
        return runtime.login.post(new WebLoginApi.Request(true,List.of(ORIGIN),"application/json",body.getBytes(StandardCharsets.UTF_8),InetAddress.getLoopbackAddress()));
    }
    private static ForumActionApi.Request request(String cookie,String csrf,String body) {
        return new ForumActionApi.Request(true,List.of(ORIGIN),List.of(cookie),List.of(csrf),"application/json",body.getBytes(StandardCharsets.UTF_8));
    }
    @Test void forumBanDuringStagedPublicationPreventsCommit() throws Exception {
        try (var core=new SeparateWebsitePasswordTestGateway(); var store=new CommunityStore(root.resolve("race"));
             var runtime=new LocalWebRuntime(core,store,ORIGIN,() -> core.setForumBanned(true))) {
            assertTrue(core.bind(core.simulateAuthenticatedGamePlayer(),"separate-website-password"));
            var logged=login(runtime,"separate-website-password"); assertEquals(200,logged.status());
            String cookie=logged.setCookie().split(";",2)[0];
            String csrf=JsonParser.parseString(logged.json()).getAsJsonObject().get("csrf").getAsString();
            String create="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Revoked topic\",\"body\":\"Text\"}";
            assertEquals(403,runtime.forum.post(request(cookie,csrf,create)).status());
            assertFalse(store.publicJson().contains("Revoked topic"));
        }
        try (var restored=new CommunityStore(root.resolve("race"))) {
            assertFalse(restored.publicJson().contains("Revoked topic"));
        }
    }
    @Test void separatePasswordCanCreateAndReplyAndRevokedSessionsCannotWrite() throws Exception {
        try (var core=new SeparateWebsitePasswordTestGateway(); var store=new CommunityStore(root.resolve("forum"));
             var runtime=new LocalWebRuntime(core,store,ORIGIN)) {
            assertTrue(core.bind(core.simulateAuthenticatedGamePlayer(),"separate-website-password"));
            var logged=login(runtime,"separate-website-password"); assertEquals(200,logged.status());
            String cookie=logged.setCookie().split(";",2)[0];
            String csrf=JsonParser.parseString(logged.json()).getAsJsonObject().get("csrf").getAsString();
            String create="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Тестовая тема\",\"body\":\"Текст\"}";
            assertEquals(403,runtime.forum.post(request(cookie,"x".repeat(43),create)).status());
            var created=runtime.forum.post(request(cookie,csrf,create)); assertEquals(200,created.status());
            String topic=JsonParser.parseString(created.json()).getAsJsonObject().get("id").getAsString();
            String reply="{\"action\":\"reply\",\"topicId\":\""+topic+"\",\"body\":\"Ответ игрока\"}";
            assertEquals(200,runtime.forum.post(request(cookie,csrf,reply)).status());
            core.setForumBanned(true); assertEquals(403,runtime.forum.post(request(cookie,csrf,reply)).status());
            core.setForumBanned(false);
            assertTrue(core.bind(core.simulateAuthenticatedGamePlayer(),"replacement-website-password"));
            assertEquals(403,runtime.forum.post(request(cookie,csrf,reply)).status());
            assertTrue(store.publicJson().contains("Ответ игрока"));
        }
        try (var restored=new CommunityStore(root.resolve("forum"))) {
            assertTrue(restored.publicJson().contains("Тестовая тема"));
            assertTrue(restored.publicJson().contains("Ответ игрока"));
        }
    }
}
