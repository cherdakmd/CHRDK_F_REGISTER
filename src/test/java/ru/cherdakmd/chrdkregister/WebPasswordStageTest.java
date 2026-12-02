package ru.cherdakmd.chrdkregister;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WebPasswordStageTest {
    @TempDir Path dir;
    private RegistrationStore store() { return new RegistrationStore(dir, Logger.getAnonymousLogger()); }

    @Test void passwordStageDoesNotCreateGameSessionOrAuthenticate() throws Exception {
        var store = store(); UUID id = UUID.randomUUID();
        assertTrue(store.registerPassword("Alice", id, "secret", "", 100));
        assertTrue(store.checkWebPasswordStage("alice", "secret"));
        assertFalse(store.checkWebPasswordStage("alice", "wrong"));
        assertFalse(store.checkWebPasswordStage("nobody", "secret"));
        assertFalse(store.checkWebPasswordStage("nobody", "not-a-real-password"));
        assertEquals(0, store.sessionCount("Alice"));
        assertFalse(store.checkWebPasswordStage("bad name", "secret"));
        assertFalse(store.checkWebPasswordStage("Alice", "x".repeat(1025)));
        store.setLoginFrozen("Alice", true, 200);
        assertFalse(store.checkWebPasswordStage("Alice", "secret"));
        assertTrue(store.registerPassword("NoUuid", null, "secret", "", 100));
        assertFalse(store.checkWebPasswordStage("NoUuid", "secret"));
        store.setLoginFrozen("Alice", false, 201);
        store.flushBlocking();
        assertFalse(java.nio.file.Files.readString(dir.resolve("data.json")).contains("webSecurityRevision"));
        assertTrue(store().checkWebPasswordStage("Alice", "secret"));
    }
    @Test void passwordStageDoesNotConsumeOrDisableTheGameTotpFactor() {
        // This is only a password stage, not an authorization or an HTTP endpoint.
        var store=store(); long now=1_800_000_000_000L; String secret="JBSWY3DPEHPK3PXP";
        assertTrue(store.registerPassword("Alice",UUID.randomUUID(),"secret","",now));
        assertTrue(store.enableTotp("Alice",secret,TotpService.getTimeStep(now)-1,now));
        assertTrue(store.checkWebPasswordStage("Alice","secret"));
        assertFalse(store.checkWebPasswordStage("Alice","wrong"));
        assertTrue(store.isTotpEnabled("Alice"));
        assertFalse(store.verifyTotp("Alice","invalid",now,0));
        String gameCode=TotpService.generateCode(secret,now);
        assertTrue(store.verifyTotp("Alice",gameCode,now,0),"Password stage must not consume the game code");
        assertFalse(store.verifyTotp("Alice",gameCode,now,0),"Game replay protection remains in effect");
        assertEquals(0,store.sessionCount("Alice"),"Password stage must not create a game session");
    }
    @Test void changedPasswordDuringHashRejectsOldResultAndDoesNotBlockOtherStoreWork() throws Exception {
        var store = store(); store.registerPassword("Alice", UUID.randomUUID(), "old", "", 100);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var started = new CountDownLatch(1); var finish = new CountDownLatch(1);
            var result = executor.submit(() -> store.checkWebPasswordStage("Alice", "old", (password, hash) -> {
                started.countDown();
                try { return finish.await(5, TimeUnit.SECONDS) && PasswordHasher.verify(password, hash); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            }));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(store.changePassword("Alice", "old", "new"));
            finish.countDown(); assertFalse(result.get(5, TimeUnit.SECONDS));
            assertTrue(store.checkWebPasswordStage("Alice", "new"));
        }
    }
    @Test void freezeAndUnfreezeDuringHashStillInvalidatesStaleResult() throws Exception {
        var store = store(); store.registerPassword("Alice", UUID.randomUUID(), "old", "", 100);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var started = new CountDownLatch(1); var finish = new CountDownLatch(1);
            var result = executor.submit(() -> store.checkWebPasswordStage("Alice", "old", (password, hash) -> {
                started.countDown();
                try { return finish.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            }));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(store.setLoginFrozen("Alice", true, 200));
            assertTrue(store.setLoginFrozen("Alice", false, 201));
            finish.countDown(); assertFalse(result.get(5, TimeUnit.SECONDS));
        }
    }
    @Test void factorAndIdentityChangesInvalidateStalePasswordStage() throws Exception {
        var store = store(); store.registerPassword("Alice", UUID.randomUUID(), "old", "", 100);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var started = new CountDownLatch(1); var finish = new CountDownLatch(1);
            var result = executor.submit(() -> store.checkWebPasswordStage("Alice", "old", (password, hash) -> {
                started.countDown();
                try { return finish.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            }));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(store.enableTotp("Alice", "JBSWY3DPEHPK3PXP", 1, 200));
            assertTrue(store.disableTotp("Alice"));
            store.recordPlayerSeen(UUID.randomUUID(), "Alice");
            finish.countDown(); assertFalse(result.get(5, TimeUnit.SECONDS));
        }
    }
    @Test void limitsHashWorkAndReleasesSlotOnError() throws Exception {
        var store = store(); store.registerPassword("Alice", UUID.randomUUID(), "old", "", 100);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var started = new CountDownLatch(2); var finish = new CountDownLatch(1);
            java.util.function.BiPredicate<String, String> wait = (password, hash) -> {
                started.countDown();
                try { return finish.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            };
            var first = executor.submit(() -> store.checkWebPasswordStage("Alice", "old", wait));
            var second = executor.submit(() -> store.checkWebPasswordStage("Alice", "old", wait));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertFalse(store.checkWebPasswordStage("Alice", "old", (password, hash) -> { fail("No slot should be available"); return true; }));
            finish.countDown(); assertTrue(first.get(5, TimeUnit.SECONDS)); assertTrue(second.get(5, TimeUnit.SECONDS));
            assertFalse(store.checkWebPasswordStage("Alice", "old", (password, hash) -> { throw new IllegalStateException(); }));
            assertTrue(store.checkWebPasswordStage("Alice", "old"));
        }
    }
}
