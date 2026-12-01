package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CommunityOperationsTest {
    @TempDir Path directory;
    final CommunityStore.Identity alice = new CommunityStore.Identity(UUID.randomUUID(), "Alice");
    final CommunityStore.Identity bob = new CommunityStore.Identity(UUID.randomUUID(), "Bob");
    final CommunityStore.Identity mod = new CommunityStore.Identity(UUID.randomUUID(), "Moderator");
    final CommunityStore.Actor a = new CommunityStore.Actor(alice, false);
    final CommunityStore.Actor b = new CommunityStore.Actor(bob, false);
    final CommunityStore.Actor m = new CommunityStore.Actor(mod, true);

    @Test void forumChecksOwnershipModerationAndSurvivesRestart() throws Exception {
        String topic, reply;
        try (var store = new CommunityStore(directory)) {
            topic = store.createTopic(alice, CommunityStore.Category.IDEAS, "Title", "Body");
            store.addReply(bob, topic, "Reply");
            var item = JsonParser.parseString(store.publicJson()).getAsJsonObject().getAsJsonArray("topics").get(0).getAsJsonObject();
            reply = item.getAsJsonArray("replies").get(0).getAsJsonObject().get("id").getAsString();
            assertThrows(SecurityException.class, () -> store.editTopic(b, topic, "Attack", "Attack"));
            assertThrows(SecurityException.class, () -> store.deleteReply(a, topic, reply));
            assertThrows(SecurityException.class, () -> store.moderateTopic(a, topic, CommunityStore.Category.COMPLAINTS, true, true));
            store.editTopic(a, topic, "Edited", "Edited body");
            store.editReply(b, topic, reply, "Edited reply");
            store.moderateTopic(m, topic, CommunityStore.Category.COMPLAINTS, true, true);
            assertThrows(IOException.class, () -> store.addReply(alice, topic, "not allowed"));
            assertTrue(store.publicJson().contains("Edited reply"));
            assertFalse(store.publicJson().contains(alice.accountId().toString()));
        }
        try (var store = new CommunityStore(directory)) {
            assertTrue(store.publicJson().contains("COMPLAINTS"));
            assertTrue(store.publicJson().contains("Edited reply"));
            store.deleteReply(m, topic, reply);
            assertFalse(store.publicJson().contains("Edited reply"));
            assertThrows(SecurityException.class, () -> store.deleteTopic(b, topic));
            store.deleteTopic(a, topic);
            assertFalse(store.publicJson().contains("Edited body"));
        }
    }

    @Test void ticketsArePrivateAndStatusRequiresModerator() throws Exception {
        String ticket;
        try (var store = new CommunityStore(directory)) {
            ticket = store.addFeedback(alice, "PRIVATE_ALICE");
            store.addFeedback(bob, "PRIVATE_BOB");
            assertTrue(store.ticketsJson(a).contains("PRIVATE_ALICE"));
            assertFalse(store.ticketsJson(a).contains("PRIVATE_BOB"));
            assertTrue(store.ticketsJson(m).contains("PRIVATE_BOB"));
            assertFalse(store.publicJson().contains("PRIVATE_ALICE"));
            assertThrows(SecurityException.class, () -> store.replyToTicket(b, ticket, "No"));
            assertThrows(SecurityException.class, () -> store.setTicketStatus(a, ticket, CommunityStore.TicketStatus.CLOSED));
            store.replyToTicket(m, ticket, "PRIVATE_MOD_RESPONSE");
            store.setTicketStatus(m, ticket, CommunityStore.TicketStatus.IN_PROGRESS);
        }
        try (var store = new CommunityStore(directory)) {
            assertTrue(store.ticketsJson(a).contains("PRIVATE_MOD_RESPONSE"));
            assertTrue(store.ticketsJson(a).contains("IN_PROGRESS"));
            assertFalse(store.ticketsJson(b).contains("PRIVATE_MOD_RESPONSE"));
            assertFalse(store.publicJson().contains("PRIVATE_MOD_RESPONSE"));
            store.setTicketStatus(m, ticket, CommunityStore.TicketStatus.CLOSED);
            assertThrows(IOException.class, () -> store.replyToTicket(a, ticket, "Closed"));
            store.setTicketStatus(m, ticket, CommunityStore.TicketStatus.IN_PROGRESS);
            store.replyToTicket(a, ticket, "Reopened");
        }
    }

    @Test void legacySchemaMigratesWithoutDiscardingData() throws Exception {
        String author = alice.accountId().toString(), id = UUID.randomUUID().toString(), ticket = UUID.randomUUID().toString();
        String old = """
            {"schema":1,"topics":[{"id":"%s","authorId":"%s","author":"Alice","title":"Old topic","body":"Old body","createdAt":"2026-01-01T00:00:00Z","replies":[]}],
            "feedback":[{"id":"%s","authorId":"%s","author":"Alice","body":"Private old ticket","createdAt":"2026-01-01T00:00:00Z"}]}
            """.formatted(id,author,ticket,author);
        Files.writeString(directory.resolve("community.json"), old);
        try (var store = new CommunityStore(directory)) {
            assertTrue(store.publicJson().contains("Old topic"));
            assertTrue(store.ticketsJson(a).contains("Private old ticket"));
            store.replyToTicket(a, ticket, "New message");
        }
        assertEquals(5,com.google.gson.JsonParser.parseString(Files.readString(directory.resolve("community.json"))).getAsJsonObject().get("schema").getAsInt());
        try (var store = new CommunityStore(directory)) {
            assertTrue(store.publicJson().contains("Old topic"));
            assertTrue(store.ticketsJson(a).contains("New message"));
        }
    }

    @Test void badSchemaDoesNotOverwriteStoredFile() throws Exception {
        String data = "{\"schema\":2,\"topics\":[],\"feedback\":[{\"status\":\"BOGUS\"}]}";
        Files.writeString(directory.resolve("community.json"), data);
        assertThrows(IOException.class, () -> new CommunityStore(directory));
        assertEquals(data, Files.readString(directory.resolve("community.json")));
    }
}
