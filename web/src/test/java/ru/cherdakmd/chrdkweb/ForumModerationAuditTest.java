package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ForumModerationAuditTest {
    @TempDir Path directory;
    final CommunityStore.Identity alice = new CommunityStore.Identity(UUID.randomUUID(), "Alice");
    final CommunityStore.Identity moderator = new CommunityStore.Identity(UUID.randomUUID(), "Moderator");
    final CommunityStore.Actor author = new CommunityStore.Actor(alice,false);
    final CommunityStore.Actor mod = new CommunityStore.Actor(moderator,true);

    @Test void forumModerationIsPrivateAndSavedWithContentAcrossRestart() throws Exception {
        String topic, reply;
        try (var store = new CommunityStore(directory)) {
            topic=store.createTopic(alice,CommunityStore.Category.IDEAS,"Title","Private marker in public content");
            store.addReply(alice,topic,"Reply text");
            reply=JsonParser.parseString(store.publicJson()).getAsJsonObject().getAsJsonArray("topics").get(0)
                    .getAsJsonObject().getAsJsonArray("replies").get(0).getAsJsonObject().get("id").getAsString();
            assertThrows(SecurityException.class,() -> store.moderationAuditJson(author));
            assertThrows(SecurityException.class,() -> store.moderateTopic(author,topic,CommunityStore.Category.BUILDS,true,true));
            assertEquals(0,JsonParser.parseString(store.moderationAuditJson(mod)).getAsJsonArray().size());
            store.editTopic(author,topic,"Owner edit","Owner text");
            assertEquals(0,JsonParser.parseString(store.moderationAuditJson(mod)).getAsJsonArray().size());
            store.editTopic(mod,topic,"Mod edit","Content not copied to audit");
            store.editReply(mod,topic,reply,"New reply");
            store.moderateTopic(mod,topic,CommunityStore.Category.COMPLAINTS,true,true);
            store.deleteReply(mod,topic,reply);
            store.deleteTopic(mod,topic);
            String audit=store.moderationAuditJson(mod);
            var events=JsonParser.parseString(audit).getAsJsonArray();
            assertEquals(5,events.size());
            assertEquals("EDIT_TOPIC",events.get(0).getAsJsonObject().get("action").getAsString());
            var settings=events.get(2).getAsJsonObject();
            assertEquals("TOPIC_SETTINGS",settings.get("action").getAsString());
            assertEquals("COMPLAINTS",settings.get("category").getAsString());
            assertTrue(settings.get("closed").getAsBoolean()); assertTrue(settings.get("pinned").getAsBoolean());
            assertEquals(reply,events.get(3).getAsJsonObject().get("replyId").getAsString());
            assertFalse(audit.contains("Content not copied to audit"));
            assertFalse(store.publicJson().contains(moderator.accountId().toString()));
            assertFalse(store.publicJson().contains("TOPIC_SETTINGS"));
        }
        try (var store = new CommunityStore(directory)) {
            assertEquals(5,JsonParser.parseString(store.moderationAuditJson(mod)).getAsJsonArray().size());
            assertFalse(store.publicJson().contains("Mod edit"));
            store.createTopic(alice,CommunityStore.Category.IDEAS,"Next","Next");
            assertEquals(5,JsonParser.parseString(store.moderationAuditJson(mod)).getAsJsonArray().size());
        }
    }
    @Test void failureToReplaceSnapshotDoesNotApplyContentOrAudit() throws Exception {
        try (var store = new CommunityStore(directory)) {
            String topic=store.createTopic(alice,CommunityStore.Category.IDEAS,"Original","Body");
            Path file=directory.resolve("community.json"), backup=directory.resolve("fixture-backup.json");
            Files.move(file,backup); Files.createDirectory(file); Files.writeString(file.resolve("block"),"block");
            try {
                assertThrows(IOException.class,() -> store.editTopic(mod,topic,"Changed","Changed"));
                assertTrue(store.publicJson().contains("Original"));
                assertEquals(0,JsonParser.parseString(store.moderationAuditJson(mod)).getAsJsonArray().size());
            } finally {
                Files.delete(file.resolve("block")); Files.delete(file); Files.move(backup,file);
            }
        }
        try (var store = new CommunityStore(directory)) {
            assertTrue(store.publicJson().contains("Original"));
            assertEquals(0,JsonParser.parseString(store.moderationAuditJson(mod)).getAsJsonArray().size());
        }
    }
    @Test void fullAuditRefusesModerationWithoutSilentlyLosingEvents() throws Exception {
        String topic;
        try (var store = new CommunityStore(directory)) {
            topic=store.createTopic(alice,CommunityStore.Category.IDEAS,"Original","Body");
        }
        Path file=directory.resolve("community.json");
        var snapshot=JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        var events=new com.google.gson.JsonArray();
        for (int i=0;i<5_000;i++) {
            var event=new com.google.gson.JsonObject();
            event.addProperty("id",UUID.randomUUID().toString()); event.addProperty("moderatorId",moderator.accountId().toString());
            event.addProperty("moderator","Moderator"); event.addProperty("action","DELETE_TOPIC");
            event.addProperty("topicId",topic); event.addProperty("createdAt","2026-01-01T00:00:00Z");
            events.add(event);
        }
        snapshot.add("moderation",events); Files.writeString(file,snapshot.toString());
        try (var store = new CommunityStore(directory)) {
            assertThrows(IOException.class,() -> store.editTopic(mod,topic,"Not saved","Not saved"));
            assertTrue(store.publicJson().contains("Original"));
            assertEquals(5_000,JsonParser.parseString(store.moderationAuditJson(mod)).getAsJsonArray().size());
            store.editTopic(author,topic,"Owner can edit","Body");
            assertEquals(5_000,JsonParser.parseString(store.moderationAuditJson(mod)).getAsJsonArray().size());
        }
    }
    @Test void schemaThreeMigratesAndMalformedAuditDoesNotGetOverwritten() throws Exception {
        Path file=directory.resolve("community.json");
        String legacy="{\"schema\":3,\"topics\":[],\"feedback\":[],\"social\":{\"likes\":[],\"subscriptions\":[],\"notifications\":[]}}";
        Files.writeString(file,legacy);
        try (var store = new CommunityStore(directory)) {
            assertEquals(0,JsonParser.parseString(store.moderationAuditJson(mod)).getAsJsonArray().size());
            assertEquals(legacy,Files.readString(file)); // No migration write until a mutation.
            store.createTopic(alice,CommunityStore.Category.IDEAS,"New","Text");
        }
        var snapshot=JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        assertEquals(4,snapshot.get("schema").getAsInt());
        snapshot.add("moderation",JsonParser.parseString("[{\"action\":\"DELETE_TOPIC\"}]"));
        String broken=snapshot.toString(); Files.writeString(file,broken);
        assertThrows(IOException.class,() -> new CommunityStore(directory));
        assertEquals(broken,Files.readString(file));
    }
}
