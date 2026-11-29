package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TotpReplayGuardIntegrationTest {
    @TempDir Path root;
    private static final String SECRET="JBSWY3DPEHPK3PXP";
    private static final long NOW=1_800_000_000_000L;
    private final UUID alice=UUID.randomUUID();
    private RegistrationStore store() { return new RegistrationStore(root.resolve("core"), Logger.getAnonymousLogger()); }
    private RegistrationStore enrolled() {
        var s=store();
        assertTrue(s.registerPassword("Alice", alice, "secret", "", NOW));
        assertTrue(s.enableTotp("Alice", SECRET, TotpService.getTimeStep(NOW)-1, NOW));
        return s;
    }
    @Test void refusesIncompleteMigrationThenAllowsSeededJournal() throws Exception {
        var store=enrolled();
        try (var journal=TotpReplayJournal.createNew(root.resolve("journal"))) {
            assertThrows(IOException.class, () -> store.installExperimentalTotpReplayGuard(journal));
            assertTrue(journal.advance(alice, TotpService.getTimeStep(NOW)-1));
            store.installExperimentalTotpReplayGuard(journal);
            assertTrue(store.verifyTotp("Alice", TotpService.generateCode(SECRET,NOW), NOW, 0));
            assertEquals(TotpService.getTimeStep(NOW), journal.lastUsed(alice));
        }
    }
    @Test void journalAheadOfRestoredCoreDataStillRejectsUsedCode() throws Exception {
        var store=enrolled(); var core=root.resolve("core");
        byte[] original=Files.readAllBytes(core.resolve("data.json"));
        byte[] integrity=Files.readAllBytes(core.resolve("data.json.sha256"));
        var location=root.resolve("journal"); String code=TotpService.generateCode(SECRET,NOW);
        try (var journal=TotpReplayJournal.createNew(location)) {
            assertTrue(journal.advance(alice, TotpService.getTimeStep(NOW)-1));
            store.installExperimentalTotpReplayGuard(journal);
            assertTrue(store.checkWebPasswordAndTotp("Alice", "secret", code, NOW, 0));
        }
        // Simulates a crash before the Core snapshot was updated, while the journal was synced.
        Files.write(core.resolve("data.json"),original); Files.write(core.resolve("data.json.sha256"),integrity);
        var restarted=store();
        try (var journal=TotpReplayJournal.openExisting(location)) {
            restarted.installExperimentalTotpReplayGuard(journal);
            assertFalse(restarted.verifyTotp("Alice", code, NOW, 0));
            assertFalse(restarted.checkWebPasswordAndTotp("Alice", "secret", code, NOW, 0));
            long next=NOW+30_000;
            assertTrue(restarted.verifyTotp("Alice", TotpService.generateCode(SECRET,next), next, 0));
        }
    }
    @Test void webAndGameCompeteForSameDurableStep() throws Exception {
        var store=enrolled(); String code=TotpService.generateCode(SECRET,NOW);
        try (var journal=TotpReplayJournal.createNew(root.resolve("journal")); var executor=Executors.newFixedThreadPool(2)) {
            assertTrue(journal.advance(alice, TotpService.getTimeStep(NOW)-1));
            store.installExperimentalTotpReplayGuard(journal);
            var start=new CountDownLatch(1);
            var game=executor.submit(() -> { start.await(); return store.verifyTotp("Alice",code,NOW,0); });
            var web=executor.submit(() -> { start.await(); return store.checkWebPasswordAndTotp("Alice","secret",code,NOW,0); });
            start.countDown();
            assertNotEquals(game.get(5,TimeUnit.SECONDS),web.get(5,TimeUnit.SECONDS));
            assertEquals(TotpService.getTimeStep(NOW),journal.lastUsed(alice));
        }
    }
    @Test void failedJournalWriteDoesNotEnableFactorAndFailsClosed() throws Exception {
        var store=store(); assertTrue(store.registerPassword("Alice",alice,"secret","",NOW));
        try (var journal=new TotpReplayJournal(root.resolve("journal"),true,1024,(channel, buffer) -> {
            channel.write(ByteBuffer.wrap(new byte[]{'x'})); throw new IOException("failure");
        })) {
            store.installExperimentalTotpReplayGuard(journal);
            assertFalse(store.enableTotp("Alice", SECRET, TotpService.getTimeStep(NOW), NOW));
            assertFalse(store.isTotpEnabled("Alice"));
            assertFalse(store.enableTotp("Alice", SECRET, TotpService.getTimeStep(NOW)+1, NOW));
        }
    }
    @Test void changingIdentityOrSharingUuidCannotBypassReplayJournal() throws Exception {
        var store=enrolled();
        try (var journal=TotpReplayJournal.createNew(root.resolve("journal"))) {
            assertTrue(journal.advance(alice, TotpService.getTimeStep(NOW)-1));
            store.installExperimentalTotpReplayGuard(journal);
            assertTrue(store.registerPassword("Bob",alice,"secret","",NOW));
            assertFalse(store.enableTotp("Bob",SECRET,TotpService.getTimeStep(NOW),NOW));
            // Any mismatch poisons the guard: neither account can silently fall back.
            assertFalse(store.verifyTotp("Alice",TotpService.generateCode(SECRET,NOW),NOW,0));
        }
    }
}
