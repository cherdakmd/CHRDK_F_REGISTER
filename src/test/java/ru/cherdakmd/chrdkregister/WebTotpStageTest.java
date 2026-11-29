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

class WebTotpStageTest {
    @TempDir Path dir;
    private static final String SECRET = "JBSWY3DPEHPK3PXP";
    private static final long NOW = 1_800_000_000_000L;
    private RegistrationStore enrolled() {
        var store = new RegistrationStore(dir, Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice", UUID.randomUUID(), "secret", "", NOW));
        assertTrue(store.enableTotp("Alice", SECRET, TotpService.getTimeStep(NOW)-1, NOW));
        return store;
    }
    @Test void requiresPasswordAndEnrolledFactorAndRejectsReplay() {
        var store = enrolled(); String code = TotpService.generateCode(SECRET, NOW);
        assertFalse(store.checkWebPasswordAndTotp("Alice", "wrong", code, NOW, 0));
        assertFalse(store.checkWebPasswordAndTotp("Alice", "secret", null, NOW, 0));
        assertFalse(store.checkWebPasswordAndTotp("Alice", "secret", "bad", NOW, 0));
        assertFalse(store.checkWebPasswordAndTotp("Alice", "secret", code, NOW, -1));
        assertTrue(store.checkWebPasswordAndTotp("Alice", "secret", code, NOW, 0));
        assertFalse(store.checkWebPasswordAndTotp("Alice", "secret", code, NOW, 0));
        assertFalse(store.verifyTotp("Alice", code, NOW, 0));
        assertEquals(0, store.sessionCount("Alice"));
    }
    @Test void gameConsumesCodeBeforeWebStageFinishes() throws Exception {
        var store = enrolled(); String code = TotpService.generateCode(SECRET, NOW);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var started = new CountDownLatch(1); var finish = new CountDownLatch(1);
            var future = executor.submit(() -> store.checkWebPasswordAndTotp("Alice", "secret", code, NOW, 0, (password, hash) -> {
                started.countDown();
                try { return finish.await(5, TimeUnit.SECONDS) && PasswordHasher.verify(password, hash); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            }));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(store.verifyTotp("Alice", code, NOW, 0));
            finish.countDown(); assertFalse(future.get(5, TimeUnit.SECONDS));
        }
    }
    @Test void twoConcurrentWebAttemptsCannotBothConsumeSameCode() throws Exception {
        var store = enrolled(); String code = TotpService.generateCode(SECRET, NOW);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var started = new CountDownLatch(2); var finish = new CountDownLatch(1);
            java.util.function.BiPredicate<String,String> verifier = (password, hash) -> {
                started.countDown();
                try { return finish.await(5, TimeUnit.SECONDS) && PasswordHasher.verify(password, hash); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            };
            var a = executor.submit(() -> store.checkWebPasswordAndTotp("Alice", "secret", code, NOW, 0, verifier));
            var b = executor.submit(() -> store.checkWebPasswordAndTotp("Alice", "secret", code, NOW, 0, verifier));
            assertTrue(started.await(5, TimeUnit.SECONDS)); finish.countDown();
            assertNotEquals(a.get(5, TimeUnit.SECONDS), b.get(5, TimeUnit.SECONDS));
        }
    }
    @Test void staleFactorConfigurationCannotPassEvenWhenRestored() throws Exception {
        var store = enrolled(); String code = TotpService.generateCode(SECRET, NOW);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var started = new CountDownLatch(1); var finish = new CountDownLatch(1);
            var result = executor.submit(() -> store.checkWebPasswordAndTotp("Alice", "secret", code, NOW, 0, (password, hash) -> {
                started.countDown();
                try { return finish.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            }));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(store.disableTotp("Alice")); assertTrue(store.enableTotp("Alice", SECRET, TotpService.getTimeStep(NOW)-1, NOW));
            finish.countDown(); assertFalse(result.get(5, TimeUnit.SECONDS));
        }
    }
    @Test void unenrolledAccountDoesNotRequireTotpButRejectsUnexpectedCode() {
        var store = new RegistrationStore(dir, Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice", UUID.randomUUID(), "secret", "", NOW));
        assertTrue(store.checkWebPasswordAndTotp("Alice", "secret", null, NOW, 0));
        assertFalse(store.checkWebPasswordAndTotp("Alice", "secret", "123456", NOW, 0));
        assertFalse(store.checkWebPasswordAndTotp("Alice", "secret", " ".repeat(33), NOW, 0));
    }
}
