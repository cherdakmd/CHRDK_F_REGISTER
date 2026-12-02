package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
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
    // Fixture-only copy of known synthetic files, not a production backup or restore tool.
    private static void copySyntheticTree(Path from,Path to) throws Exception {
        try (var paths=Files.walk(from)) {
            for (Path path:paths.toList()) {
                Path target=to.resolve(from.relativize(path));
                if (Files.isDirectory(path)) Files.createDirectories(target);
                else if (Files.isRegularFile(path)) Files.copy(path,target,StandardCopyOption.REPLACE_EXISTING);
                else throw new IllegalStateException("Unexpected synthetic fixture entry");
            }
        }
    }
    private void assertGuardsBlocked() {
        assertThrows(java.io.IOException.class,() -> MigrationStartGuard.requireClear(root.resolve("plugins/CHRDK_Web")));
        assertThrows(java.io.IOException.class,() -> GameBoundSeparateWebsiteTestGateway.requireSyntheticCoreGuardClear(root));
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
    @Test void syntheticRecoveryRevokesSiteLoginsButPreservesGameAndForumForRebinding() throws Exception {
        UUID gameId=UUID.randomUUID(); String topic,create="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Тема до сбоя\",\"body\":\"Текст\"}";
        WebLoginApi.Result oldSession;
        try (var core=new GameBoundSeparateWebsiteTestGateway(root,gameId,false); var forum=new CommunityStore(root.resolve("forum"));
             var runtime=new LocalWebRuntime(core,forum,ORIGIN)) {
            assertTrue(core.simulateGameBinding("synthetic-old-website-password"));
            oldSession=login(runtime,"synthetic-old-website-password"); assertEquals(200,oldSession.status());
            var result=runtime.forum.post(request(oldSession,create)); assertEquals(200,result.status());
            topic=JsonParser.parseString(result.json()).getAsJsonObject().get("id").getAsString();
            assertThrows(java.io.IOException.class,() -> GameBoundSeparateWebsiteTestGateway.revokeAllForSyntheticRecovery(root));
        }
        GameBoundSeparateWebsiteTestGateway.revokeAllForSyntheticRecovery(root);
        try (var core=new GameBoundSeparateWebsiteTestGateway(root,gameId,true); var forum=new CommunityStore(root.resolve("forum"));
             var runtime=new LocalWebRuntime(core,forum,ORIGIN)) {
            assertTrue(forum.publicJson().contains("Тема до сбоя"));
            assertEquals(403,login(runtime,"synthetic-old-website-password").status());
            String reply="{\"action\":\"reply\",\"topicId\":\""+topic+"\",\"body\":\"После новой привязки\"}";
            assertEquals(403,runtime.forum.post(request(oldSession,reply)).status());
            assertTrue(core.simulateGameBinding("synthetic-new-website-password"));
            var logged=login(runtime,"synthetic-new-website-password"); assertEquals(200,logged.status());
            assertEquals(200,runtime.forum.post(request(logged,reply)).status());
            assertEquals(403,login(runtime,"synthetic-old-website-password").status());
        }
        try (var core=new GameBoundSeparateWebsiteTestGateway(root,gameId,true); var forum=new CommunityStore(root.resolve("forum"));
             var runtime=new LocalWebRuntime(core,forum,ORIGIN)) {
            assertTrue(forum.publicJson().contains("После новой привязки"));
            assertEquals(403,login(runtime,"synthetic-old-website-password").status());
            assertEquals(200,login(runtime,"synthetic-new-website-password").status());
        }
    }

    @Test void syntheticPartialRestoreIsBlockedThenCoordinatedRestoreRevokesSitePasswords() throws Exception {
        UUID gameId=UUID.randomUUID(); String topic;
        String create="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"До копии\",\"body\":\"Текст\"}";
        try (var core=new GameBoundSeparateWebsiteTestGateway(root,gameId,false); var forum=new CommunityStore(root.resolve("forum"));
             var runtime=new LocalWebRuntime(core,forum,ORIGIN)) {
            assertTrue(core.simulateGameBinding("synthetic-old-website-password"));
            var logged=login(runtime,"synthetic-old-website-password"); assertEquals(200,logged.status());
            var result=runtime.forum.post(request(logged,create)); assertEquals(200,result.status());
            topic=JsonParser.parseString(result.json()).getAsJsonObject().get("id").getAsString();
        }
        Path backup=root.resolve("synthetic-backup");
        for (String name:List.of("core","checkpoint","replay","website","forum")) copySyntheticTree(root.resolve(name),backup.resolve(name));
        try (var core=new GameBoundSeparateWebsiteTestGateway(root,gameId,true); var forum=new CommunityStore(root.resolve("forum"));
             var runtime=new LocalWebRuntime(core,forum,ORIGIN)) {
            assertTrue(core.simulateGameBinding("synthetic-changed-website-password"));
            var logged=login(runtime,"synthetic-changed-website-password"); assertEquals(200,logged.status());
            String reply="{\"action\":\"reply\",\"topicId\":\""+topic+"\",\"body\":\"После копии\"}";
            assertEquals(200,runtime.forum.post(request(logged,reply)).status());
            core.simulateGamePasswordChange();
        }
        Path plugins=root.resolve("plugins"); Files.createDirectories(plugins);
        Path marker=plugins.resolve(MigrationStartGuard.MARKER); Files.writeString(marker,"synthetic interrupted restore");
        assertGuardsBlocked();
        // Only Core is reverted: the newer security checkpoint rejects the mixed state.
        copySyntheticTree(backup.resolve("core"),root.resolve("core"));
        assertThrows(java.io.IOException.class,() -> new GameBoundSeparateWebsiteTestGateway(root,gameId,true));
        assertGuardsBlocked(); assertTrue(Files.exists(marker));
        // Recovery is simulated only by the test, with already-closed components.
        for (String name:List.of("core","checkpoint","replay","website","forum")) copySyntheticTree(backup.resolve(name),root.resolve(name));
        GameBoundSeparateWebsiteTestGateway.revokeAllForSyntheticRecovery(root);
        assertGuardsBlocked();
        // Verify the synthetic components offline before the fixture removes its own guard.
        try (var core=new GameBoundSeparateWebsiteTestGateway(root,gameId,true); var forum=new CommunityStore(root.resolve("forum"));
             var runtime=new LocalWebRuntime(core,forum,ORIGIN)) {
            assertTrue(core.syntheticOriginalGamePasswordValid()); // rollback revived a game credential
            assertTrue(forum.publicJson().contains("До копии")); assertFalse(forum.publicJson().contains("После копии"));
            assertEquals(403,login(runtime,"synthetic-old-website-password").status());
            assertEquals(403,login(runtime,"synthetic-changed-website-password").status());
            core.freezeSyntheticGameAccount();
            assertTrue(core.syntheticGameAccountFrozen()); assertNull(core.simulateGameCode());
        }
        assertGuardsBlocked();
        try (var core=new GameBoundSeparateWebsiteTestGateway(root,gameId,true)) {
            assertTrue(core.syntheticGameAccountFrozen()); assertNull(core.simulateGameCode());
            // This test-only action assumes trusted ownership verification and no TOTP;
            // neither assumption has a production implementation here.
            core.simulateVerifiedOfflineGameRekey();
        }
        assertGuardsBlocked();
        Files.delete(marker); MigrationStartGuard.requireClear(root.resolve("plugins/CHRDK_Web"));
        GameBoundSeparateWebsiteTestGateway.requireSyntheticCoreGuardClear(root);
        try (var core=new GameBoundSeparateWebsiteTestGateway(root,gameId,true); var forum=new CommunityStore(root.resolve("forum"));
             var runtime=new LocalWebRuntime(core,forum,ORIGIN)) {
            assertFalse(core.syntheticOriginalGamePasswordValid());
            String code=core.simulateGameCode("synthetic-recovered-game-password"); assertNotNull(code);
            assertTrue(core.bindFromSite("Alice",code,"synthetic-rebound-website-password"));
            var logged=login(runtime,"synthetic-rebound-website-password"); assertEquals(200,logged.status());
            String reply="{\"action\":\"reply\",\"topicId\":\""+topic+"\",\"body\":\"После восстановления\"}";
            assertEquals(200,runtime.forum.post(request(logged,reply)).status());
        }
    }

}
