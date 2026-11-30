package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.WebCoreTestBridge;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Test-only composition of real game handlers, Core proof, web session and disk forum.
 * The fence below intentionally holds the Core and session monitors over disk I/O.
 * That is a blocking test probe, NOT a production adapter or a safe server design.
 * VK, CAPTCHA, bans, moderation and independent binding changes are not integrated.
 */
class ForumCoreIntegrationTest {
    @TempDir Path root;
    private static WebSessions.Principal principal(WebCoreTestBridge.Identity identity) {
        return new WebSessions.Principal(identity.id(),identity.name(),identity.revision(),identity.epoch());
    }
    private static boolean valid(WebCoreTestBridge core, WebSessions.Principal principal) {
        return core.valid(new WebCoreTestBridge.Identity(principal.accountId(),principal.playerName(),principal.securityRevision(),principal.coreEpoch()));
    }
    private static ForumActionApi.Request request(WebSessions.Issued session,String csrf,String body) {
        return new ForumActionApi.Request(true,List.of("https://example.org"),
                List.of(WebSessionCookie.NAME+"="+session.sessionToken()),List.of(csrf),"application/json",body.getBytes(StandardCharsets.UTF_8));
    }
    private static ForumActionApi api(CommunityStore store,WebCoreTestBridge core,WebSessions sessions,Runnable probe) {
        return new ForumActionApi(store,new WebOriginPolicy("https://example.org"),(token,csrf,operation) ->
            core.probeWithCoreMonitor(() -> {
                synchronized (sessions) {
                    var player=sessions.authenticate(token,p -> valid(core,p));
                    if (player==null || !sessions.verifyCsrf(token,csrf)) return null;
                    if (probe!=null) probe.run();
                    // Deliberately performs disk I/O under Core monitor in a TEST ONLY harness.
                    return operation.apply(new CommunityStore.Identity(player.accountId(),player.playerName()));
                }
            }));
    }
    private static WebSessions.Issued login(WebCoreTestBridge core,WebSessions sessions) {
        var proof=core.prepare("secret"); assertNotNull(proof);
        var issued=core.complete(proof, identity -> sessions.issue(principal(identity),Duration.ofHours(1)));
        assertNotNull(issued); return issued;
    }
    @Test void realGameLoginToSessionToPersistentForumAndRevocation() throws Exception {
        UUID id=UUID.randomUUID();
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,3);
             var store=new CommunityStore(root.resolve("forum"))) {
            core.invalidateBinding();
            assertNull(core.prepare("secret"));
            assertTrue(core.actualGameLogin(id,"secret"));
            var session=login(core,sessions);
            var api=api(store,core,sessions,null);
            String create="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Идея\",\"body\":\"Текст\"}";
            assertEquals(403,api.post(request(session,"x".repeat(43),create)).status());
            var result=api.post(request(session,session.csrfToken(),create));
            assertEquals(200,result.status());
            String topic=JsonParser.parseString(result.json()).getAsJsonObject().get("id").getAsString();
            String publicJson=store.publicJson();
            assertTrue(publicJson.contains("Идея")); assertTrue(publicJson.contains("Alice"));
            assertFalse(publicJson.contains(id.toString()));
            assertEquals(200,api.post(request(session,session.csrfToken(),"{\"action\":\"reply\",\"topicId\":\""+topic+"\",\"body\":\"Ответ\"}")).status());
            core.changePassword();
            assertEquals(403,api.post(request(session,session.csrfToken(),create)).status());
            assertNull(core.prepare("changed"));
        }
        try (var restored=new CommunityStore(root.resolve("forum"))) {
            assertTrue(restored.publicJson().contains("Ответ"));
            assertEquals(1,JsonParser.parseString(restored.publicJson()).getAsJsonObject().get("totalTopics").getAsInt());
        }
    }
    @Test void logoutAndForgedIdentityCannotPublish() throws Exception {
        UUID id=UUID.randomUUID();
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,3);
             var store=new CommunityStore(root.resolve("forum"))) {
            assertTrue(core.actualGameLogin(id,"secret"));
            var session=login(core,sessions); var api=api(store,core,sessions,null);
            String forged="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Hello\",\"body\":\"Body\",\"author\":\"Bob\"}";
            assertEquals(400,api.post(request(session,session.csrfToken(),forged)).status());
            sessions.revoke(session.sessionToken());
            String create="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Hello\",\"body\":\"Body\"}";
            assertEquals(403,api.post(request(session,session.csrfToken(),create)).status());
            assertEquals(0,JsonParser.parseString(store.publicJson()).getAsJsonObject().get("totalTopics").getAsInt());
        }
    }
    @Test void monitorProbeOrdersPasswordChangeAgainstCommitButBlocksCore() throws Exception {
        UUID id=UUID.randomUUID();
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,3);
             var store=new CommunityStore(root.resolve("forum")); var executor=Executors.newFixedThreadPool(2)) {
            assertTrue(core.actualGameLogin(id,"secret"));
            var session=login(core,sessions);
            var entered=new CountDownLatch(1); var release=new CountDownLatch(1); var changeStarted=new CountDownLatch(1);
            var api=api(store,core,sessions,() -> {
                entered.countDown();
                try { if (!release.await(5,TimeUnit.SECONDS)) throw new AssertionError("timeout"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
            });
            String create="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Ordered\",\"body\":\"Body\"}";
            try {
                var writing=executor.submit(() -> api.post(request(session,session.csrfToken(),create)));
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                var changing=executor.submit(() -> { changeStarted.countDown(); core.changePassword(); });
                assertTrue(changeStarted.await(5,TimeUnit.SECONDS));
                assertThrows(TimeoutException.class,() -> changing.get(250,TimeUnit.MILLISECONDS));
                release.countDown();
                assertEquals(200,writing.get(5,TimeUnit.SECONDS).status());
                changing.get(5,TimeUnit.SECONDS);
                assertEquals(403,api.post(request(session,session.csrfToken(),create)).status());
                assertEquals(1,JsonParser.parseString(store.publicJson()).getAsJsonObject().get("totalTopics").getAsInt());
            } finally { release.countDown(); }
        }
    }
}
