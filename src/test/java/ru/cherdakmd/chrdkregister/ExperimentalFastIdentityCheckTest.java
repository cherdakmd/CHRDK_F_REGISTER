package ru.cherdakmd.chrdkregister;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Disposable Core files only; these checks are NOT production authorization. */
class ExperimentalFastIdentityCheckTest {
    @TempDir Path root;
    private static void await(CountDownLatch latch) {
        try { if (!latch.await(10,TimeUnit.SECONDS)) throw new AssertionError("test timed out"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    private RegistrationStore registered() {
        var store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",UUID.randomUUID(),"synthetic-game-password","",1_800_000_000_000L));
        store.flushBlocking(); return store;
    }
    private static RegistrationStore.ExperimentalAppealIdentity identity(RegistrationStore store) {
        var result=store.consumeExperimentalWebsitePasswordProof(store.createExperimentalWebsitePasswordProof("Alice","synthetic-game-password"));
        assertNotNull(result); return result;
    }
    @Test void splitCheckRequiresMonitorAndIsSingleUse() throws Exception {
        var store=registered();
        try (var checkpoint=store.provisionWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.provision(store,root.resolve("replay"))) {
            var id=identity(store);
            var proof=store.prepareExperimentalFastIdentity(id,() -> assertFalse(Thread.holdsLock(store)));
            assertNotNull(proof); assertFalse(proof.toString().contains(id.accountId().toString()));
            assertThrows(IllegalStateException.class,() -> store.consumeExperimentalFastIdentity(proof));
            synchronized(store) { assertTrue(store.consumeExperimentalFastIdentity(proof)); assertFalse(store.consumeExperimentalFastIdentity(proof)); }
            synchronized(store) { assertThrows(IllegalStateException.class,() -> store.prepareExperimentalFastIdentity(id,() -> { })); }
        }
    }
    @Test void slowPreflightDoesNotHoldCoreAndResetDuringItInvalidatesProof() throws Exception {
        var store=registered(); var waiting=new CountDownLatch(1); var proceed=new CountDownLatch(1);
        try (var checkpoint=store.provisionWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.provision(store,root.resolve("replay"));
             var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var id=identity(store);
            var pending=pool.submit(() -> store.prepareExperimentalFastIdentity(id,() -> { waiting.countDown(); await(proceed); }));
            try {
                await(waiting);
                var reset=pool.submit(() -> store.resetPassword("Alice"));
                assertTrue(reset.get(10,TimeUnit.SECONDS));
                proceed.countDown(); assertNull(pending.get(10,TimeUnit.SECONDS));
            } finally { proceed.countDown(); }
        }
    }
    @Test void resetOrClosedCheckpointBetweenStagesRejectsProof() throws Exception {
        var store=registered();
        try (var checkpoint=store.provisionWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.provision(store,root.resolve("replay"))) {
            var id=identity(store); var stale=store.prepareExperimentalFastIdentity(id,() -> { }); assertNotNull(stale);
            assertTrue(store.resetPassword("Alice"));
            synchronized(store) { assertFalse(store.consumeExperimentalFastIdentity(stale)); }
        }
        var second=new RegistrationStore(root.resolve("other"),Logger.getAnonymousLogger());
        assertTrue(second.registerPassword("Alice",UUID.randomUUID(),"synthetic-game-password","",1_800_000_000_000L)); second.flushBlocking();
        try (var checkpoint=second.provisionWebSecurityState(root.resolve("other-checkpoint"));
             var replay=TotpReplayBootstrap.provision(second,root.resolve("other-replay"))) {
            var proof=second.prepareExperimentalFastIdentity(identity(second),() -> { }); assertNotNull(proof);
            checkpoint.close();
            synchronized(second) { assertFalse(second.consumeExperimentalFastIdentity(proof)); }
        }
    }
    @Test void missingSnapshotDuringPreflightIsDenied() throws Exception {
        var store=registered();
        try (var checkpoint=store.provisionWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.provision(store,root.resolve("replay"))) {
            var id=identity(store);
            var result=store.prepareExperimentalFastIdentity(id,() -> {
                try { Files.delete(root.resolve("core/data.json.sha256")); }
                catch (java.io.IOException e) { throw new AssertionError(e); }
            });
            assertNull(result);
        }
    }
}
