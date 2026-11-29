package ru.cherdakmd.chrdkweb;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class CommunityStoreTest {
 @TempDir Path directory;
 @Test void forumPersistsAndNeverExposesPrivateFeedbackOrAccountIds() throws Exception {
    var author=new CommunityStore.Identity(UUID.randomUUID(),"TestPlayer");
    String topicId;
    try(var store=new CommunityStore(directory)) {
        topicId=store.createTopic(author,"Тема", "Сообщение");
        store.addReply(author,topicId,"Ответ");
        store.addFeedback(author,"PRIVATE_FEEDBACK");
        String data=store.publicJson();
        assertTrue(data.contains("Тема")); assertTrue(data.contains("Ответ"));
        assertFalse(data.contains("PRIVATE_FEEDBACK")); assertFalse(data.contains(author.accountId().toString()));
        assertThrows(java.io.IOException.class, () -> new CommunityStore(directory));
        assertThrows(IllegalArgumentException.class, () -> store.createTopic(author," ","text"));
        assertThrows(IllegalArgumentException.class, () -> store.addFeedback(author,"x\u0000y"));
    }
    try(var store=new CommunityStore(directory)) { assertTrue(store.publicJson().contains("Сообщение")); }
 }
 @Test void corruptDataIsNotReplacedWithEmptyStorage() throws Exception {
    Path file=directory.resolve("community.json"); Files.writeString(file,"{ broken");
    assertThrows(java.io.IOException.class, () -> new CommunityStore(directory));
    assertEquals("{ broken",Files.readString(file));
 }
}
