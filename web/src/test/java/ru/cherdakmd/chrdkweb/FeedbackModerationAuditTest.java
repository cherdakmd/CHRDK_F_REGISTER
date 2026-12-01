package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class FeedbackModerationAuditTest {
    @TempDir Path dir;
    final CommunityStore.Identity owner=new CommunityStore.Identity(UUID.randomUUID(),"Alice");
    final CommunityStore.Actor alice=new CommunityStore.Actor(owner,false);
    final CommunityStore.Actor mod=new CommunityStore.Actor(new CommunityStore.Identity(UUID.randomUUID(),"Mod"),true);
    @Test void moderatorActionsAndContentCommitTogetherAndPersistPrivately() throws Exception {
        String ticket, audit;
        try (var store=new CommunityStore(dir)) {
            ticket=store.addFeedback(owner,"Private ticket body");
            store.replyToTicket(alice,ticket,"Private owner reply");
            assertThrows(SecurityException.class,() -> store.feedbackModerationAuditJson(alice));
            assertEquals(0,JsonParser.parseString(store.feedbackModerationAuditJson(mod)).getAsJsonArray().size());
            store.replyToTicket(mod,ticket,"Private staff reply");
            store.setTicketStatus(mod,ticket,CommunityStore.TicketStatus.IN_PROGRESS);
            audit=store.feedbackModerationAuditJson(mod);
            var events=JsonParser.parseString(audit).getAsJsonArray();
            assertEquals(2,events.size());
            assertEquals("REPLY",events.get(0).getAsJsonObject().get("action").getAsString());
            assertEquals(ticket,events.get(0).getAsJsonObject().get("ticketId").getAsString());
            assertEquals("STATUS",events.get(1).getAsJsonObject().get("action").getAsString());
            assertEquals("IN_PROGRESS",events.get(1).getAsJsonObject().get("status").getAsString());
            assertFalse(audit.contains("Private")); assertFalse(store.publicJson().contains("STATUS"));
        }
        try (var store=new CommunityStore(dir)) {
            assertEquals(audit,store.feedbackModerationAuditJson(mod));
            assertTrue(store.ticketsJson(alice).contains("Private staff reply"));
            assertTrue(store.ticketsJson(alice).contains("IN_PROGRESS"));
        }
    }
    @Test void failedSnapshotDoesNotCommitReplyOrAudit() throws Exception {
        String ticket;
        try (var store=new CommunityStore(dir)) {
            ticket=store.addFeedback(owner,"Help");
            var file=dir.resolve("community.json"); var backup=dir.resolve("backup.fixture");
            Files.move(file,backup); Files.createDirectory(file);
            try {
                assertThrows(IOException.class,() -> store.replyToTicket(mod,ticket,"Not saved"));
                assertThrows(IOException.class,() -> store.setTicketStatus(mod,ticket,CommunityStore.TicketStatus.CLOSED));
                assertFalse(store.ticketsJson(alice).contains("Not saved"));
                assertEquals(0,JsonParser.parseString(store.feedbackModerationAuditJson(mod)).getAsJsonArray().size());
            } finally { Files.delete(file); Files.move(backup,file); }
        }
        try (var store=new CommunityStore(dir)) {
            assertFalse(store.ticketsJson(alice).contains("Not saved"));
            assertEquals(0,JsonParser.parseString(store.feedbackModerationAuditJson(mod)).getAsJsonArray().size());
        }
    }
    @Test void fullAuditNeverSilentlyDiscardsHistoryOrChangesTicket() throws Exception {
        String ticket;
        try (var store=new CommunityStore(dir)) { ticket=store.addFeedback(owner,"Help"); }
        var file=dir.resolve("community.json");
        var snapshot=JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        var events=new com.google.gson.JsonArray();
        for (int i=0;i<5_000;i++) {
            var event=new com.google.gson.JsonObject();
            event.addProperty("id",UUID.randomUUID().toString()); event.addProperty("moderatorId",mod.identity().accountId().toString());
            event.addProperty("moderator","Mod"); event.addProperty("action","STATUS"); event.addProperty("ticketId",ticket);
            event.addProperty("status","NEW"); event.addProperty("createdAt","2026-01-01T00:00:00Z"); events.add(event);
        }
        snapshot.add("feedbackModeration",events); Files.writeString(file,snapshot.toString());
        try (var store=new CommunityStore(dir)) {
            assertThrows(IOException.class,() -> store.replyToTicket(mod,ticket,"Rejected"));
            assertThrows(IOException.class,() -> store.setTicketStatus(mod,ticket,CommunityStore.TicketStatus.CLOSED));
            assertFalse(store.ticketsJson(alice).contains("Rejected"));
            assertTrue(store.ticketsJson(alice).contains("NEW"));
            store.replyToTicket(alice,ticket,"Owner can reply");
            assertEquals(5_000,JsonParser.parseString(store.feedbackModerationAuditJson(mod)).getAsJsonArray().size());
        }
    }
    @Test void changingSchemaCannotDiscardExistingAudit() throws Exception {
        try (var store=new CommunityStore(dir)) { store.addFeedback(owner,"Help"); }
        var file=dir.resolve("community.json"); var json=JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        json.addProperty("schema",4); String damaged=json.toString(); Files.writeString(file,damaged);
        assertThrows(IOException.class,() -> new CommunityStore(dir));
        assertEquals(damaged,Files.readString(file));
    }
    @Test void schemaFourMigratesWithoutRewriteAndInvalidNewAuditFailsClosed() throws Exception {
        var file=dir.resolve("community.json");
        String old="{\"schema\":4,\"topics\":[],\"feedback\":[],\"social\":{\"likes\":[],\"subscriptions\":[],\"notifications\":[]},\"moderation\":[]}";
        Files.writeString(file,old);
        try (var store=new CommunityStore(dir)) {
            assertEquals(old,Files.readString(file));
            assertEquals(0,JsonParser.parseString(store.feedbackModerationAuditJson(mod)).getAsJsonArray().size());
            store.addFeedback(owner,"migrated");
        }
        var json=JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        assertEquals(5,json.get("schema").getAsInt());
        json.add("feedbackModeration",JsonParser.parseString("[{\"action\":\"STATUS\"}]"));
        String damaged=json.toString(); Files.writeString(file,damaged);
        assertThrows(IOException.class,() -> new CommunityStore(dir));
        assertEquals(damaged,Files.readString(file));
    }
}
