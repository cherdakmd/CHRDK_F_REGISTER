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
        try (var site=new ExperimentalSeparateWebsiteCredentials(new Object(),p -> p.equals(current.get()))) {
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
        try (var site=new ExperimentalSeparateWebsiteCredentials(new Object(),p -> p.equals(current.get()))) {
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
        try (var site=new ExperimentalSeparateWebsiteCredentials(new Object(),p -> true)) {
            assertTrue(site.bind(site.issueForAuthenticatedGamePlayer(player),"separate-website-password"));
            assertFalse(site.bind(site.issueForAuthenticatedGamePlayer(other),"replacement-website-password"));
            assertNotNull(site.authenticate("Alice","separate-website-password"));
            assertNull(site.authenticate("Alice","replacement-website-password"));
        }
    }
    @Test void concurrentBindingConsumesCodeAtMostOnce() throws Exception {
        var player=principal();
        try (var site=new ExperimentalSeparateWebsiteCredentials(new Object(),p -> true);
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
        var player=principal(); var site=new ExperimentalSeparateWebsiteCredentials(new Object(),p -> true);
        assertTrue(site.bind(site.issueForAuthenticatedGamePlayer(player),"separate-website-password"));
        var session=site.authenticate("Alice","separate-website-password");
        var pending=site.issueForAuthenticatedGamePlayer(player); site.close();
        assertFalse(site.valid(session)); assertFalse(site.bind(pending,"replacement-website-password"));
        assertNull(site.authenticate("Alice","separate-website-password"));
        assertNull(site.issueForAuthenticatedGamePlayer(player));
    }
    @Test void identityFenceSerializesIssueWithRevocationAndRejectsStaleEvidence() throws Exception {
        var player=principal(); var identityLock=new Object(); var current=new AtomicReference<>(player);
        try (var site=new ExperimentalSeparateWebsiteCredentials(identityLock,p -> {
                 assertTrue(Thread.holdsLock(identityLock)); return p.equals(current.get());
             }); var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            assertTrue(site.bind(site.issueForAuthenticatedGamePlayer(player),"separate-website-password"));
            var evidence=site.authenticate("Alice","separate-website-password"); assertNotNull(evidence);
            var inIssue=new java.util.concurrent.CountDownLatch(1);
            var releaseIssue=new java.util.concurrent.CountDownLatch(1);
            var revokeStarted=new java.util.concurrent.CountDownLatch(1);
            var revoked=new java.util.concurrent.CountDownLatch(1);
            var issuing=pool.submit(() -> site.complete(evidence,verified -> {
                assertTrue(Thread.holdsLock(identityLock)); inIssue.countDown();
                try { if (!releaseIssue.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("issuer timed out"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
                return "synthetic-session";
            }));
            try {
                assertTrue(inIssue.await(5,java.util.concurrent.TimeUnit.SECONDS));
                var revoke=pool.submit(() -> { revokeStarted.countDown(); synchronized(identityLock) { current.set(null); } revoked.countDown(); });
                assertTrue(revokeStarted.await(5,java.util.concurrent.TimeUnit.SECONDS));
                assertFalse(revoked.await(100,java.util.concurrent.TimeUnit.MILLISECONDS));
                releaseIssue.countDown();
                assertEquals("synthetic-session",issuing.get(5,java.util.concurrent.TimeUnit.SECONDS));
                revoke.get(5,java.util.concurrent.TimeUnit.SECONDS);
            } finally { releaseIssue.countDown(); }
            assertFalse(site.valid(evidence));
            assertNull(site.complete(evidence,ignored -> { throw new AssertionError("stale issuer invoked"); }));
        }
    }
    @Test void replacementBeforeCompletionPreventsOldPasswordFromIssuingSession() {
        var player=principal(); var identityLock=new Object();
        try (var site=new ExperimentalSeparateWebsiteCredentials(identityLock,p -> {
                 assertTrue(Thread.holdsLock(identityLock)); return player.equals(p);
             })) {
            assertTrue(site.bind(site.issueForAuthenticatedGamePlayer(player),"separate-website-password"));
            var old=site.authenticate("Alice","separate-website-password"); assertNotNull(old);
            assertTrue(site.bind(site.issueForAuthenticatedGamePlayer(player),"replacement-website-password"));
            assertNull(site.complete(old,ignored -> { throw new AssertionError("old password issued a session"); }));
            var fresh=site.authenticate("Alice","replacement-website-password"); assertNotNull(fresh);
            assertEquals("ok",site.complete(fresh,ignored -> "ok"));
        }
    }

    @Test void revocationDuringBindingPreventsPasswordCommit() throws Exception {
        var player=principal(); var identityLock=new Object(); var current=new AtomicReference<>(player);
        var consumed=new java.util.concurrent.CountDownLatch(1); var proceed=new java.util.concurrent.CountDownLatch(1);
        try (var site=new ExperimentalSeparateWebsiteCredentials(identityLock,p -> {
                 assertTrue(Thread.holdsLock(identityLock)); return p.equals(current.get());
             },() -> {
                 assertFalse(Thread.holdsLock(identityLock)); consumed.countDown();
                 try { if (!proceed.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("binding timed out"); }
                 catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
             }); var pool=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var code=site.issueForAuthenticatedGamePlayer(player);
            var bind=pool.submit(() -> site.bind(code,"separate-website-password"));
            try {
                assertTrue(consumed.await(5,java.util.concurrent.TimeUnit.SECONDS));
                synchronized(identityLock) { current.set(null); }
                proceed.countDown();
                assertFalse(bind.get(5,java.util.concurrent.TimeUnit.SECONDS));
                synchronized(identityLock) { current.set(player); }
                assertNull(site.authenticate("Alice","separate-website-password"));
                assertFalse(site.bind(code,"separate-website-password"));
            } finally { proceed.countDown(); }
        }
    }

}
