package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ForumSocialTest {
    @TempDir Path directory;
    private final CommunityStore.Identity alice = new CommunityStore.Identity(UUID.randomUUID(), "Alice");
    private final CommunityStore.Identity bob = new CommunityStore.Identity(UUID.randomUUID(), "Bob");
    private final CommunityStore.Identity carol = new CommunityStore.Identity(UUID.randomUUID(), "Carol");
    private static com.google.gson.JsonObject topic(CommunityStore store) throws IOException {
        return JsonParser.parseString(store.publicJson()).getAsJsonObject().getAsJsonArray("topics").get(0).getAsJsonObject();
    }

    @Test void likesSubscriptionsAndPrivateNotificationsPersist() throws Exception {
        String topicId, replyId, notificationId;
        try (var store = new CommunityStore(directory)) {
            topicId = store.createTopic(alice, "Title", "Body");
            store.setSubscribed(alice, topicId, true); store.setSubscribed(alice, topicId, true);
            store.setSubscribed(carol, topicId, true);
            store.setLiked(bob, topicId, true); store.setLiked(bob, topicId, true);
            assertEquals(1, topic(store).get("likes").getAsInt());
            assertTrue(store.personalTopicState(alice, topicId).subscribed());
            assertFalse(store.personalTopicState(bob, topicId).subscribed());
            assertTrue(store.personalTopicState(bob, topicId).liked());
            assertFalse(store.personalTopicState(alice, topicId).liked());
            store.addReply(alice, topicId, "my own reply");
            assertEquals(0, JsonParser.parseString(store.notificationsJson(alice)).getAsJsonArray().size());
            store.addReply(bob, topicId, "response");
            var replies = topic(store).getAsJsonArray("replies");
            replyId = replies.get(1).getAsJsonObject().get("id").getAsString();
            store.setLiked(alice, replyId, true);
            assertTrue(store.likedBy(alice, replyId));
            assertEquals(1, topic(store).getAsJsonArray("replies").get(1).getAsJsonObject().get("likes").getAsInt());
            var notifications = JsonParser.parseString(store.notificationsJson(alice)).getAsJsonArray();
            assertEquals(1, notifications.size());
            var notification = notifications.get(0).getAsJsonObject();
            assertEquals(replyId, notification.get("replyId").getAsString());
            notificationId = notification.get("id").getAsString();
            assertFalse(notification.get("read").getAsBoolean());
            assertFalse(store.notificationsJson(alice).contains(alice.accountId().toString()));
            assertFalse(store.publicJson().contains(carol.accountId().toString()));
            assertThrows(IOException.class, () -> store.markNotificationRead(bob, notificationId));
            store.markNotificationRead(alice, notificationId); store.markNotificationRead(alice, notificationId);
        }
        try (var store = new CommunityStore(directory)) {
            assertTrue(store.personalTopicState(alice, topicId).subscribed());
            assertTrue(store.likedBy(alice, replyId));
            assertTrue(JsonParser.parseString(store.notificationsJson(alice)).getAsJsonArray().get(0).getAsJsonObject().get("read").getAsBoolean());
            assertEquals(0, JsonParser.parseString(store.notificationsJson(bob)).getAsJsonArray().size());
            store.setLiked(alice, replyId, false); store.setSubscribed(alice, topicId, false);
            assertFalse(store.likedBy(alice, replyId)); assertFalse(store.personalTopicState(alice, topicId).subscribed());
            store.addReply(bob, topicId, "another response");
            assertEquals(1, JsonParser.parseString(store.notificationsJson(alice)).getAsJsonArray().size());
        }
    }

    @Test void deletionCleansDependentRecordsAndCannotLikeTickets() throws Exception {
        try (var store = new CommunityStore(directory)) {
            String id = store.createTopic(alice, "Topic", "Body");
            String privateId = store.addFeedback(alice, "private");
            assertThrows(IOException.class, () -> store.setLiked(bob, privateId, true));
            assertThrows(IOException.class, () -> store.setSubscribed(bob, UUID.randomUUID().toString(), true));
            store.setSubscribed(alice, id, true); store.setLiked(bob, id, true);
            store.addReply(bob, id, "message");
            String reply = topic(store).getAsJsonArray("replies").get(0).getAsJsonObject().get("id").getAsString();
            store.setLiked(alice, reply, true);
            store.deleteReply(new CommunityStore.Actor(bob, false), id, reply);
            assertEquals(0, JsonParser.parseString(store.notificationsJson(alice)).getAsJsonArray().size());
            assertThrows(IOException.class, () -> store.likedBy(alice, reply));
            store.addReply(bob, id, "new message");
            store.deleteTopic(new CommunityStore.Actor(alice, false), id);
            assertEquals(0, JsonParser.parseString(store.notificationsJson(alice)).getAsJsonArray().size());
            assertThrows(IOException.class, () -> store.personalTopicState(alice, id));
        }
        try (var reloaded = new CommunityStore(directory)) { assertEquals(0, JsonParser.parseString(reloaded.publicJson()).getAsJsonObject().get("totalTopics").getAsInt()); }
    }

    @Test void parallelLikesRemainUnique() throws Exception {
        try (var store = new CommunityStore(directory); var pool = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            String topicId = store.createTopic(alice, "Topic", "Body");
            var start = new java.util.concurrent.CountDownLatch(1);
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 8; i++) tasks.add(pool.submit(() -> { start.await(); store.setLiked(bob, topicId, true); return null; }));
            start.countDown();
            for (var task : tasks) task.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(1, topic(store).get("likes").getAsInt());
        }
    }

    @Test void schemaTwoMigratesAndInvalidSocialDataFailsClosed() throws Exception {
        var file = directory.resolve("community.json");
        Files.writeString(file, "{\"schema\":2,\"topics\":[],\"feedback\":[]}");
        try (var store = new CommunityStore(directory)) { store.createTopic(alice, "Migrated", "Body"); }
        assertEquals(5, JsonParser.parseString(Files.readString(file)).getAsJsonObject().get("schema").getAsInt());
        var value = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        value.getAsJsonObject("social").add("likes", JsonParser.parseString("[{\"targetId\":\"" + UUID.randomUUID() + "\",\"accountId\":\"" + bob.accountId() + "\"}]"));
        String corrupt = value.toString(); Files.writeString(file, corrupt);
        assertThrows(IOException.class, () -> new CommunityStore(directory));
        assertEquals(corrupt, Files.readString(file));
    }
}
