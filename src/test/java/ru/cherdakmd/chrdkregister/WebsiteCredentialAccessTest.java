package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;
import static org.junit.jupiter.api.Assertions.*;

/** Synthetic identities only; real game/plugin/session lifecycle is not connected. */
class WebsiteCredentialAccessTest {
    @TempDir Path root;
    private static final String OLD="synthetic-site-password", NEW="replacement-site-password";
    private static CoreWebGateway.Principal principal() { return new CoreWebGateway.Principal(UUID.randomUUID(),"Alice",1,UUID.randomUUID()); }
    private static boolean get(java.util.concurrent.CompletionStage<Boolean> result) throws Exception { return result.toCompletableFuture().get(10,TimeUnit.SECONDS); }
    private static void await(CountDownLatch latch) {
        try { if (!latch.await(10,TimeUnit.SECONDS)) throw new AssertionError("test timed out"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    private static final class Fixture implements AutoCloseable {
        final Object monitor=new Object(); final AtomicReference<CoreWebGateway.Principal> identity;
        final WebsiteCredentialJournal journal; final WebsiteBindingCoordinator coordinator; final WebsiteCredentialAccess access;
        volatile Runnable afterConsume=() -> { }, beforePrepare=() -> { };
        Fixture(Path root,CoreWebGateway.Principal p,boolean reopen) throws Exception {
            identity=new AtomicReference<>(p);
            journal=reopen ? WebsiteCredentialJournal.openExisting(root) : WebsiteCredentialJournal.createNew(root);
            var bindFence=new WebsiteBindingCoordinator.IdentityFence() {
                public boolean current(CoreWebGateway.Principal value) { assertTrue(Thread.holdsLock(monitor)); return value.equals(identity.get()); }
                public BooleanSupplier prepare(CoreWebGateway.Principal value) { assertFalse(Thread.holdsLock(monitor)); return () -> value.equals(identity.get()); }
            };
            coordinator=new WebsiteBindingCoordinator(monitor,bindFence,new ExperimentalWebLoginCodes(5,Duration.ofMinutes(1)),
                    new WebsiteCredentialWriter(monitor,journal),() -> afterConsume.run());
            var loginFence=new WebsiteCredentialAccess.IdentityFence() {
                public CoreWebGateway.Principal resolve(UUID id) {
                    assertFalse(Thread.holdsLock(monitor)); var current=identity.get(); return current!=null && current.accountId().equals(id) ? current : null;
                }
                public BooleanSupplier prepare(CoreWebGateway.Principal p) {
                    assertFalse(Thread.holdsLock(monitor)); beforePrepare.run(); return () -> { assertTrue(Thread.holdsLock(monitor)); return p.equals(identity.get()); };
                }
                public boolean current(CoreWebGateway.Principal p) { assertTrue(Thread.holdsLock(monitor)); return p.equals(identity.get()); }
            };
            access=new WebsiteCredentialAccess(monitor,coordinator,journal,loginFence);
        }
        boolean bind(String password) throws Exception { return get(coordinator.bind(coordinator.issue(identity.get()),"Alice",password)); }
        @Override public void close() throws Exception {
            access.shutdownAndAwait(10,TimeUnit.SECONDS); coordinator.shutdownAndAwait(10,TimeUnit.SECONDS); journal.close();
        }
    }
    @Test void separatePasswordEvidenceRequiresFreshValidationAndSurvivesRestart() throws Exception {
        var p=principal(); WebsiteCredentialAccess.Evidence old;
        try (var f=new Fixture(root,p,false)) {
            assertTrue(f.bind(OLD));
            assertNull(f.access.authenticate("Alice","synthetic-game-password"));
            assertNull(f.access.authenticate("Alice","wrong-website-password"));
            assertNull(f.access.authenticate("Bob",OLD));
            old=f.access.authenticate("ALICE",OLD); assertNotNull(old); assertEquals(p,old.principal());
            assertFalse(old.toString().contains(OLD));
            assertTrue(f.access.valid(old));
            assertEquals("synthetic-session",f.access.complete(old,e -> { assertTrue(Thread.holdsLock(f.monitor)); return "synthetic-session"; }));
        }
        try (var f=new Fixture(root,p,true)) {
            assertFalse(f.access.valid(old));
            var fresh=f.access.authenticate("Alice",OLD); assertNotNull(fresh); assertTrue(f.access.valid(fresh));
        }
    }
    @Test void passwordReplacementPermanentlyInvalidatesOldEvidenceAndOldPassword() throws Exception {
        var p=principal();
        try (var f=new Fixture(root,p,false)) {
            assertTrue(f.bind(OLD)); var old=f.access.authenticate("Alice",OLD); assertNotNull(old);
            assertTrue(f.bind(NEW)); assertFalse(f.access.valid(old));
            assertNull(f.access.complete(old,e -> { throw new AssertionError("stale evidence issued session"); }));
            assertNull(f.access.authenticate("Alice",OLD)); var fresh=f.access.authenticate("Alice",NEW); assertNotNull(fresh); assertTrue(f.access.valid(fresh));
        }
    }
    @Test void wrongNicknameDoesNotRevokeExistingEvidence() throws Exception {
        var p=principal();
        try (var f=new Fixture(root,p,false)) {
            assertTrue(f.bind(OLD)); var old=f.access.authenticate("Alice",OLD); assertNotNull(old);
            assertFalse(get(f.coordinator.bind(f.coordinator.issue(p),"Bob",NEW))); assertTrue(f.access.valid(old));
        }
    }
    @Test void acceptedBindingRevokesEvidenceBeforeDiskAndPreventsLoginWhileInFlight() throws Exception {
        var p=principal(); var entered=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        try (var f=new Fixture(root,p,false); var pool=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            assertTrue(f.bind(OLD)); var old=f.access.authenticate("Alice",OLD); assertNotNull(old);
            f.afterConsume=() -> { entered.countDown(); await(proceed); };
            try {
                var code=f.coordinator.issue(p); var bind=pool.submit(() -> get(f.coordinator.bind(code,"Alice",NEW))); await(entered);
                assertFalse(f.access.valid(old)); assertNull(f.access.authenticate("Alice",OLD));
                proceed.countDown(); assertTrue(bind.get(10,TimeUnit.SECONDS));
                assertFalse(f.access.valid(old)); assertNotNull(f.access.authenticate("Alice",NEW));
            } finally { proceed.countDown(); }
        }
    }
    @Test void passwordReplacementDuringLoginCannotIssueFromOldVerification() throws Exception {
        var p=principal(); var entered=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        try (var f=new Fixture(root,p,false); var pool=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            assertTrue(f.bind(OLD)); f.beforePrepare=() -> { entered.countDown(); await(proceed); };
            try {
                var login=pool.submit(() -> f.access.authenticate("Alice",OLD)); await(entered);
                assertTrue(f.bind(NEW)); proceed.countDown(); assertNull(login.get(10,TimeUnit.SECONDS));
                f.beforePrepare=() -> { }; assertNotNull(f.access.authenticate("Alice",NEW));
            } finally { proceed.countDown(); }
        }
    }
    @Test void identityRevocationBlocksOldEvidenceAndNewLogin() throws Exception {
        var p=principal();
        try (var f=new Fixture(root,p,false)) {
            assertTrue(f.bind(OLD)); var evidence=f.access.authenticate("Alice",OLD); assertNotNull(evidence);
            synchronized(f.monitor) { f.identity.set(null); }
            assertFalse(f.access.valid(evidence)); assertNull(f.access.authenticate("Alice",OLD));
            assertNull(f.access.complete(evidence,e -> { throw new AssertionError(); }));
        }
    }
    @Test void liveJournalTamperingInvalidatesEvidenceWithoutAutomaticRecovery() throws Exception {
        var p=principal();
        try (var f=new Fixture(root,p,false)) {
            assertTrue(f.bind(OLD)); var evidence=f.access.authenticate("Alice",OLD); assertNotNull(evidence);
            Path file=root.resolve("website-credentials.log"); byte[] original=Files.readAllBytes(file), tampered=original.clone();
            tampered[tampered.length-2]^=1; Files.write(file,tampered);
            assertFalse(f.access.valid(evidence)); Files.write(file,original);
            assertFalse(f.access.valid(evidence)); assertNull(f.access.authenticate("Alice",OLD));
        }
    }
    @Test void stopWaitsForOngoingPreflightAndNeverAllowsIssuerAfterStop() throws Exception {
        var p=principal(); var entered=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        try (var f=new Fixture(root,p,false); var pool=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            assertTrue(f.bind(OLD)); f.beforePrepare=() -> { entered.countDown(); await(proceed); };
            try {
                var login=pool.submit(() -> f.access.authenticate("Alice",OLD)); await(entered);
                assertThrows(IOException.class,() -> f.access.shutdownAndAwait(0,TimeUnit.MILLISECONDS));
                proceed.countDown(); assertNull(login.get(10,TimeUnit.SECONDS)); f.access.shutdownAndAwait(10,TimeUnit.SECONDS);
                assertNull(f.access.authenticate("Alice",OLD));
            } finally { proceed.countDown(); }
        }
    }
    @Test void monitorAndOwnershipChecksRejectMismatchedComponents() throws Exception {
        var p=principal();
        try (var f=new Fixture(root,p,false); var other=WebsiteCredentialJournal.createNew(root.resolve("other"))) {
            var fence=new WebsiteCredentialAccess.IdentityFence() {
                public CoreWebGateway.Principal resolve(UUID id) { return null; }
                public BooleanSupplier prepare(CoreWebGateway.Principal value) { return null; }
                public boolean current(CoreWebGateway.Principal value) { return false; }
            };
            assertThrows(IllegalArgumentException.class,() -> new WebsiteCredentialAccess(f.monitor,f.coordinator,other,fence));
            synchronized(f.monitor) {
                assertThrows(IllegalStateException.class,() -> f.access.authenticate("Alice",OLD));
                assertThrows(IllegalStateException.class,() -> f.access.valid(null));
            }
        }
    }
    @Test void closingCoordinatorInvalidatesAllEvidenceEvenIfJournalStillOpen() throws Exception {
        var p=principal();
        try (var f=new Fixture(root,p,false)) {
            assertTrue(f.bind(OLD)); var evidence=f.access.authenticate("Alice",OLD); assertNotNull(evidence);
            f.coordinator.shutdownAndAwait(10,TimeUnit.SECONDS);
            assertFalse(f.access.valid(evidence)); assertNull(f.access.authenticate("Alice",OLD));
        }
    }
    @Test void abortedAcceptedBindingRevokesExistingEvidenceButOldPasswordCanBeReauthenticated() throws Exception {
        var p=principal(); var entered=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        try (var f=new Fixture(root,p,false); var pool=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            assertTrue(f.bind(OLD)); var old=f.access.authenticate("Alice",OLD); assertNotNull(old);
            f.afterConsume=() -> { entered.countDown(); await(proceed); };
            try {
                var bind=pool.submit(() -> get(f.coordinator.bind(f.coordinator.issue(p),"Alice",NEW))); await(entered);
                f.coordinator.revokePending(p.accountId()); proceed.countDown(); assertFalse(bind.get(10,TimeUnit.SECONDS));
                assertFalse(f.access.valid(old)); var fresh=f.access.authenticate("Alice",OLD); assertNotNull(fresh); assertTrue(f.access.valid(fresh));
            } finally { proceed.countDown(); }
        }
    }
    @Test void issuerCannotAwaitItselfOrRunValidationReentrantly() throws Exception {
        var p=principal();
        try (var f=new Fixture(root,p,false)) {
            assertTrue(f.bind(OLD)); var evidence=f.access.authenticate("Alice",OLD); assertNotNull(evidence);
            assertEquals("ok",f.access.complete(evidence,e -> {
                assertThrows(IllegalStateException.class,() -> f.access.shutdownAndAwait(0,TimeUnit.SECONDS));
                assertThrows(IllegalStateException.class,() -> f.access.authenticate("Alice",OLD));
                return "ok";
            }));
            assertTrue(f.access.valid(evidence));
        }
    }

    @Test void replacingOnePasswordKeepsOtherAccountEvidenceValid() throws Exception {
        Object monitor=new Object(); var alice=principal();
        var bob=new CoreWebGateway.Principal(UUID.randomUUID(),"Bob",1,UUID.randomUUID());
        var users=java.util.Map.of(alice.accountId(),alice,bob.accountId(),bob);
        var bindingFence=new WebsiteBindingCoordinator.IdentityFence() {
            public boolean current(CoreWebGateway.Principal p) { return p.equals(users.get(p.accountId())); }
            public BooleanSupplier prepare(CoreWebGateway.Principal p) { return () -> p.equals(users.get(p.accountId())); }
        };
        var accessFence=new WebsiteCredentialAccess.IdentityFence() {
            public CoreWebGateway.Principal resolve(UUID id) { return users.get(id); }
            public BooleanSupplier prepare(CoreWebGateway.Principal p) { return () -> p.equals(users.get(p.accountId())); }
            public boolean current(CoreWebGateway.Principal p) { return p.equals(users.get(p.accountId())); }
        };
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            var binder=new WebsiteBindingCoordinator(monitor,bindingFence,journal);
            var access=new WebsiteCredentialAccess(monitor,binder,journal,accessFence);
            try {
                assertTrue(get(binder.bind(binder.issue(alice),"Alice",OLD)));
                assertTrue(get(binder.bind(binder.issue(bob),"Bob",OLD)));
                var aliceSession=access.authenticate("Alice",OLD); assertNotNull(aliceSession); assertTrue(access.valid(aliceSession));
                assertTrue(get(binder.bind(binder.issue(bob),"Bob",NEW)));
                assertTrue(access.valid(aliceSession));
                assertNotNull(access.authenticate("Alice",OLD));
            } finally { access.shutdownAndAwait(10,TimeUnit.SECONDS); binder.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
    }

    @Test void snapshotFenceRejectsOldLoginIfAnotherBindingCompletesDuringPreflight() throws Exception {
        Object monitor=new Object(); var alice=principal();
        var bob=new CoreWebGateway.Principal(UUID.randomUUID(),"Bob",1,UUID.randomUUID());
        var users=java.util.Map.of(alice.accountId(),alice,bob.accountId(),bob);
        var entered=new CountDownLatch(1); var proceed=new CountDownLatch(1); var pause=new java.util.concurrent.atomic.AtomicBoolean();
        var bindingFence=new WebsiteBindingCoordinator.IdentityFence() {
            public boolean current(CoreWebGateway.Principal p) { return p.equals(users.get(p.accountId())); }
            public BooleanSupplier prepare(CoreWebGateway.Principal p) { return () -> p.equals(users.get(p.accountId())); }
        };
        var accessFence=new WebsiteCredentialAccess.IdentityFence() {
            public CoreWebGateway.Principal resolve(UUID id) { return users.get(id); }
            public BooleanSupplier prepare(CoreWebGateway.Principal p) {
                if (pause.get()) { entered.countDown(); await(proceed); }
                return () -> p.equals(users.get(p.accountId()));
            }
            public boolean current(CoreWebGateway.Principal p) { return p.equals(users.get(p.accountId())); }
        };
        try (var journal=WebsiteCredentialJournal.createNew(root); var pool=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var binder=new WebsiteBindingCoordinator(monitor,bindingFence,journal);
            var access=new WebsiteCredentialAccess(monitor,binder,journal,accessFence);
            try {
                assertTrue(get(binder.bind(binder.issue(alice),"Alice",OLD)));
                assertTrue(get(binder.bind(binder.issue(bob),"Bob",OLD)));
                pause.set(true); var login=pool.submit(() -> access.authenticate("Alice",OLD)); await(entered);
                assertTrue(get(binder.bind(binder.issue(bob),"Bob",NEW)));
                proceed.countDown(); assertNull(login.get(10,TimeUnit.SECONDS));
                pause.set(false); assertNotNull(access.authenticate("Alice",OLD));
            } finally { proceed.countDown(); access.shutdownAndAwait(10,TimeUnit.SECONDS); binder.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
    }
    @Test void stampCapacityFailsClosedWithoutEvictingExistingEvidence() throws Exception {
        var p=principal();
        try (var f=new Fixture(root,p,false)) {
            assertTrue(f.bind(OLD)); var evidence=f.access.authenticate("Alice",OLD); assertNotNull(evidence);
            synchronized(f.monitor) {
                Object snapshot=f.coordinator.snapshotStamp();
                for (int i=0;i<9_999;i++) assertNotNull(f.coordinator.credentialStampAfterSnapshot(UUID.randomUUID(),snapshot));
                assertNull(f.coordinator.credentialStampAfterSnapshot(UUID.randomUUID(),snapshot));
            }
            assertTrue(f.access.valid(evidence));
            // A tracked identity can still rebind; an untracked one cannot displace its stamp.
            assertTrue(f.bind(NEW));
            var other=principal(); synchronized(f.monitor) { f.identity.set(other); }
            var code=f.coordinator.issue(other); assertNotNull(code);
            assertFalse(get(f.coordinator.bind(code,"Alice",OLD)));
            assertFalse(Files.exists(root.resolve("website-write.pending")));
        }
    }

    @Test void preparedCredentialProofIsSingleUseAndRequiresCoreMonitor() throws Exception {
        var p=principal();
        try (var f=new Fixture(root,p,false)) {
            assertTrue(f.bind(OLD)); var evidence=f.access.authenticate("Alice",OLD); assertNotNull(evidence);
            var proof=f.access.prepareCompletion(evidence); assertNotNull(proof);
            assertFalse(proof.toString().contains(OLD));
            assertThrows(IllegalStateException.class,() -> f.access.reservePrepared(proof));
            synchronized(f.monitor) {
                assertTrue(f.access.reservePrepared(proof)); assertFalse(f.access.reservePrepared(proof));
                assertThrows(IllegalStateException.class,() -> f.access.prepareCompletion(evidence));
            }
        }
    }
    @Test void preparedCredentialProofRejectsReplacementIdentityChangeAndClose() throws Exception {
        var p=principal();
        try (var f=new Fixture(root,p,false)) {
            assertTrue(f.bind(OLD)); var evidence=f.access.authenticate("Alice",OLD); assertNotNull(evidence);
            var replacement=f.access.prepareCompletion(evidence); assertNotNull(replacement);
            assertTrue(f.bind(NEW));
            synchronized(f.monitor) { assertFalse(f.access.reservePrepared(replacement)); }
            var fresh=f.access.authenticate("Alice",NEW); assertNotNull(fresh);
            var identityChange=f.access.prepareCompletion(fresh); assertNotNull(identityChange);
            synchronized(f.monitor) { f.identity.set(null); assertFalse(f.access.reservePrepared(identityChange)); f.identity.set(p); }
            var closing=f.access.prepareCompletion(fresh); assertNotNull(closing);
            f.access.shutdownAndAwait(10,TimeUnit.SECONDS);
            synchronized(f.monitor) { assertFalse(f.access.reservePrepared(closing)); }
        }
    }

}
