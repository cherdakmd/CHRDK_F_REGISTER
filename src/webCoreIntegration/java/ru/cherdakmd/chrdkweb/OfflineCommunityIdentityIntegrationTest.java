package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.LocalCoreFixture;
import static org.junit.jupiter.api.Assertions.*;

/** Real Core and CommunityStore snapshots, synthetic data only; no installation. */
class OfflineCommunityIdentityIntegrationTest {
    @TempDir Path root;

    private String run(int expected, String... command) throws Exception {
        var process=new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!process.waitFor(30,TimeUnit.SECONDS)) {
            process.destroyForcibly(); throw new AssertionError("Offline assessment timed out");
        }
        String output=new String(process.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        assertEquals(expected,process.exitValue(),output);
        return output;
    }

    @Test void checksRealCommunityReferencesWithoutRewritingEitherSnapshot() throws Exception {
        try (var core=new LocalCoreFixture(root,UUID.randomUUID(),false)) {
            assertTrue(core.banned()); core.addSyntheticBob(UUID.randomUUID());
        }
        Path source=root.resolve("core/data.json"), candidate=root.resolve("candidate"), web=root.resolve("web");
        Files.createDirectories(web);
        var obj=JsonParser.parseString(Files.readString(source)).getAsJsonObject();
        UUID id=UUID.fromString(obj.getAsJsonObject("accounts").getAsJsonObject("alice").get("webAccountId").getAsString());
        UUID bobId=UUID.fromString(obj.getAsJsonObject("accounts").getAsJsonObject("bob").get("webAccountId").getAsString());
        var author=new CommunityStore.Identity(id,"Alice"); var bob=new CommunityStore.Identity(bobId,"Bob");
        var moderator=new CommunityStore.Actor(author,true);
        try (var store=new CommunityStore(web.resolve("community"))) {
            String topic=store.createTopic(author,"Synthetic topic","Synthetic text");
            store.setSubscribed(author,topic,true);
            store.addReply(bob,topic,"Synthetic reply");
            store.setLiked(author,topic,true);
            store.moderateTopic(moderator,topic,CommunityStore.Category.IDEAS,false,true);
            String ticket=store.addFeedback(author,"PRIVATE synthetic text");
            store.replyToTicket(moderator,ticket,"PRIVATE synthetic reply");
        }
        Path community=web.resolve("community/community.json"); byte[] oldCore=Files.readAllBytes(source), oldWeb=Files.readAllBytes(community);
        run(0,"python3","tools/web_identity/prepare_appeal_ids.py",source.toString(),candidate.toString());
        String output=run(0,"python3","tools/web_identity/verify_candidate.py",source.toString(),candidate.toString(),web.toString());
        assertTrue(output.contains("topics=1")); assertTrue(output.contains("replies=1"));
        assertTrue(output.contains("likes=1")); assertTrue(output.contains("subscriptions=1")); assertTrue(output.contains("notifications=1"));
        assertTrue(output.contains("existing_private_tickets=1")); assertTrue(output.contains("ticket_messages=1"));
        assertTrue(output.contains("moderation_events=1")); assertTrue(output.contains("feedback_moderation_events=1"));
        assertFalse(output.contains("Alice")); assertFalse(output.contains("PRIVATE")); assertFalse(output.contains(id.toString()));
        assertArrayEquals(oldCore,Files.readAllBytes(source)); assertArrayEquals(oldWeb,Files.readAllBytes(community));
        var changed=JsonParser.parseString(Files.readString(community)).getAsJsonObject();
        changed.getAsJsonArray("topics").get(0).getAsJsonObject().getAsJsonArray("replies").get(0)
                .getAsJsonObject().addProperty("authorId",UUID.randomUUID().toString());
        Files.writeString(community,changed.toString()); byte[] altered=Files.readAllBytes(community);
        String refused=run(1,"python3","tools/web_identity/verify_candidate.py",source.toString(),candidate.toString(),web.toString());
        assertTrue(refused.contains("verified migration")); assertFalse(refused.contains("PRIVATE"));
        assertArrayEquals(oldCore,Files.readAllBytes(source)); assertArrayEquals(altered,Files.readAllBytes(community));
    }
}
