package ru.cherdakmd.chrdkregister;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Disposable RegistrationStore, mocked Player, isolated journal. This is NOT
 * a plugin or HTTP integration and intentionally uses the old Core identity
 * check, which does filesystem I/O under the store monitor. Do not deploy.
 */
class ExperimentalWebsiteCoreWriteIntegrationTest {
    @TempDir Path root;
    private static void await(CountDownLatch latch) {
        try { if (!latch.await(10,TimeUnit.SECONDS)) throw new AssertionError("test timed out"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    private static CoreWebGateway.Principal principal(RegistrationStore.ExperimentalAppealIdentity i) {
        return i==null ? null : new CoreWebGateway.Principal(i.accountId(),i.playerName(),i.securityRevision(),i.epoch());
    }
    private static boolean valid(RegistrationStore store,CoreWebGateway.Principal p) {
        return p!=null && store.experimentalAppealIdentityValid(new RegistrationStore.ExperimentalAppealIdentity(
                p.accountId(),p.playerName(),p.revision(),p.epoch()));
    }
    private static CoreWebGateway.Principal gameIdentity(RegistrationStore store,UUID id) {
        var player=mock(Player.class); when(player.getName()).thenReturn("Alice");
        when(player.getUniqueId()).thenReturn(id); when(player.isOnline()).thenReturn(true);
        var access=mock(AccessManager.class); when(access.getStage(player)).thenReturn(AccessManager.PlayerStage.AUTHENTICATED);
        var game=new ExperimentalGameBindings(store,new ExperimentalProfileBindings()); game.join(player);
        synchronized(store) {
            assertTrue(store.verifyPassword("Alice","synthetic-game-password"));
            game.passwordVerified(player);
        }
        game.completed(player);
        var result=new ExperimentalGameWebsiteBinding(store,access,game).principalFor(player);
        assertNotNull(result); return result;
    }
    @Test void storedPasswordCanBeLoadedThenGameResetRevokesEvidence() throws Exception {
        UUID gameId=UUID.randomUUID(); var store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",gameId,"synthetic-game-password","",1_800_000_000_000L)); store.flushBlocking();
        try (var checkpoint=store.provisionWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.provision(store,root.resolve("replay"));
             var journal=ExperimentalWebsiteCredentialJournal.createNew(root.resolve("website"))) {
            var p=gameIdentity(store,gameId); String hash=WebsitePasswordHasher.hash("synthetic-site-password");
            var writer=new ExperimentalWebsiteCredentialWriter(store,journal);
            try {
                var result=writer.tryWriteChecked(p.accountId(),p.playerName(),hash,() -> valid(store,p));
                assertNotNull(result); result.toCompletableFuture().get(10,TimeUnit.SECONDS);
            } finally { writer.shutdownAndAwait(10,TimeUnit.SECONDS); }
            try (var site=new ExperimentalSeparateWebsiteCredentials(store,q -> valid(store,q),journal,
                    id -> principal(store.experimentalAppealIdentityForBoundId(id)))) {
                var evidence=site.authenticate("Alice","synthetic-site-password"); assertNotNull(evidence);
                assertTrue(store.resetPassword("Alice"));
                assertFalse(site.valid(evidence)); assertNull(site.authenticate("Alice","synthetic-site-password"));
            }
        }
    }
    @Test void gameResetBeforeReservationKeepsJournalClosedAfterRestart() throws Exception {
        UUID gameId=UUID.randomUUID(); var store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",gameId,"synthetic-game-password","",1_800_000_000_000L)); store.flushBlocking();
        var appended=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        try (var checkpoint=store.provisionWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.provision(store,root.resolve("replay"));
             var journal=ExperimentalWebsiteCredentialJournal.createNew(root.resolve("website"))) {
            var p=gameIdentity(store,gameId); String hash=WebsitePasswordHasher.hash("synthetic-site-password");
            var writer=new ExperimentalWebsiteCredentialWriter(store,journal,() -> { },() -> { appended.countDown(); await(proceed); });
            try {
                var result=writer.tryWriteChecked(p.accountId(),p.playerName(),hash,() -> valid(store,p));
                assertNotNull(result); await(appended);
                assertTrue(store.resetPassword("Alice")); proceed.countDown();
                assertThrows(ExecutionException.class,() -> result.toCompletableFuture().get(10,TimeUnit.SECONDS));
                assertThrows(java.io.IOException.class,journal::snapshot);
                assertTrue(Files.exists(root.resolve("website/website-write.pending")));
            } finally { proceed.countDown(); writer.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
        assertThrows(java.io.IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(root.resolve("website")));
    }
    @Test void gameResetAfterReservationCannotLoadOldIdentity() throws Exception {
        UUID gameId=UUID.randomUUID(); var store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",gameId,"synthetic-game-password","",1_800_000_000_000L)); store.flushBlocking();
        var reserved=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        try (var checkpoint=store.provisionWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.provision(store,root.resolve("replay"));
             var journal=ExperimentalWebsiteCredentialJournal.createNew(root.resolve("website"))) {
            var p=gameIdentity(store,gameId); String hash=WebsitePasswordHasher.hash("synthetic-site-password");
            var writer=new ExperimentalWebsiteCredentialWriter(store,journal,() -> { },() -> { },() -> { reserved.countDown(); await(proceed); });
            try {
                var result=writer.tryWriteChecked(p.accountId(),p.playerName(),hash,() -> valid(store,p));
                assertNotNull(result); await(reserved); assertTrue(store.resetPassword("Alice"));
                proceed.countDown(); result.toCompletableFuture().get(10,TimeUnit.SECONDS);
                assertFalse(valid(store,p));
                assertThrows(java.io.IOException.class,() -> new ExperimentalSeparateWebsiteCredentials(store,q -> valid(store,q),journal,
                        id -> principal(store.experimentalAppealIdentityForBoundId(id))));
                store.flushBlocking();
            } finally { proceed.countDown(); writer.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
        var reopened=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        try (var checkpoint=reopened.openWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.openRequired(reopened,root.resolve("replay"));
             var journal=ExperimentalWebsiteCredentialJournal.openExisting(root.resolve("website"))) {
            assertThrows(java.io.IOException.class,() -> new ExperimentalSeparateWebsiteCredentials(reopened,q -> valid(reopened,q),journal,
                    id -> principal(reopened.experimentalAppealIdentityForBoundId(id))));
        }
    }
    @Test void offLockPreflightAndWriterRejectResetBeforeInMemoryReservation() throws Exception {
        UUID gameId=UUID.randomUUID(); var store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",gameId,"synthetic-game-password","",1_800_000_000_000L)); store.flushBlocking();
        var appended=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        try (var checkpoint=store.provisionWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.provision(store,root.resolve("replay"));
             var journal=ExperimentalWebsiteCredentialJournal.createNew(root.resolve("website"))) {
            var p=gameIdentity(store,gameId);
            var identity=new RegistrationStore.ExperimentalAppealIdentity(p.accountId(),p.playerName(),p.revision(),p.epoch());
            var proof=store.prepareExperimentalFastIdentity(identity,() -> assertFalse(Thread.holdsLock(store))); assertNotNull(proof);
            String hash=WebsitePasswordHasher.hash("synthetic-site-password");
            var writer=new ExperimentalWebsiteCredentialWriter(store,journal,() -> { },() -> { appended.countDown(); await(proceed); });
            try {
                var result=writer.tryWriteChecked(p.accountId(),p.playerName(),hash,() -> store.consumeExperimentalFastIdentity(proof));
                assertNotNull(result); await(appended); assertTrue(store.resetPassword("Alice")); proceed.countDown();
                assertThrows(ExecutionException.class,() -> result.toCompletableFuture().get(10,TimeUnit.SECONDS));
                assertThrows(java.io.IOException.class,journal::snapshot);
            } finally { proceed.countDown(); writer.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
        assertThrows(java.io.IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(root.resolve("website")));
    }

}
