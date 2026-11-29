package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TotpReplayBootstrapTest {
    @TempDir Path root;
    private static final long NOW=1_800_000_000_000L;
    private static final String SECRET="JBSWY3DPEHPK3PXP";
    private final UUID id=UUID.randomUUID();
    private RegistrationStore store() { return new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger()); }
    private RegistrationStore enrolled() {
        var store=store(); assertTrue(store.registerPassword("Alice",id,"secret","",NOW));
        assertTrue(store.enableTotp("Alice",SECRET,TotpService.getTimeStep(NOW)-1,NOW)); return store;
    }
    @Test void importsExistingStepsAndReopensAsRequired() throws Exception {
        var store=enrolled(); Path directory=root.resolve("journal");
        try (var guard=TotpReplayBootstrap.provision(store,directory)) {
            assertTrue(Files.exists(directory.resolve("totp-replay.ready")));
            String current=TotpService.generateCode(SECRET,NOW);
            assertFalse(store.verifyTotp("Alice",TotpService.generateCode(SECRET,NOW-30_000),NOW-30_000,0));
            assertTrue(store.checkWebPasswordAndTotp("Alice","secret",current,NOW,0));
        }
        var restarted=store();
        try (var guard=TotpReplayBootstrap.openRequired(restarted,directory)) {
            assertFalse(restarted.verifyTotp("Alice",TotpService.generateCode(SECRET,NOW),NOW,0));
            assertTrue(restarted.verifyTotp("Alice",TotpService.generateCode(SECRET,NOW+30_000),NOW+30_000,0));
        }
        assertFalse(restarted.verifyTotp("Alice",TotpService.generateCode(SECRET,NOW+60_000),NOW+60_000,0));
    }
    @Test void interruptedMigrationNeverCreatesOrAcceptsReadyState() throws Exception {
        var store=enrolled(); var directory=root.resolve("journal");
        try (var incomplete=TotpReplayJournal.createNew(directory)) { /* crash before import and marker */ }
        assertThrows(IOException.class, () -> TotpReplayBootstrap.openRequired(store,directory));
        assertThrows(IOException.class, () -> TotpReplayBootstrap.provision(store,directory));
        assertTrue(Files.exists(directory.resolve("totp-replay.log")));
        assertFalse(Files.exists(directory.resolve("totp-replay.ready")));
    }
    @Test void missingOrDamagedMarkerAndJournalNeverTriggerReinitialization() throws Exception {
        var store=enrolled(); var directory=root.resolve("journal");
        try (var guard=TotpReplayBootstrap.provision(store,directory)) { }
        var marker=directory.resolve("totp-replay.ready"); byte[] original=Files.readAllBytes(marker);
        Files.writeString(marker,"partial");
        assertThrows(IOException.class, () -> TotpReplayBootstrap.openRequired(store(),directory));
        Files.write(marker,original); Files.delete(directory.resolve("totp-replay.log"));
        assertThrows(IOException.class, () -> TotpReplayBootstrap.openRequired(store(),directory));
        assertThrows(IOException.class, () -> TotpReplayBootstrap.provision(store(),directory));
        assertFalse(Files.exists(directory.resolve("totp-replay.log")));
    }
    @Test void refusesDuplicateUuidBeforeMigrationIsMarkedReady() throws Exception {
        var store=enrolled(); assertTrue(store.registerPassword("Bob",id,"other","",NOW));
        assertTrue(store.enableTotp("Bob",SECRET,TotpService.getTimeStep(NOW)-1,NOW));
        var directory=root.resolve("journal");
        assertThrows(IOException.class, () -> TotpReplayBootstrap.provision(store,directory));
        assertFalse(Files.exists(directory.resolve("totp-replay.ready")));
        assertThrows(IOException.class, () -> TotpReplayBootstrap.openRequired(store,directory));
    }
    @Test void refusesRestoringJournalBehindCoreAndDoesNotOverwriteIt() throws Exception {
        var store=enrolled(); var directory=root.resolve("journal");
        try (var guard=TotpReplayBootstrap.provision(store,directory)) { }
        byte[] older=Files.readAllBytes(directory.resolve("totp-replay.log"));
        var after=store();
        try (var guard=TotpReplayBootstrap.openRequired(after,directory)) {
            assertTrue(after.verifyTotp("Alice",TotpService.generateCode(SECRET,NOW),NOW,0));
        }
        Files.write(directory.resolve("totp-replay.log"),older);
        assertThrows(IOException.class, () -> TotpReplayBootstrap.openRequired(store(),directory));
        assertArrayEquals(older,Files.readAllBytes(directory.resolve("totp-replay.log")));
    }
}
