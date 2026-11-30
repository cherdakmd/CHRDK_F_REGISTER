package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Storage staging only: these checks do not implement a production authorization fence. */
class ExperimentalReplyDraftTest {
    @TempDir Path directory;
    private final CommunityStore.Identity alice=new CommunityStore.Identity(UUID.randomUUID(),"Alice");
    private final CommunityStore.Identity bob=new CommunityStore.Identity(UUID.randomUUID(),"Bob");

    @Test void replyAndPrivateNotificationsCommitTogetherAndSurviveRestart() throws Exception {
        String topic, reply;
        try (var store=new CommunityStore(directory)) {
            topic=store.createTopic(alice,"Title","Body");
            store.setSubscribed(alice,topic,true); store.setSubscribed(bob,topic,true);
            try (var draft=store.prepareExperimentalReply(bob,topic,"Draft reply")) {
                assertFalse(store.publicJson().contains("Draft reply"));
                assertEquals(0,JsonParser.parseString(store.notificationsJson(alice)).getAsJsonArray().size());
                reply=draft.commit();
                assertThrows(IOException.class,draft::commit);
            }
            assertTrue(store.publicJson().contains("Draft reply"));
            assertFalse(store.publicJson().contains(bob.accountId().toString()));
            var notes=JsonParser.parseString(store.notificationsJson(alice)).getAsJsonArray();
            assertEquals(1,notes.size());
            assertEquals(reply,notes.get(0).getAsJsonObject().get("replyId").getAsString());
            assertEquals(0,JsonParser.parseString(store.notificationsJson(bob)).getAsJsonArray().size());
        }
        try (var reopened=new CommunityStore(directory)) {
            assertTrue(reopened.publicJson().contains(reply));
            assertTrue(reopened.notificationsJson(alice).contains(reply));
        }
    }
    @Test void closeOrNewWriteInvalidatesDraftWithoutReplyOrNotifications() throws Exception {
        try (var store=new CommunityStore(directory)) {
            String topic=store.createTopic(alice,"Title","Body"); store.setSubscribed(alice,topic,true);
            try (var draft=store.prepareExperimentalReply(bob,topic,"Not saved")) {
                store.moderateTopic(new CommunityStore.Actor(alice,true),topic,CommunityStore.Category.IDEAS,true,false);
                assertThrows(IOException.class,draft::commit);
            }
            assertThrows(IOException.class,() -> store.prepareExperimentalReply(bob,topic,"Closed topic"));
            assertThrows(IOException.class,() -> store.prepareExperimentalReply(bob,UUID.randomUUID().toString(),"Missing"));
            assertFalse(store.publicJson().contains("Not saved"));
            assertEquals(0,JsonParser.parseString(store.notificationsJson(alice)).getAsJsonArray().size());
        }
        try (var reopened=new CommunityStore(directory)) {
            assertFalse(reopened.publicJson().contains("Not saved"));
            assertEquals(0,JsonParser.parseString(reopened.notificationsJson(alice)).getAsJsonArray().size());
        }
    }
    @Test void concurrentDraftsCannotLoseAnotherReply() throws Exception {
        try (var store=new CommunityStore(directory); var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            String topic=store.createTopic(alice,"Title","Body");
            try (var first=store.prepareExperimentalReply(bob,topic,"First");
                 var second=store.prepareExperimentalReply(bob,topic,"Second")) {
                var start=new java.util.concurrent.CountDownLatch(1);
                var tasks=java.util.List.of(first,second).stream().map(draft -> pool.submit(() -> {
                    start.await(); try { draft.commit(); return true; } catch(IOException stale) { return false; }
                })).toList();
                start.countDown();
                int wins=0; for(var task:tasks) if(task.get(5,java.util.concurrent.TimeUnit.SECONDS)) wins++;
                assertEquals(1,wins);
                var replies=JsonParser.parseString(store.publicJson()).getAsJsonObject().getAsJsonArray("topics")
                        .get(0).getAsJsonObject().getAsJsonArray("replies");
                assertEquals(1,replies.size());
            }
        }
        try(var files=Files.list(directory)) {
            assertFalse(files.anyMatch(p -> p.getFileName().toString().startsWith(".community-draft-")));
        }
    }
}
