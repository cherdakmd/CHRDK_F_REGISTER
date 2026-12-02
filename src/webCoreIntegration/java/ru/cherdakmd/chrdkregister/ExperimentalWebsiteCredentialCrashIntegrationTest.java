package ru.cherdakmd.chrdkregister;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Separate disposable JVM, synthetic files only. Not a power-loss or real Core test. */
class ExperimentalWebsiteCredentialCrashIntegrationTest {
    @TempDir Path root;
    private void runChild(Path target,String phase,int expected) throws Exception {
        String java=Path.of(System.getProperty("java.home"),"bin","java").toString();
        String fixture=Path.of(ExperimentalWebsiteCredentialCrashFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        String main=Path.of(WebsitePasswordHasher.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        Path log=root.resolve(phase+".log");
        Process child=new ProcessBuilder(java,"-cp",fixture+File.pathSeparator+main,
                ExperimentalWebsiteCredentialCrashFixture.class.getName(),target.toString(),phase)
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(40,TimeUnit.SECONDS),"fixture did not terminate");
            assertEquals(expected,child.exitValue(),"synthetic child failed; see local fixture log");
        } finally { if (child.isAlive()) { child.destroyForcibly(); child.waitFor(5,TimeUnit.SECONDS); } }
    }
    @Test void abruptJvmExitLeavesPendingMarkerAndPreventsReopen() throws Exception {
        for (String phase:new String[]{"before-append","after-append","after-reserve"}) {
            Path target=root.resolve(phase); runChild(target,phase,41);
            assertTrue(Files.isRegularFile(target.resolve("website-write.pending")));
            assertThrows(java.io.IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(target));
            assertTrue(Files.exists(target.resolve("website-write.pending")));
        }
    }
    @Test void cleanChildExitReopensTheCompletedSyntheticRecord() throws Exception {
        Path target=root.resolve("normal"); runChild(target,"normal",0);
        assertFalse(Files.exists(target.resolve("website-write.pending")));
        try (var journal=ExperimentalWebsiteCredentialJournal.openExisting(target)) {
            assertTrue(WebsitePasswordHasher.verify("synthetic-website-password",journal.snapshot().get("alice").hash()));
        }
    }
}
