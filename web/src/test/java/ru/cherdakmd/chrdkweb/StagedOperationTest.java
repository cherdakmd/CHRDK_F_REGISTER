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
    @Test void reservedWriteIsInvisibleAndBlocksConcurrentWritesUntilFinished() throws Exception {
        try (var store=new CommunityStore(root)) {
            try (var one=store.stageOperation(() -> store.createTopic(alice,"Reserved","Body"));
                 var stale=store.stageOperation(() -> store.createTopic(alice,"Stale","Body"))) {
                one.reserve();
                assertFalse(store.publicJson().contains("Reserved"));
                assertThrows(IOException.class,stale::reserve);
                assertThrows(IOException.class,() -> store.createTopic(alice,"Direct","Body"));
                assertThrows(IOException.class,() -> store.stageOperation(() -> store.addFeedback(alice,"Other")));
                assertNotNull(one.finishReserved());
                assertThrows(IOException.class,one::finishReserved);
                assertTrue(store.publicJson().contains("Reserved"));
                assertFalse(store.publicJson().contains("Direct"));
            }
        }
        try (var store=new CommunityStore(root)) { assertTrue(store.publicJson().contains("Reserved")); }
    }
    @Test void failedOrAbandonedReservationDoesNotPublishOrBlockFutureWrites() throws Exception {
        try (var store=new CommunityStore(root)) {
            try (var cancelled=store.stageOperation(() -> store.createTopic(alice,"Abandoned","Body"))) { cancelled.reserve(); }
            try (var failed=store.stageOperation(() -> store.createTopic(alice,"Failed","Body"))) {
                failed.reserve();
                Files.delete(root.resolve("community.initialized"));
                assertThrows(IOException.class,failed::finishReserved);
            }
            assertFalse(store.publicJson().contains("Failed"));
            assertFalse(store.publicJson().contains("Abandoned"));
            assertThrows(IOException.class,() -> store.createTopic(alice,"Unhealthy","Body"));
        }
    }
    @Test void storageIoDoesNotHoldStoreMonitorAndShutdownKeepsLockUntilFinished() throws Exception {
        var store=new CommunityStore(root);
        try (var pending=store.stageOperation(() -> store.createTopic(alice,"Slow","Body"));
             var pool=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            pending.reserve();
            var entered=new java.util.concurrent.CountDownLatch(1);
            var resume=new java.util.concurrent.CountDownLatch(1);
            var future=pool.submit(() -> pending.finishReserved(() -> {
                entered.countDown();
                try { if (!resume.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timeout"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
            }));
            try {
                assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));
                assertFalse(store.publicJson().contains("Slow"));
                assertThrows(IOException.class,() -> store.createTopic(alice,"Conflicting","Body"));
                store.close();
                assertThrows(Exception.class,() -> new CommunityStore(root));
            } finally { resume.countDown(); }
            assertNotNull(future.get(5,java.util.concurrent.TimeUnit.SECONDS));
        } finally { store.close(); }
        try (var reopened=new CommunityStore(root)) { assertTrue(reopened.publicJson().contains("Slow")); }
    }
}
