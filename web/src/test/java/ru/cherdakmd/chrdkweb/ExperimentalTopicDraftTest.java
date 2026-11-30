package ru.cherdakmd.chrdkweb;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Narrow storage experiment, not a complete publication authorization test. */
class ExperimentalTopicDraftTest {
    @TempDir Path root;
    private final CommunityStore.Identity alice=new CommunityStore.Identity(UUID.randomUUID(),"Alice");
    private CommunityStore.ExperimentalPublicationDraft draft(CommunityStore store,String title) throws IOException {
        return store.prepareExperimentalTopic(alice,CommunityStore.Category.IDEAS,title,"body");
    }
    private long files() throws IOException {
        try (var list=Files.list(root)) { return list.filter(p -> p.getFileName().toString().startsWith(".community-draft-")).count(); }
    }
    @Test void stageIsPrivateUntilOneShotCommitAndPersistsOnReopen() throws Exception {
        String id;
        try (var store=new CommunityStore(root); var pending=draft(store,"Visible only after commit")) {
            assertEquals(1,files());
            assertFalse(pending.toString().contains("Visible"));
            assertFalse(store.publicJson().contains("Visible only after commit"));
            id=pending.commit();
            assertTrue(store.publicJson().contains("Visible only after commit"));
            assertThrows(IOException.class,pending::commit);
        }
        assertEquals(0,files());
        try (var store=new CommunityStore(root)) { assertTrue(store.publicJson().contains(id)); }
    }
    @Test void staleDraftCannotOverwriteConcurrentChangesAndGetsCleaned() throws Exception {
        try (var store=new CommunityStore(root); var one=draft(store,"One"); var two=draft(store,"Two")) {
            one.commit();
            assertThrows(IOException.class,two::commit);
            assertThrows(IOException.class,two::commit);
            assertTrue(store.publicJson().contains("One")); assertFalse(store.publicJson().contains("Two"));
        }
        assertEquals(0,files());
        try (var store=new CommunityStore(root)) {
            assertTrue(store.publicJson().contains("One")); assertFalse(store.publicJson().contains("Two"));
        }
    }
    @Test void concurrentDraftsFromSameSnapshotHaveExactlyOneWinner() throws Exception {
        try (var store=new CommunityStore(root); var pool=java.util.concurrent.Executors.newFixedThreadPool(4)) {
            var drafts=new ArrayList<CommunityStore.ExperimentalPublicationDraft>();
            try {
                for (int i=0;i<4;i++) drafts.add(draft(store,"Candidate "+i));
                var start=new java.util.concurrent.CountDownLatch(1);
                var futures=new ArrayList<java.util.concurrent.Future<Boolean>>();
                for (var pending : drafts) futures.add(pool.submit(() -> {
                    start.await();
                    try { pending.commit(); return true; } catch (IOException stale) { return false; }
                }));
                start.countDown(); int winners=0;
                for (var future : futures) if (future.get(5,java.util.concurrent.TimeUnit.SECONDS)) winners++;
                assertEquals(1,winners);
                var json=com.google.gson.JsonParser.parseString(store.publicJson()).getAsJsonObject();
                assertEquals(1,json.get("totalTopics").getAsInt());
            } finally { for (var pending : drafts) pending.close(); }
        }
        assertEquals(0,files());
    }
    @Test void cancelledClosedAndCapacityLimitedDraftsNeverBecomePublic() throws Exception {
        try (var store=new CommunityStore(root)) {
            var drafts=new ArrayList<CommunityStore.ExperimentalPublicationDraft>();
            try {
                for (int i=0;i<16;i++) drafts.add(draft(store,"Private "+i));
                assertThrows(IOException.class,() -> draft(store,"Too many"));
                assertEquals(16,files());
                drafts.getFirst().close(); drafts.getFirst().close();
                assertThrows(IOException.class,drafts.getFirst()::commit);
                try (var available=draft(store,"Available")) { assertFalse(store.publicJson().contains("Available")); }
                assertFalse(store.publicJson().contains("Private"));
            } finally { for (var item : drafts) item.close(); }
            assertEquals(0,files());
            var closed=draft(store,"After close");
            store.close();
            try { assertThrows(IOException.class,closed::commit); }
            finally { closed.close(); }
        }
        assertEquals(0,files());
        try (var store=new CommunityStore(root)) { assertFalse(store.publicJson().contains("After close")); }
    }
}
