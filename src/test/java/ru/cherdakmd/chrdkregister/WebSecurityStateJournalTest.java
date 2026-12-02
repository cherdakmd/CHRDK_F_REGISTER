package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WebSecurityStateJournalTest {
    @TempDir Path root;
    private static final long NOW=1_800_000_000_000L;
    private static final String TOTP="JBSWY3DPEHPK3PXP";
    private final UUID gameId=UUID.randomUUID();
    private RegistrationStore open() { return new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger()); }
    private RegistrationStore registered() {
        var store=open(); assertTrue(store.registerPassword("Alice",gameId,"secret","",NOW)); return store;
    }
    @Test void acceptedSecurityMutationsAreCheckpointedAndReopen() throws Exception {
        var store=registered(); Path dir=root.resolve("journal");
        try (var checkpoint=store.provisionWebSecurityState(dir)) {
            assertTrue(store.changePassword("Alice","secret","changed"));
            assertTrue(store.enableTotp("Alice",TOTP,TotpService.getTimeStep(NOW)-1,NOW));
            assertTrue(store.setLoginFrozen("Alice",true,NOW));
            assertTrue(store.setLoginFrozen("Alice",false,NOW));
            assertTrue(store.disableTotp("Alice"));
            store.enableExperimentalAppealIds();
        }
        var reopened=open();
        try (var checkpoint=reopened.openWebSecurityState(dir)) {
            assertFalse(reopened.verifyPassword("Alice","secret"));
            assertTrue(reopened.verifyPassword("Alice","changed"));
            assertFalse(reopened.isTotpEnabled("Alice"));
            assertTrue(reopened.resetPassword("Alice"));
            assertTrue(reopened.registerPassword("Alice",gameId,"new-owner","",NOW));
        }
        var afterReset=open();
        try (var checkpoint=afterReset.openWebSecurityState(dir)) {
            assertFalse(afterReset.verifyPassword("Alice","changed"));
            assertTrue(afterReset.verifyPassword("Alice","new-owner"));
        }
    }
    @Test void rollingBackOnlyCoreSnapshotNeverRevivesOldPasswordOnWeb() throws Exception {
        var store=registered(); Path data=root.resolve("core/data.json"), hash=root.resolve("core/data.json.sha256"), dir=root.resolve("journal");
        byte[] oldData=Files.readAllBytes(data),oldHash=Files.readAllBytes(hash);
        try (var checkpoint=store.provisionWebSecurityState(dir)) { assertTrue(store.changePassword("Alice","secret","changed")); }
        Files.write(data,oldData); Files.write(hash,oldHash); // Simulate crash or restoration of only Core.
        var restored=open(); assertTrue(restored.verifyPassword("Alice","secret")); // game store alone is rolled back
        assertThrows(IOException.class,() -> restored.openWebSecurityState(dir));
        assertThrows(IOException.class,restored::enableExperimentalAppealIds);
        assertFalse(restored.changePassword("Alice","secret","other"),"a required failed checkpoint refuses security changes");
    }
    @Test void acknowledgedAsyncChangeWithMissingSnapshotBlocksWebAfterCrash() throws Exception {
        var queue=new ArrayDeque<Runnable>();
        var store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger(),queue::add);
        assertTrue(store.registerPassword("Alice",gameId,"secret","",NOW));
        while (!queue.isEmpty()) queue.remove().run();
        try (var checkpoint=store.provisionWebSecurityState(root.resolve("journal"))) {
            assertTrue(store.changePassword("Alice","secret","changed"));
            assertFalse(queue.isEmpty()); // Crash before Core's queued snapshot is written.
        }
        var restarted=open(); assertTrue(restarted.verifyPassword("Alice","secret"));
        assertThrows(IOException.class,() -> restarted.openWebSecurityState(root.resolve("journal")));
        assertThrows(IOException.class,restarted::enableExperimentalAppealIds);
    }
    @Test void missingCheckpointRefusesSecurityChangesAndDoesNotSilentlyRecreateIt() throws Exception {
        var store=registered(); Path dir=root.resolve("journal"), file=dir.resolve("security-state.bin");
        assertTrue(store.enableTotp("Alice",TOTP,TotpService.getTimeStep(NOW)-1,NOW));
        try (var checkpoint=store.provisionWebSecurityState(dir)) {
            Files.delete(file);
            assertFalse(store.changePassword("Alice","secret","changed"));
            assertTrue(store.verifyPassword("Alice","secret"));
            assertFalse(store.setLoginFrozen("Alice",true,NOW));
            assertFalse(store.disableTotp("Alice"));
            assertTrue(store.isTotpEnabled("Alice"));
            assertFalse(store.resetPassword("Alice"));
            assertFalse(store.registerPassword("Bob",UUID.randomUUID(),"new","",NOW));
            assertFalse(Files.exists(file));
        }
        var restarted=open();
        assertThrows(IOException.class,() -> restarted.openWebSecurityState(dir));
        assertThrows(IOException.class,() -> restarted.provisionWebSecurityState(dir));
        assertFalse(Files.exists(file));
    }
    @Test void missingMarkerCorruptionAndInterruptionFailClosed() throws Exception {
        var store=registered(); Path dir=root.resolve("journal"), marker=dir.resolve("security-state.ready"), file=dir.resolve("security-state.bin");
        try (var checkpoint=store.provisionWebSecurityState(dir)) { }
        byte[] good=Files.readAllBytes(file), ready=Files.readAllBytes(marker);
        Files.delete(marker);
        assertThrows(IOException.class,() -> open().openWebSecurityState(dir));
        assertThrows(IOException.class,() -> WebSecurityStateJournal.provision(dir,Map.of()));
        Files.write(marker,ready); byte[] corrupted=good.clone(); corrupted[corrupted.length-1]^=1; Files.write(file,corrupted);
        assertThrows(IOException.class,() -> open().openWebSecurityState(dir));
        assertArrayEquals(corrupted,Files.readAllBytes(file));
    }
    @Test void restoringBackupRevokesWebAndRequiresExplicitRecovery() throws Exception {
        var store=registered(); var backup=store.createBackup("test",0).orElseThrow(); Path dir=root.resolve("journal");
        try (var checkpoint=store.provisionWebSecurityState(dir)) {
            assertTrue(store.changePassword("Alice","secret","changed"));
            assertTrue(store.restoreBackup(backup));
            assertTrue(store.verifyPassword("Alice","secret"));
            assertThrows(IOException.class,store::enableExperimentalAppealIds);
            assertFalse(store.changePassword("Alice","secret","another"));
        }
        var restored=open();
        assertThrows(IOException.class,() -> restored.openWebSecurityState(dir));
    }
    @Test void journalLocksAndContainsNoPlaintextSecrets() throws Exception {
        var store=registered(); Path dir=root.resolve("journal");
        try (var checkpoint=store.provisionWebSecurityState(dir)) {
            assertTrue(store.enableTotp("Alice",TOTP,TotpService.getTimeStep(NOW)-1,NOW));
            byte[] bytes=Files.readAllBytes(dir.resolve("security-state.bin"));
            String raw=new String(bytes,StandardCharsets.ISO_8859_1);
            assertFalse(raw.contains("Alice")); assertFalse(raw.contains("secret")); assertFalse(raw.contains(TOTP));
            assertThrows(IOException.class,() -> WebSecurityStateJournal.openRequired(dir));
        }
    }
    @Test void liveCheckpointRollbackIsDetectedAndCannotBeReenabledByRestoringFile() throws Exception {
        var store=registered(); Path dir=root.resolve("journal"), file=dir.resolve("security-state.bin");
        try (var checkpoint=store.provisionWebSecurityState(dir)) {
            byte[] old=Files.readAllBytes(file);
            assertTrue(store.changePassword("Alice","secret","changed"));
            byte[] latest=Files.readAllBytes(file);
            assertEquals(old.length,latest.length);
            Files.write(file,old); // valid earlier checkpoint, same length
            assertFalse(store.changePassword("Alice","changed","another"));
            assertTrue(store.verifyPassword("Alice","changed"));
            Files.write(file,latest);
            assertFalse(store.changePassword("Alice","changed","another"));
            assertThrows(IOException.class,() -> checkpoint.matches(Map.of()));
        }
    }
    @Test void liveCheckpointDamageAndMarkerReadFailurePoisonInstance() throws Exception {
        Path dir=root.resolve("direct"), file=dir.resolve("security-state.bin"), marker=dir.resolve("security-state.ready");
        String key=WebSecurityStateJournal.accountKey("alice");
        String value=WebSecurityStateJournal.fingerprint(UUID.randomUUID().toString(),"hash","",false);
        try (var journal=WebSecurityStateJournal.provision(dir,Map.of(key,value))) {
            byte[] original=Files.readAllBytes(file), damaged=original.clone(); damaged[damaged.length-1]^=1;
            Files.write(file,damaged);
            assertThrows(IOException.class,() -> journal.matchesAccount(key,value));
            Files.write(file,original);
            assertThrows(IOException.class,() -> journal.matchesAccount(key,value));
        }
        try (var journal=WebSecurityStateJournal.openRequired(dir)) {
            byte[] original=Files.readAllBytes(marker); Files.delete(marker); Files.createDirectory(marker);
            assertThrows(IOException.class,() -> journal.matchesAccount(key,value));
            Files.delete(marker); Files.write(marker,original);
            assertThrows(IOException.class,() -> journal.matchesAccount(key,value));
        }
    }

}
