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
 @Test void publicForumReportsTruncationAndKeepsPinnedTopicsVisible() throws Exception {
    var author=new CommunityStore.Identity(UUID.randomUUID(),"TestPlayer");
    try(var store=new CommunityStore(directory)) {
        var old=store.createTopic(author,"Самая ранняя тема","Текст");
        for(int i=0;i<51;i++) store.createTopic(author,"Тема "+i,"Текст");
        store.moderateTopic(new CommunityStore.Actor(author,true),old,CommunityStore.Category.DISCUSSION,false,true);
        store.addFeedback(author,"SECRET_FEEDBACK");
        var json=store.publicJson();
        var data=com.google.gson.JsonParser.parseString(json).getAsJsonObject();
        assertEquals(52,data.get("totalTopics").getAsInt());
        assertEquals(50,data.getAsJsonArray("topics").size());
        assertEquals(old,data.getAsJsonArray("topics").get(0).getAsJsonObject().get("id").getAsString());
        assertFalse(json.contains("SECRET_FEEDBACK"));
        assertFalse(json.contains(author.accountId().toString()));
    }
 }
 @Test void corruptDataIsNotReplacedWithEmptyStorage() throws Exception {
    Path file=directory.resolve("community.json"); Files.writeString(file,"{ broken");
    assertThrows(java.io.IOException.class, () -> new CommunityStore(directory));
    assertEquals("{ broken",Files.readString(file));
 }
}
