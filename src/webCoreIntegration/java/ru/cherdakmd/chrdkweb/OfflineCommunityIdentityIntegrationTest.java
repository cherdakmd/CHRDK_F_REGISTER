package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.HexFormat;
import java.security.MessageDigest;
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
    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Test void reviewedSyntheticLegacyTicketCopyOpensWithOnlyNewOwnerAccess() throws Exception {
        UUID legacy=UUID.randomUUID();
        try (var core=new LocalCoreFixture(root,legacy,false)) { core.addSyntheticBob(UUID.randomUUID()); }
        Path source=root.resolve("core/data.json"), candidate=root.resolve("candidate"), web=root.resolve("web");
        Files.createDirectories(web);
        var coreSnapshot=JsonParser.parseString(Files.readString(source)).getAsJsonObject();
        var accounts=coreSnapshot.getAsJsonObject("accounts");
        UUID bobId=UUID.fromString(accounts.getAsJsonObject("bob").get("webAccountId").getAsString());
        accounts.getAsJsonObject("alice").remove("webAccountId");
        byte[] raw=coreSnapshot.toString().getBytes(StandardCharsets.UTF_8);
        Files.write(source,raw); Files.writeString(source.resolveSibling("data.json.sha256"),hash(raw));
        UUID ticket;
        try (var store=new CommunityStore(web.resolve("community"))) {
            var alice=new CommunityStore.Identity(legacy,"Alice");
            ticket=UUID.fromString(store.addFeedback(alice,"Synthetic confidential ticket"));
            store.replyToTicket(new CommunityStore.Actor(new CommunityStore.Identity(bobId,"Bob"),true),ticket.toString(),"Synthetic moderator reply");
        }
        Path community=web.resolve("community/community.json"); byte[] before=Files.readAllBytes(community);
        run(0,"python3","tools/web_identity/prepare_appeal_ids.py",source.toString(),candidate.toString());
        UUID newId=UUID.fromString(JsonParser.parseString(Files.readString(candidate.resolve("data.json")))
                .getAsJsonObject().getAsJsonObject("accounts").getAsJsonObject("alice").get("webAccountId").getAsString());
        var review=new JsonObject(); review.addProperty("format","chrdk-ticket-reassignment-test-1");
        review.addProperty("review","REVIEWED-TEST-ONLY-NOT-INSTALLABLE");
        review.addProperty("source_core_sha256",hash(raw)); review.addProperty("source_community_sha256",hash(before));
        review.addProperty("candidate_core_sha256",hash(Files.readAllBytes(candidate.resolve("data.json"))));
        var item=new JsonObject(); item.addProperty("ticket_id",ticket.toString()); item.addProperty("previous_author_id",legacy.toString());
        item.addProperty("new_account_id",newId.toString()); var tickets=new JsonArray(); tickets.add(item); review.add("tickets",tickets);
        Path reviewFile=root.resolve("review.json"), output=root.resolve("ticket-candidate"); Files.writeString(reviewFile,review.toString());
        String result=run(0,"python3","tools/web_identity/prepare_ticket_reassignment.py",source.toString(),candidate.toString(),web.toString(),reviewFile.toString(),output.toString());
        assertTrue(result.contains("NOT INSTALLED")); assertFalse(result.contains("Synthetic confidential"));
        String verified=run(0,"python3","tools/web_identity/verify_ticket_candidate.py",source.toString(),candidate.toString(),web.toString(),reviewFile.toString(),output.toString());
        assertTrue(verified.contains("Nothing installed")); assertFalse(verified.contains("Synthetic confidential"));
        assertArrayEquals(raw,Files.readAllBytes(source)); assertArrayEquals(before,Files.readAllBytes(community));
        // The transaction helper is called only from this synthetic test. Its gate
        // is a model, not connected to real plugin startup or production recovery.
        Path rehearsal=root.resolve("synthetic-transaction"); Files.createDirectory(rehearsal);
        String transaction="""
                import sys
                from pathlib import Path
                sys.path.insert(0,'tools/web_identity')
                from rehearse_install_recovery import make_fixture, prepare_and_install
                root, source, core, community, web = map(Path,sys.argv[1:])
                make_fixture(root)
                (root/'core/data.json').write_bytes(source.read_bytes())
                (root/'core/data.json.sha256').write_bytes(source.with_name('data.json.sha256').read_bytes())
                (root/'web/community.json').write_bytes(community.read_bytes())
                prepare_and_install(root,updates=(core.joinpath('data.json').read_bytes(),
                    core.joinpath('data.json.sha256').read_bytes(),web.joinpath('community.json').read_bytes()))
                """;
        run(0,"python3","-c",transaction,rehearsal.toString(),source.toString(),candidate.toString(),community.toString(),output.toString());
        assertArrayEquals(Files.readAllBytes(candidate.resolve("data.json")),Files.readAllBytes(rehearsal.resolve("core/data.json")));
        assertFalse(Files.exists(rehearsal.resolve("migration.blocked")));
        Path isolated=root.resolve("isolated-community"); Files.createDirectory(isolated);
        Files.copy(rehearsal.resolve("web/community.json"),isolated.resolve("community.json"));
        for (int attempt=0;attempt<2;attempt++) try (var store=new CommunityStore(isolated)) {
            var alice=new CommunityStore.Actor(new CommunityStore.Identity(newId,"Alice"),false);
            var bob=new CommunityStore.Actor(new CommunityStore.Identity(bobId,"Bob"),false);
            var old=new CommunityStore.Actor(new CommunityStore.Identity(legacy,"Alice"),false);
            assertTrue(store.ticketsJson(alice).contains("Synthetic confidential ticket"));
            assertTrue(store.ticketsJson(alice).contains("Synthetic moderator reply"));
            assertFalse(store.ticketsJson(bob).contains("Synthetic confidential ticket"));
            assertFalse(store.ticketsJson(old).contains("Synthetic confidential ticket"));
        }
    }

}
