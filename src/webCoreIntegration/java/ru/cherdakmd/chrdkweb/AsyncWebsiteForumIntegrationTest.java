package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.AsyncWebsiteSessionTestGateway;
import static org.junit.jupiter.api.Assertions.*;

/** Synthetic Core/game identity + production-source journal + in-process forum, not deployed. */
class AsyncWebsiteForumIntegrationTest {
    @TempDir Path root;
    private static final String ORIGIN="https://site.example.test", OLD="synthetic-site-password", NEW="replacement-site-password";
    private static WebLoginApi.Result login(AsyncWebsiteForumTestRuntime runtime,String password) {
        String body="{\"name\":\"Alice\",\"password\":\""+password+"\",\"totp\":\"\",\"remember\":false}";
        return runtime.login.post(new WebLoginApi.Request(true,List.of(ORIGIN),"application/json",body.getBytes(StandardCharsets.UTF_8),InetAddress.getLoopbackAddress()));
    }
    private static ForumActionApi.Request request(WebLoginApi.Result logged,String body) {
        String cookie=logged.setCookie().split(";",2)[0];
        String csrf=JsonParser.parseString(logged.json()).getAsJsonObject().get("csrf").getAsString();
        return new ForumActionApi.Request(true,List.of(ORIGIN),List.of(cookie),List.of(csrf),"application/json",body.getBytes(StandardCharsets.UTF_8));
    }
    private static boolean bind(AsyncWebsiteSessionTestGateway core,String password) {
        try { return core.bind("Alice",core.simulateGameCode(),password); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    private static final String CREATE="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Synthetic topic\",\"body\":\"Text\"}";
    @Test void gameBoundLoginAndForumSurviveRestartWithSeparatePassword() throws Exception {
        UUID gameId=UUID.randomUUID(); String topic; WebLoginApi.Result old;
        try (var core=new AsyncWebsiteSessionTestGateway(root,gameId,false); var store=new CommunityStore(root.resolve("forum"));
             var runtime=new AsyncWebsiteForumTestRuntime(core,store,ORIGIN,() -> { },() -> { })) {
            assertTrue(bind(core,OLD)); assertEquals(403,login(runtime,"synthetic-game-password").status());
            old=login(runtime,OLD); assertEquals(200,old.status());
            var created=runtime.forum.post(request(old,CREATE)); assertEquals(200,created.status());
            topic=JsonParser.parseString(created.json()).getAsJsonObject().get("id").getAsString();
            assertTrue(bind(core,NEW)); assertEquals(403,runtime.forum.post(request(old,CREATE)).status());
            assertEquals(403,login(runtime,OLD).status()); assertEquals(200,login(runtime,NEW).status());
        }
        try (var core=new AsyncWebsiteSessionTestGateway(root,gameId,true); var store=new CommunityStore(root.resolve("forum"));
             var runtime=new AsyncWebsiteForumTestRuntime(core,store,ORIGIN,() -> { },() -> { })) {
            assertTrue(store.publicJson().contains("Synthetic topic"));
            assertEquals(403,runtime.forum.post(request(old,CREATE)).status());
            var logged=login(runtime,NEW); assertEquals(200,logged.status());
            String reply="{\"action\":\"reply\",\"topicId\":\""+topic+"\",\"body\":\"After restart\"}";
            assertEquals(200,runtime.forum.post(request(logged,reply)).status());
            core.setForumBanned(true); assertEquals(403,runtime.forum.post(request(logged,reply)).status());
        }
        try (var store=new CommunityStore(root.resolve("forum"))) { assertTrue(store.publicJson().contains("After restart")); }
    }
    @Test void passwordReplacementBeforeReservationPreventsStagedPublication() throws Exception {
        try (var core=new AsyncWebsiteSessionTestGateway(root,UUID.randomUUID(),false); var store=new CommunityStore(root.resolve("forum"))) {
            assertTrue(bind(core,OLD)); var changed=new AtomicBoolean();
            try (var runtime=new AsyncWebsiteForumTestRuntime(core,store,ORIGIN,() -> { if (changed.compareAndSet(false,true)) assertTrue(bind(core,NEW)); },() -> { })) {
                var logged=login(runtime,OLD); assertEquals(200,logged.status());
                assertEquals(403,runtime.forum.post(request(logged,CREATE)).status());
                assertFalse(store.publicJson().contains("Synthetic topic"));
                assertEquals(200,login(runtime,NEW).status());
            }
        }
    }
    @Test void banRemovedAgainDuringStagingStillInvalidatesOriginalPermission() throws Exception {
        try (var core=new AsyncWebsiteSessionTestGateway(root,UUID.randomUUID(),false); var store=new CommunityStore(root.resolve("forum"))) {
            assertTrue(bind(core,OLD));
            try (var runtime=new AsyncWebsiteForumTestRuntime(core,store,ORIGIN,() -> { core.setForumBanned(true); core.setForumBanned(false); },() -> { })) {
                var logged=login(runtime,OLD); assertEquals(200,logged.status());
                assertEquals(403,runtime.forum.post(request(logged,CREATE)).status());
                assertFalse(store.publicJson().contains("Synthetic topic"));
            }
        }
    }
    @Test void revocationAfterReservationDoesNotUndoAlreadyAuthorizedPublication() throws Exception {
        try (var core=new AsyncWebsiteSessionTestGateway(root,UUID.randomUUID(),false); var store=new CommunityStore(root.resolve("forum"))) {
            assertTrue(bind(core,OLD)); var changed=new AtomicBoolean();
            try (var runtime=new AsyncWebsiteForumTestRuntime(core,store,ORIGIN,() -> { },() -> { if (changed.compareAndSet(false,true)) assertTrue(bind(core,NEW)); })) {
                var logged=login(runtime,OLD); assertEquals(200,logged.status());
                assertEquals(200,runtime.forum.post(request(logged,CREATE)).status());
                assertTrue(store.publicJson().contains("Synthetic topic"));
                assertEquals(403,runtime.forum.post(request(logged,CREATE)).status());
            }
        }
    }
    @Test void resetGameAccountDuringStagingPreventsPublication() throws Exception {
        try (var core=new AsyncWebsiteSessionTestGateway(root,UUID.randomUUID(),false); var store=new CommunityStore(root.resolve("forum"))) {
            assertTrue(bind(core,OLD));
            try (var runtime=new AsyncWebsiteForumTestRuntime(core,store,ORIGIN,core::resetGameAccount,() -> { })) {
                var logged=login(runtime,OLD); assertEquals(200,logged.status());
                assertEquals(403,runtime.forum.post(request(logged,CREATE)).status());
                assertFalse(store.publicJson().contains("Synthetic topic"));
            }
        }
    }
    @Test void logoutDuringStagingPreventsPublication() throws Exception {
        try (var core=new AsyncWebsiteSessionTestGateway(root,UUID.randomUUID(),false); var store=new CommunityStore(root.resolve("forum"))) {
            assertTrue(bind(core,OLD)); var request=new java.util.concurrent.atomic.AtomicReference<WebSessionApi.Request>();
            var runtimeRef=new java.util.concurrent.atomic.AtomicReference<AsyncWebsiteForumTestRuntime>();
            try (var runtime=new AsyncWebsiteForumTestRuntime(core,store,ORIGIN,() -> {
                assertEquals(200,runtimeRef.get().session.post(true,request.get()).status());
            },() -> { })) {
                runtimeRef.set(runtime); var logged=login(runtime,OLD); assertEquals(200,logged.status());
                String cookie=logged.setCookie().split(";",2)[0];
                String csrf=JsonParser.parseString(logged.json()).getAsJsonObject().get("csrf").getAsString();
                request.set(new WebSessionApi.Request(true,List.of(ORIGIN),List.of(cookie),List.of(csrf),"application/json",new byte[]{'{','}'}));
                assertEquals(403,runtime.forum.post(request(logged,CREATE)).status());
                assertFalse(store.publicJson().contains("Synthetic topic"));
            }
        }
    }
    @Test void changedCredentialJournalDuringStagingPreventsPublication() throws Exception {
        try (var core=new AsyncWebsiteSessionTestGateway(root,UUID.randomUUID(),false); var store=new CommunityStore(root.resolve("forum"))) {
            assertTrue(bind(core,OLD));
            try (var runtime=new AsyncWebsiteForumTestRuntime(core,store,ORIGIN,() -> {
                try {
                    Path path=root.resolve("website/website-credentials.log"); byte[] bytes=java.nio.file.Files.readAllBytes(path);
                    bytes[bytes.length-2]^=1; java.nio.file.Files.write(path,bytes);
                } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
            },() -> { })) {
                var logged=login(runtime,OLD); assertEquals(200,logged.status());
                assertEquals(403,runtime.forum.post(request(logged,CREATE)).status());
                assertFalse(store.publicJson().contains("Synthetic topic"));
            }
        }
    }

}
