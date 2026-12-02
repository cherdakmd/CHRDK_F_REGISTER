package ru.cherdakmd.chrdkregister;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;
import static org.junit.jupiter.api.Assertions.*;

/** Synthetic only: no Bukkit player, persistence, network, or production identity fence. */
class ExperimentalSeparateWebsiteCredentialsTest {
    private static CoreWebGateway.Principal principal() {
        return new CoreWebGateway.Principal(UUID.randomUUID(),"Alice",1,UUID.randomUUID());
    }
    @Test void oneTimeBindingUsesSeparatePasswordAndRevokesOldSessionsOnReset() {
        var player=principal(); var current=new AtomicReference<>(player);
        try (var site=new ExperimentalSeparateWebsiteCredentials(p -> p.equals(current.get()))) {
            var code=site.issueForAuthenticatedGamePlayer(player);
            assertNotNull(code); assertFalse(site.bind(code,"short"));
            assertTrue(site.bind(code,"separate-website-password"));
            assertFalse(site.bind(code,"another-website-password"));
            assertNull(site.authenticate("Alice","synthetic-game-password"));
            assertNull(site.authenticate("Alice","wrong-website-password"));
            var session=site.authenticate("ALICE","separate-website-password");
            assertNotNull(session); assertEquals(player,session.principal()); assertTrue(site.valid(session));
            assertFalse(session.toString().contains("separate-website-password"));
            var next=site.issueForAuthenticatedGamePlayer(player);
            assertTrue(site.bind(next,"replacement-website-password"));
            assertFalse(site.valid(session)); assertNull(site.authenticate("Alice","separate-website-password"));
            assertNotNull(site.authenticate("Alice","replacement-website-password"));
        }
    }
    @Test void replacementAndIdentityRevocationFailClosed() {
        var player=principal(); var current=new AtomicReference<>(player);
        try (var site=new ExperimentalSeparateWebsiteCredentials(p -> p.equals(current.get()))) {
            var first=site.issueForAuthenticatedGamePlayer(player);
            var second=site.issueForAuthenticatedGamePlayer(player);
            assertFalse(site.bind(first,"separate-website-password"));
            assertTrue(site.bind(second,"separate-website-password"));
            var session=site.authenticate("Alice","separate-website-password"); assertNotNull(session);
            var pending=site.issueForAuthenticatedGamePlayer(player);
            current.set(null);
            assertFalse(site.valid(session)); assertNull(site.authenticate("Alice","separate-website-password"));
            assertFalse(site.bind(pending,"replacement-website-password"));
            assertNull(site.issueForAuthenticatedGamePlayer(player));
        }
    }
    @Test void anotherAccountCannotClaimAnAlreadyBoundName() {
        var player=principal(); var other=principal();
        try (var site=new ExperimentalSeparateWebsiteCredentials(p -> true)) {
            assertTrue(site.bind(site.issueForAuthenticatedGamePlayer(player),"separate-website-password"));
            assertFalse(site.bind(site.issueForAuthenticatedGamePlayer(other),"replacement-website-password"));
            assertNotNull(site.authenticate("Alice","separate-website-password"));
            assertNull(site.authenticate("Alice","replacement-website-password"));
        }
    }
    @Test void concurrentBindingConsumesCodeAtMostOnce() throws Exception {
        var player=principal();
        try (var site=new ExperimentalSeparateWebsiteCredentials(p -> true);
             var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var code=site.issueForAuthenticatedGamePlayer(player);
            var start=new java.util.concurrent.CountDownLatch(1);
            var a=pool.submit(() -> { start.await(); return site.bind(code,"first-website-password"); });
            var b=pool.submit(() -> { start.await(); return site.bind(code,"second-website-password"); });
            start.countDown();
            boolean first=a.get(),second=b.get(); assertTrue(first ^ second);
            assertNotNull(site.authenticate("Alice",first ? "first-website-password" : "second-website-password"));
        }
    }
    @Test void closeDiscardsCredentialsAndPendingCodes() {
        var player=principal(); var site=new ExperimentalSeparateWebsiteCredentials(p -> true);
        assertTrue(site.bind(site.issueForAuthenticatedGamePlayer(player),"separate-website-password"));
        var session=site.authenticate("Alice","separate-website-password");
        var pending=site.issueForAuthenticatedGamePlayer(player); site.close();
        assertFalse(site.valid(session)); assertFalse(site.bind(pending,"replacement-website-password"));
        assertNull(site.authenticate("Alice","separate-website-password"));
        assertNull(site.issueForAuthenticatedGamePlayer(player));
    }
}
