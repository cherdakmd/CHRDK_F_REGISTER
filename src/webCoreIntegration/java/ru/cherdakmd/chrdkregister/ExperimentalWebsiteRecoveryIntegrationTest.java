package ru.cherdakmd.chrdkregister;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Synthetic offline revoke-all rehearsal. Not a server recovery implementation. */
class ExperimentalWebsiteRecoveryIntegrationTest {
    @TempDir Path root;
    private static void reset(Path path) throws IOException {
        ExperimentalWebsiteCredentialJournal.revokeAllForRecoveryTest(path,phase -> { });
    }
    private void runChild(Path path,String phase) throws Exception {
        String java=Path.of(System.getProperty("java.home"),"bin","java").toString();
        String fixture=Path.of(ExperimentalWebsiteRecoveryCrashFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        String main=Path.of(WebsitePasswordHasher.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        var process=new ProcessBuilder(java,"-cp",fixture+File.pathSeparator+main,
                ExperimentalWebsiteRecoveryCrashFixture.class.getName(),path.toString(),phase)
                .redirectErrorStream(true).redirectOutput(root.resolve(phase+".log").toFile()).start();
        try {
            assertTrue(process.waitFor(40,TimeUnit.SECONDS)); assertEquals(42,process.exitValue());
        } finally { if (process.isAlive()) { process.destroyForcibly(); process.waitFor(5,TimeUnit.SECONDS); } }
    }
    @Test void interruptedRevokeAllIsGuardedAndCanBeRepeatedWithoutResurrectingPasswords() throws Exception {
        String hash=WebsitePasswordHasher.hash("synthetic-old-website-password");
        for (String phase:new String[]{"guarded","truncated","header-written","journal-forced","write-marker-removed","complete"}) {
            Path path=root.resolve(phase); UUID id=UUID.randomUUID();
            try (var journal=ExperimentalWebsiteCredentialJournal.createNew(path)) {
                journal.put(id,"Alice",hash); journal.beginPendingWrite();
                journal.putPending(id,"Alice",WebsitePasswordHasher.hash("synthetic-uncertain-password"));
            }
            runChild(path,phase);
            if (!phase.equals("complete")) {
                assertTrue(Files.exists(path.resolve("website-recovery.pending")));
                assertThrows(IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(path));
                reset(path);
            }
            try (var journal=ExperimentalWebsiteCredentialJournal.openExisting(path)) {
                assertTrue(journal.snapshot().isEmpty());
            }
            // Repeating the explicit operation remains safe and does not recreate credentials.
            reset(path);
            try (var journal=ExperimentalWebsiteCredentialJournal.openExisting(path)) { assertTrue(journal.snapshot().isEmpty()); }
        }
    }
    @Test void resetRefusesActiveJournalAndInvalidMarkersWithoutTouchingData() throws Exception {
        Path path=root.resolve("active"); byte[] original;
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(path)) {
            journal.put(UUID.randomUUID(),"Alice",WebsitePasswordHasher.hash("synthetic-old-website-password"));
            original=Files.readAllBytes(path.resolve("website-credentials.log"));
            assertThrows(IOException.class,() -> reset(path));
            assertEquals(1,journal.snapshot().size());
        }
        Files.writeString(path.resolve("website-recovery.pending"),"broken");
        assertThrows(IOException.class,() -> reset(path));
        assertThrows(IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(path));
        assertArrayEquals(original,Files.readAllBytes(path.resolve("website-credentials.log")));
        Files.delete(path.resolve("website-recovery.pending"));
        Files.createDirectory(path.resolve("website-write.pending"));
        assertThrows(IOException.class,() -> reset(path));
        assertArrayEquals(original,Files.readAllBytes(path.resolve("website-credentials.log")));
        assertFalse(Files.exists(path.resolve("website-recovery.pending")));
    }
    @Test void normalResetRequiresExistingJournalAndCannotSilentlyCreateOne() throws Exception {
        Files.createDirectories(root.resolve("empty"));
        assertThrows(IOException.class,() -> reset(root.resolve("empty")));
        assertFalse(Files.exists(root.resolve("empty/website-credentials.log")));
    }
    @Test void interruptedRecoveryCanBeInterruptedAgainAndStillDenyOldCredentials() throws Exception {
        Path path=root.resolve("retry");
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(path)) {
            journal.put(UUID.randomUUID(),"Alice",WebsitePasswordHasher.hash("synthetic-old-website-password"));
            journal.beginPendingWrite();
        }
        runChild(path,"truncated");
        assertThrows(IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(path));
        runChild(path,"header-written");
        assertThrows(IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(path));
        reset(path);
        try (var journal=ExperimentalWebsiteCredentialJournal.openExisting(path)) { assertTrue(journal.snapshot().isEmpty()); }
    }
    @Test void explicitlyResettingARestoredOldJournalRevokesItsPasswords() throws Exception {
        Path path=root.resolve("rollback"); UUID id=UUID.randomUUID(); byte[] backup;
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(path)) {
            journal.put(id,"Alice",WebsitePasswordHasher.hash("synthetic-old-website-password"));
            backup=Files.readAllBytes(path.resolve("website-credentials.log"));
            journal.put(id,"Alice",WebsitePasswordHasher.hash("synthetic-latest-website-password"));
        }
        // Explicitly model an old backup. The journal cannot detect coordinated rollback!
        Files.write(path.resolve("website-credentials.log"),backup);
        try (var journal=ExperimentalWebsiteCredentialJournal.openExisting(path)) {
            assertTrue(WebsitePasswordHasher.verify("synthetic-old-website-password",journal.snapshot().get("alice").hash()));
        }
        reset(path);
        try (var journal=ExperimentalWebsiteCredentialJournal.openExisting(path)) { assertTrue(journal.snapshot().isEmpty()); }
    }

}
