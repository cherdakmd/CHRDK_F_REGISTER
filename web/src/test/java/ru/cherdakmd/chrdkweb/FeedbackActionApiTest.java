package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class FeedbackActionApiTest {
    @TempDir Path folder;
    private static FeedbackActionApi.Request request(WebSessions.Issued session,String body) {
        return new FeedbackActionApi.Request(true,List.of("https://example.org"),
                List.of(WebSessionCookie.NAME+"="+session.sessionToken()),List.of(session.csrfToken()),
                "application/json",body.getBytes(StandardCharsets.UTF_8));
    }
    @Test void ticketsArePrivateAndOwnerCanReplyAcrossRestart() throws Exception {
        UUID aliceId=UUID.randomUUID(), bobId=UUID.randomUUID(), epoch=UUID.randomUUID();
        String ticket;
        try (var store=new CommunityStore(folder); var sessions=new WebSessions(10,2)) {
            var alice=sessions.issue(new WebSessions.Principal(aliceId,"Alice",0,epoch),Duration.ofHours(1));
            var bob=sessions.issue(new WebSessions.Principal(bobId,"Bob",0,epoch),Duration.ofHours(1));
            var api=new FeedbackActionApi(store,new WebOriginPolicy("https://example.org"),(token,csrf,operation) -> {
                synchronized (sessions) {
                    var player=sessions.authenticate(token,p -> true);
                    if (player==null || !sessions.verifyCsrf(token,csrf)) return null;
                    return operation.apply(new CommunityStore.Actor(new CommunityStore.Identity(player.accountId(),player.playerName()),false));
                }
            });
            var result=api.post(request(alice,"{\"action\":\"create\",\"body\":\"Please review my ban\"}"));
            assertEquals(200,result.status());
            ticket=JsonParser.parseString(result.json()).getAsJsonObject().get("id").getAsString();
            assertTrue(api.post(request(alice,"{\"action\":\"list\"}")).json().contains("Please review my ban"));
            assertFalse(api.post(request(bob,"{\"action\":\"list\"}")).json().contains("Please review my ban"));
            assertEquals(403,api.post(request(bob,"{\"action\":\"reply\",\"ticketId\":\""+ticket+"\",\"body\":\"Intrusion\"}")).status());
            assertEquals(200,api.post(request(alice,"{\"action\":\"reply\",\"ticketId\":\""+ticket+"\",\"body\":\"More details\"}")).status());
            assertFalse(store.publicJson().contains("Please review my ban"));
            assertFalse(store.publicJson().contains("More details"));
            assertEquals(400,api.post(request(alice,"{\"action\":\"list\",\"moderator\":true}")).status());
            sessions.revoke(alice.sessionToken());
            assertEquals(403,api.post(request(alice,"{\"action\":\"list\"}")).status());
        }
        try (var store=new CommunityStore(folder)) {
            String own=store.ticketsJson(new CommunityStore.Actor(new CommunityStore.Identity(aliceId,"Alice"),false));
            assertTrue(own.contains(ticket)); assertTrue(own.contains("More details"));
            assertFalse(store.ticketsJson(new CommunityStore.Actor(new CommunityStore.Identity(bobId,"Bob"),false)).contains(ticket));
        }
    }
    @Test void moderatorCanAnswerAndChangeStatusOnlyWhilePermissionIsCurrent() throws Exception {
        UUID aliceId=UUID.randomUUID(), staffId=UUID.randomUUID(), epoch=UUID.randomUUID();
        var staffAllowed=new java.util.concurrent.atomic.AtomicBoolean(true);
        try (var store=new CommunityStore(folder); var sessions=new WebSessions(10,2)) {
            var alice=sessions.issue(new WebSessions.Principal(aliceId,"Alice",0,epoch),Duration.ofHours(1));
            var staff=sessions.issue(new WebSessions.Principal(staffId,"Mod",0,epoch),Duration.ofHours(1));
            var api=new FeedbackActionApi(store,new WebOriginPolicy("https://example.org"),(token,csrf,operation) -> {
                synchronized (sessions) {
                    var player=sessions.authenticate(token,p -> true);
                    if (player==null || !sessions.verifyCsrf(token,csrf)) return null;
                    boolean moderator=player.accountId().equals(staffId) && staffAllowed.get();
                    return operation.apply(new CommunityStore.Actor(new CommunityStore.Identity(player.accountId(),player.playerName()),moderator));
                }
            });
            var created=api.post(request(alice,"{\"action\":\"create\",\"body\":\"My appeal\"}"));
            String id=JsonParser.parseString(created.json()).getAsJsonObject().get("id").getAsString();
            String status="{\"action\":\"status\",\"ticketId\":\""+id+"\",\"status\":\"IN_PROGRESS\"}";
            String reply="{\"action\":\"reply\",\"ticketId\":\""+id+"\",\"body\":\"We are reviewing it\"}";
            assertEquals(403,api.post(request(alice,status)).status());
            assertEquals(400,api.post(request(alice,"{\"action\":\"status\",\"ticketId\":\""+id+"\",\"status\":\"CLOSED\",\"moderator\":true}")).status());
            assertTrue(api.post(request(staff,"{\"action\":\"list\"}")).json().contains("My appeal"));
            assertEquals(200,api.post(request(staff,status)).status());
            assertEquals(200,api.post(request(staff,reply)).status());
            assertEquals(403,api.post(request(alice,"{\"action\":\"audit\"}")).status());
            var audit=api.post(request(staff,"{\"action\":\"audit\"}"));
            assertEquals(200,audit.status());
            assertEquals(2,JsonParser.parseString(audit.json()).getAsJsonObject().getAsJsonArray("events").size());
            assertFalse(audit.json().contains("My appeal")); assertFalse(audit.json().contains("We are reviewing it"));
            String ownerView=api.post(request(alice,"{\"action\":\"list\"}")).json();
            assertTrue(ownerView.contains("We are reviewing it")); assertTrue(ownerView.contains("IN_PROGRESS"));
            staffAllowed.set(false);
            assertEquals(403,api.post(request(staff,"{\"action\":\"audit\"}")).status());
            assertFalse(api.post(request(staff,"{\"action\":\"list\"}")).json().contains("My appeal"));
            assertEquals(403,api.post(request(staff,reply)).status());
            assertEquals(403,api.post(request(staff,status)).status());
            assertFalse(store.publicJson().contains("My appeal"));
        }
    }
    @Test void originCsrfAndInputAreRequired() throws Exception {
        try (var store=new CommunityStore(folder); var sessions=new WebSessions(10,2)) {
            var alice=sessions.issue(new WebSessions.Principal(UUID.randomUUID(),"Alice",0,UUID.randomUUID()),Duration.ofHours(1));
            var api=new FeedbackActionApi(store,new WebOriginPolicy("https://example.org"),(token,csrf,operation) -> {
                var player=sessions.authenticate(token,p -> true);
                if (player==null || !sessions.verifyCsrf(token,csrf)) return null;
                return operation.apply(new CommunityStore.Actor(new CommunityStore.Identity(player.accountId(),player.playerName()),false));
            });
            byte[] body="{\"action\":\"create\",\"body\":\"Help\"}".getBytes(StandardCharsets.UTF_8);
            String cookie=WebSessionCookie.NAME+"="+alice.sessionToken();
            assertEquals(403,api.post(new FeedbackActionApi.Request(false,List.of("https://example.org"),List.of(cookie),List.of(alice.csrfToken()),"application/json",body)).status());
            assertEquals(403,api.post(new FeedbackActionApi.Request(true,List.of("https://evil.example"),List.of(cookie),List.of(alice.csrfToken()),"application/json",body)).status());
            assertEquals(403,api.post(new FeedbackActionApi.Request(true,List.of("https://example.org"),List.of(cookie),List.of("x".repeat(43)),"application/json",body)).status());
            assertEquals(400,api.post(request(alice,"{\"action\":\"create\",\"body\":\"Help\",\"author\":\"Bob\"}")).status());
            assertEquals(400,api.post(request(alice,"{\"action\":\"list\",\"action\":\"create\"}")).status());
        }
    }
}
