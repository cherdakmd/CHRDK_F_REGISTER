package ru.cherdakmd.chrdkregister;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.time.Duration;
import java.util.logging.Logger;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Disposable RegistrationStore, mocked Player, production-source coordinator, journal and writer. This is NOT
 * a plugin or HTTP integration and intentionally uses the old Core identity
 * check, which is experimental and does not solve cross-store atomicity. Do not deploy.
 */
class WebsiteBindingCoreIntegrationTest {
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
    private static WebsiteBindingCoordinator.IdentityFence syntheticFence(RegistrationStore store,CoreWebGateway.Principal principal,AtomicBoolean active) {
        return new WebsiteBindingCoordinator.IdentityFence() {
            public boolean current(CoreWebGateway.Principal p) {
                assertTrue(Thread.holdsLock(store)); return active.get() && principal.equals(p);
            }
            public BooleanSupplier prepare(CoreWebGateway.Principal p) {
                assertFalse(Thread.holdsLock(store));
                var identity=new RegistrationStore.ExperimentalAppealIdentity(p.accountId(),p.playerName(),p.revision(),p.epoch());
                var proof=store.prepareExperimentalFastIdentity(identity,() -> assertFalse(Thread.holdsLock(store)));
                return proof==null ? null : () -> store.consumeExperimentalFastIdentity(proof);
            }
        };
    }
    private static boolean get(java.util.concurrent.CompletionStage<Boolean> stage) throws Exception {
        return stage.toCompletableFuture().get(10,TimeUnit.SECONDS);
    }
    @Test void gameIdentityCodeBindsSeparatePasswordAndPersistsAcrossRestart() throws Exception {
        UUID gameId=UUID.randomUUID(); var store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",gameId,"synthetic-game-password","",1_800_000_000_000L)); store.flushBlocking();
        UUID siteId;
        try (var checkpoint=store.provisionWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.provision(store,root.resolve("replay"));
             var journal=WebsiteCredentialJournal.createNew(root.resolve("website"))) {
            var p=gameIdentity(store,gameId); siteId=p.accountId(); assertNotEquals(gameId,siteId);
            var site=new WebsiteBindingCoordinator(store,syntheticFence(store,p,new AtomicBoolean(true)),journal);
            try {
                String code=site.issue(p); assertNotNull(code);
                assertTrue(get(site.bind(code,"Alice","synthetic-site-password")));
                assertFalse(get(site.bind(code,"Alice","synthetic-site-password")));
                assertEquals(siteId,journal.snapshot().get("alice").accountId());
                assertTrue(WebsitePasswordHasher.verify("synthetic-site-password",journal.snapshot().get("alice").hash()));
                assertFalse(WebsitePasswordHasher.verify("synthetic-game-password",journal.snapshot().get("alice").hash()));
            } finally { site.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
        var reopened=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        try (var checkpoint=reopened.openWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.openRequired(reopened,root.resolve("replay"));
             var journal=WebsiteCredentialJournal.openExisting(root.resolve("website"))) {
            var identity=reopened.experimentalAppealIdentityForBoundId(siteId); assertNotNull(identity);
            assertEquals(identity.accountId(),journal.snapshot().get("alice").accountId());
            assertTrue(WebsitePasswordHasher.verify("synthetic-site-password",journal.snapshot().get("alice").hash()));
        }
    }
    @Test void coreResetBeforeReservationMakesBindingFailAndRequiresRecovery() throws Exception {
        UUID gameId=UUID.randomUUID(); var store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",gameId,"synthetic-game-password","",1_800_000_000_000L)); store.flushBlocking();
        var appended=new CountDownLatch(1); var proceed=new CountDownLatch(1); var active=new AtomicBoolean(true);
        try (var checkpoint=store.provisionWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.provision(store,root.resolve("replay"));
             var journal=WebsiteCredentialJournal.createNew(root.resolve("website"))) {
            var p=gameIdentity(store,gameId);
            var writer=new WebsiteCredentialWriter(store,journal,() -> { },() -> { appended.countDown(); await(proceed); });
            var site=new WebsiteBindingCoordinator(store,syntheticFence(store,p,active),
                    new ExperimentalWebLoginCodes(5,Duration.ofMinutes(1)),writer,() -> { });
            try {
                String code=site.issue(p); var result=site.bind(code,"Alice","synthetic-site-password");
                await(appended); synchronized(store) { assertTrue(store.resetPassword("Alice")); active.set(false); }
                proceed.countDown(); assertFalse(get(result));
                assertFalse(get(site.bind(code,"Alice","synthetic-site-password")));
                assertThrows(java.io.IOException.class,journal::snapshot);
            } finally { proceed.countDown(); site.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
        assertThrows(java.io.IOException.class,() -> WebsiteCredentialJournal.openExisting(root.resolve("website")));
    }
    @Test void resetAfterReservationCannotBeDescribedAsAnUndoneWrite() throws Exception {
        UUID gameId=UUID.randomUUID(); var store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",gameId,"synthetic-game-password","",1_800_000_000_000L)); store.flushBlocking();
        var reserved=new CountDownLatch(1); var proceed=new CountDownLatch(1); var active=new AtomicBoolean(true); UUID siteId;
        try (var checkpoint=store.provisionWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.provision(store,root.resolve("replay"));
             var journal=WebsiteCredentialJournal.createNew(root.resolve("website"))) {
            var p=gameIdentity(store,gameId); siteId=p.accountId();
            var writer=new WebsiteCredentialWriter(store,journal,() -> { },() -> { },() -> { reserved.countDown(); await(proceed); });
            var site=new WebsiteBindingCoordinator(store,syntheticFence(store,p,active),
                    new ExperimentalWebLoginCodes(5,Duration.ofMinutes(1)),writer,() -> { });
            try {
                var result=site.bind(site.issue(p),"Alice","synthetic-site-password"); await(reserved);
                synchronized(store) { assertTrue(store.resetPassword("Alice")); active.set(false); }
                proceed.countDown(); assertFalse(get(result)); assertFalse(valid(store,p));
                assertNotNull(journal.snapshot().get("alice")); store.flushBlocking();
            } finally { proceed.countDown(); site.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
        var reopened=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        try (var checkpoint=reopened.openWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.openRequired(reopened,root.resolve("replay"));
             var journal=WebsiteCredentialJournal.openExisting(root.resolve("website"))) {
            assertNull(reopened.experimentalAppealIdentityForBoundId(siteId)); assertNotNull(journal.snapshot().get("alice"));
        }
    }
}
