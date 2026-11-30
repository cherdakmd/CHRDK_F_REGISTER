package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Uses the real forum store and sessions; the account fence is deliberately synthetic. */
class ForumActionApiTest {
    @TempDir Path folder;
    private final UUID aliceId=UUID.randomUUID(), bobId=UUID.randomUUID(), epoch=UUID.randomUUID();
    private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private static String cookie(WebSessions.Issued session) { return WebSessionCookie.NAME+"="+session.sessionToken(); }
    private static ForumActionApi.Request req(WebSessions.Issued session,String body) {
        return new ForumActionApi.Request(true,List.of("https://example.org"),List.of(cookie(session)),List.of(session.csrfToken()),"application/json",bytes(body));
    }
    private static String id(ForumActionApi.Result result) { return JsonParser.parseString(result.json()).getAsJsonObject().get("id").getAsString(); }
    private static String currentReply(CommunityStore store) throws Exception {
        return JsonParser.parseString(store.publicJson()).getAsJsonObject().getAsJsonArray("topics").get(0).getAsJsonObject().getAsJsonArray("replies").get(0).getAsJsonObject().get("id").getAsString();
    }
    private final class Fixture implements AutoCloseable {
        final CommunityStore store=new CommunityStore(folder);
        final WebSessions sessions=new WebSessions(10,3);
        final WebSessions.Issued alice=sessions.issue(new WebSessions.Principal(aliceId,"Alice",0,epoch),Duration.ofHours(1));
        final WebSessions.Issued bob=sessions.issue(new WebSessions.Principal(bobId,"Bob",0,epoch),Duration.ofHours(1));
        final AtomicBoolean allowed=new AtomicBoolean(true);
        final ForumActionApi api=new ForumActionApi(store,new WebOriginPolicy("https://example.org"),(token,csrf,operation) -> {
            // Test-only fence: no real Core, VK, bans or deployment guarantees.
            synchronized (sessions) {
                var principal=sessions.authenticate(token,p -> allowed.get());
                if (principal==null || !sessions.verifyCsrf(token,csrf)) return null;
                return operation.apply(new CommunityStore.Identity(principal.accountId(),principal.playerName()));
            }
        });
        Fixture() throws Exception { }
        @Override public void close() throws Exception { sessions.close(); store.close(); }
    }
    @Test void realStoreCreateReplyEditReactionsSubscriptionsAndNotificationsSurviveRestart() throws Exception {
        String topic;
        try (var f=new Fixture()) {
            var created=f.api.post(req(f.alice,"{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Идея\",\"body\":\"Текст\"}"));
            assertEquals(200,created.status()); topic=id(created);
            assertEquals(200,f.api.post(req(f.alice,"{\"action\":\"subscribe\",\"topicId\":\""+topic+"\",\"value\":true}")).status());
            assertEquals(200,f.api.post(req(f.bob,"{\"action\":\"reply\",\"topicId\":\""+topic+"\",\"body\":\"Ответ\"}")).status());
            String reply=currentReply(f.store);
            assertEquals(200,f.api.post(req(f.bob,"{\"action\":\"like\",\"targetId\":\""+topic+"\",\"value\":true}")).status());
            assertEquals(200,f.api.post(req(f.bob,"{\"action\":\"like\",\"targetId\":\""+topic+"\",\"value\":true}")).status());
            var state=f.api.post(req(f.bob,"{\"action\":\"topicState\",\"topicId\":\""+topic+"\"}"));
            assertTrue(JsonParser.parseString(state.json()).getAsJsonObject().get("liked").getAsBoolean());
            assertEquals(403,f.api.post(req(f.bob,"{\"action\":\"editTopic\",\"topicId\":\""+topic+"\",\"title\":\"bad\",\"body\":\"bad\"}")).status());
            assertEquals(403,f.api.post(req(f.alice,"{\"action\":\"deleteReply\",\"topicId\":\""+topic+"\",\"replyId\":\""+reply+"\"}")).status());
            assertEquals(200,f.api.post(req(f.bob,"{\"action\":\"editReply\",\"topicId\":\""+topic+"\",\"replyId\":\""+reply+"\",\"body\":\"Изменено\"}")).status());
            var notifications=JsonParser.parseString(f.api.post(req(f.alice,"{\"action\":\"notifications\"}")).json()).getAsJsonObject().getAsJsonArray("notifications");
            assertEquals(1,notifications.size());
            String notification=notifications.get(0).getAsJsonObject().get("id").getAsString();
            assertEquals(0,JsonParser.parseString(f.api.post(req(f.bob,"{\"action\":\"notifications\"}")).json()).getAsJsonObject().getAsJsonArray("notifications").size());
            assertEquals(503,f.api.post(req(f.bob,"{\"action\":\"markRead\",\"notificationId\":\""+notification+"\"}")).status());
            assertEquals(200,f.api.post(req(f.alice,"{\"action\":\"markRead\",\"notificationId\":\""+notification+"\"}")).status());
            assertFalse(f.store.publicJson().contains(aliceId.toString()));
            assertTrue(f.store.publicJson().contains("Изменено"));
        }
        try (var store=new CommunityStore(folder)) {
            assertTrue(store.publicJson().contains("Изменено"));
            var state=store.personalTopicState(new CommunityStore.Identity(bobId,"Bob"),topic);
            assertTrue(state.liked());
            assertTrue(store.notificationsJson(new CommunityStore.Identity(aliceId,"Alice")).contains("\"read\":true"));
        }
    }
    @Test void ownerCanEditAndDeleteOnlyOwnPosts() throws Exception {
        try (var f=new Fixture()) {
            String topic=id(f.api.post(req(f.alice,"{\"action\":\"create\",\"category\":\"QUESTIONS\",\"title\":\"Question\",\"body\":\"First\"}")));
            assertEquals(200,f.api.post(req(f.bob,"{\"action\":\"reply\",\"topicId\":\""+topic+"\",\"body\":\"My reply\"}")).status());
            String reply=currentReply(f.store);
            assertEquals(403,f.api.post(req(f.bob,"{\"action\":\"deleteTopic\",\"topicId\":\""+topic+"\"}")).status());
            assertEquals(200,f.api.post(req(f.alice,"{\"action\":\"editTopic\",\"topicId\":\""+topic+"\",\"title\":\"Updated\",\"body\":\"Second\"}")).status());
            assertEquals(200,f.api.post(req(f.bob,"{\"action\":\"deleteReply\",\"topicId\":\""+topic+"\",\"replyId\":\""+reply+"\"}")).status());
            assertFalse(f.store.publicJson().contains("My reply"));
            assertTrue(f.store.publicJson().contains("Updated"));
            assertEquals(200,f.api.post(req(f.alice,"{\"action\":\"deleteTopic\",\"topicId\":\""+topic+"\"}")).status());
            assertEquals(0,JsonParser.parseString(f.store.publicJson()).getAsJsonObject().get("totalTopics").getAsInt());
        }
    }
    @Test void identityIsServerSideAndAllGuardsFailClosed() throws Exception {
        try (var f=new Fixture()) {
            String create="{\"action\":\"create\",\"category\":\"BUILDS\",\"title\":\"Hi\",\"body\":\"Body\"}";
            var a=f.alice;
            assertEquals(403,f.api.post(new ForumActionApi.Request(false,List.of("https://example.org"),List.of(cookie(a)),List.of(a.csrfToken()),"application/json",bytes(create))).status());
            assertEquals(403,f.api.post(new ForumActionApi.Request(true,List.of("https://evil.test"),List.of(cookie(a)),List.of(a.csrfToken()),"application/json",bytes(create))).status());
            assertEquals(403,f.api.post(new ForumActionApi.Request(true,List.of("https://example.org"),List.of(cookie(a),cookie(a)),List.of(a.csrfToken()),"application/json",bytes(create))).status());
            assertEquals(403,f.api.post(new ForumActionApi.Request(true,List.of("https://example.org"),List.of(cookie(a)),List.of(f.bob.csrfToken()),"application/json",bytes(create))).status());
            assertEquals(400,f.api.post(req(a,create.substring(0,create.length()-1)+",\"author\":\"Bob\"}")).status());
            f.allowed.set(false); assertEquals(403,f.api.post(req(a,create)).status());
            f.allowed.set(true); f.sessions.revoke(a.sessionToken()); assertEquals(403,f.api.post(req(a,create)).status());
            assertEquals(0,JsonParser.parseString(f.store.publicJson()).getAsJsonObject().get("totalTopics").getAsInt());
        }
    }
    @Test void writeLimitUsesVerifiedAccountAcrossSessionsAndLeavesReadsAvailable() throws Exception {
        var clock=new java.util.concurrent.atomic.AtomicLong(0);
        try (var store=new CommunityStore(folder); var sessions=new WebSessions(10,3)) {
            var alice=sessions.issue(new WebSessions.Principal(aliceId,"Alice",0,epoch),Duration.ofHours(1));
            var aliceSecond=sessions.issue(new WebSessions.Principal(aliceId,"Alice",0,epoch),Duration.ofHours(1));
            var bob=sessions.issue(new WebSessions.Principal(bobId,"Bob",0,epoch),Duration.ofHours(1));
            var api=new ForumActionApi(store,new WebOriginPolicy("https://example.org"),(token,csrf,operation) -> {
                synchronized (sessions) {
                    var principal=sessions.authenticate(token,p -> true);
                    if (principal==null || !sessions.verifyCsrf(token,csrf)) return null;
                    return operation.apply(new CommunityStore.Identity(principal.accountId(),principal.playerName()));
                }
            },new ForumWriteLimiter(clock::get));
            String create="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Topic\",\"body\":\"Body\"}";
            for(int i=0;i<5;i++) assertEquals(200,api.post(req(alice,create)).status());
            assertEquals(429,api.post(req(aliceSecond,create)).status());
            assertEquals(200,api.post(req(alice,"{\"action\":\"notifications\"}")).status());
            assertEquals(200,api.post(req(bob,create)).status());
            assertEquals(6,JsonParser.parseString(store.publicJson()).getAsJsonObject().get("totalTopics").getAsInt());
            clock.set(Duration.ofMinutes(1).toNanos());
            assertEquals(200,api.post(req(aliceSecond,create)).status());
        }
    }
    @Test void strictJsonRejectsAmbiguityInvalidTypesAndOversizedInput() throws Exception {
        try (var f=new Fixture()) {
            for (String body : List.of("[]", "{}", "{\"action\":true}", "{\"action\":\"notifications\",\"action\":\"create\"}",
                    "{\"action\":\"notifications\"}{}", "{\"action\":\"notifications\",\"moderator\":true}",
                    "{\"action\":\"like\",\"targetId\":\"x\",\"value\":\"true\"}", "{action:'notifications'}", " ".repeat(24_001)))
                assertEquals(400,f.api.post(req(f.alice,body)).status(),body.substring(0,Math.min(body.length(),80)));
            var malformed=new ForumActionApi.Request(true,List.of("https://example.org"),List.of(cookie(f.alice)),List.of(f.alice.csrfToken()),"application/json",new byte[]{(byte)0xc3,0x28});
            assertEquals(400,f.api.post(malformed).status());
        }
    }
}
