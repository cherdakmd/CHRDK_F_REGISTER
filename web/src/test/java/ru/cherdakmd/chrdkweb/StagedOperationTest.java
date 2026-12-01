package ru.cherdakmd.chrdkweb;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Tests storage staging only; commit still requires an external authorization fence. */
class StagedOperationTest {
    @TempDir Path root;
    private final CommunityStore.Identity alice=new CommunityStore.Identity(UUID.randomUUID(),"Alice");
    private final CommunityStore.Actor actor=new CommunityStore.Actor(alice,false);
    @Test void topicAndPrivateFeedbackStayInvisibleUntilCommitAndSurviveRestart() throws Exception {
        String topic,ticket;
        try (var store=new CommunityStore(root)) {
            try (var staged=store.stageOperation(() -> store.createTopic(alice,CommunityStore.Category.IDEAS,"Unique staged title", "Body"))) {
                assertFalse(store.publicJson().contains("Unique staged title"));
                assertFalse(staged.toString().contains("Unique staged title"));
                topic=staged.commit(); assertThrows(IOException.class,staged::commit);
            }
            try (var staged=store.stageOperation(() -> store.addFeedback(alice,"Private message"))) {
                assertFalse(store.ticketsJson(actor).contains("Private message"));
                ticket=staged.commit();
            }
            assertFalse(store.publicJson().contains("Private message"));
        }
        try (var store=new CommunityStore(root)) {
            assertTrue(store.publicJson().contains(topic));
            assertTrue(store.ticketsJson(actor).contains(ticket));
        }
    }
    @Test void staleCancelledAndMultipleSaveOperationsCannotPublish() throws Exception {
        try (var store=new CommunityStore(root)) {
            try (var one=store.stageOperation(() -> store.createTopic(alice,"One","Body"));
                 var two=store.stageOperation(() -> store.createTopic(alice,"Two","Body"))) {
                one.commit(); assertThrows(IOException.class,two::commit);
            }
            try (var cancelled=store.stageOperation(() -> store.addFeedback(alice,"Never published"))) { }
            assertThrows(IOException.class,() -> store.stageOperation(() -> {
                store.createTopic(alice,"First","Body"); store.createTopic(alice,"Second","Body"); return null;
            }));
            assertTrue(store.publicJson().contains("One"));
            assertFalse(store.publicJson().contains("Two")); assertFalse(store.publicJson().contains("First"));
            assertFalse(store.ticketsJson(actor).contains("Never published"));
            try (var paths=Files.list(root)) { assertEquals(0,paths.filter(p -> p.getFileName().toString().startsWith(".community-draft-")).count()); }
        }
    }
    @Test void readAndNoOpStillRejectAChangedSnapshotAndClosedStorage() throws Exception {
        try (var store=new CommunityStore(root)) {
            String id=store.createTopic(alice,"Topic","Body");
            try (var read=store.stageOperation(() -> store.ticketsJson(actor));
                 var noop=store.stageOperation(() -> { store.setLiked(alice,id,false); return "ok"; })) {
                store.addReply(alice,id,"Changed");
                assertThrows(IOException.class,read::commit); assertThrows(IOException.class,noop::commit);
            }
            try (var closing=store.stageOperation(() -> store.addFeedback(alice,"Hidden"))) {
                store.close(); assertThrows(IOException.class,closing::commit);
            }
        }
    }
    @Test void moderatorContentAndAuditCommitTogether() throws Exception {
        var moderator=new CommunityStore.Actor(new CommunityStore.Identity(UUID.randomUUID(),"Moderator"),true);
        try (var store=new CommunityStore(root)) {
            String id=store.addFeedback(alice,"Private ticket");
            try (var reply=store.stageOperation(() -> { store.replyToTicket(moderator,id,"Admin response"); return "ok"; })) {
                assertFalse(store.ticketsJson(actor).contains("Admin response"));
                assertFalse(store.feedbackModerationAuditJson(moderator).contains("REPLY"));
                assertEquals("ok",reply.commit());
            }
            assertTrue(store.ticketsJson(actor).contains("Admin response"));
            assertTrue(store.feedbackModerationAuditJson(moderator).contains("REPLY"));
        }
    }
}
