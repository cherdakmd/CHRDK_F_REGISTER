package ru.cherdakmd.chrdkregister;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Process termination tests, not proof of power-loss safety. */
class WebsiteCredentialCrashIntegrationTest {
    @TempDir Path root;
    private void runChild(Class<?> fixtureClass,Path target,String phase,int expected) throws Exception {
        String java=Path.of(System.getProperty("java.home"),"bin","java").toString();
        String fixture=Path.of(fixtureClass.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        String main=Path.of(WebsitePasswordHasher.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        String gateway=Path.of(ru.cherdakmd.chrdkregister.api.CoreWebGateway.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        Process child=new ProcessBuilder(java,"-cp",fixture+File.pathSeparator+main+File.pathSeparator+gateway,
                fixtureClass.getName(),target.toString(),phase)
                .redirectErrorStream(true).redirectOutput(root.resolve(phase+".log").toFile()).start();
        try {
            assertTrue(child.waitFor(40,TimeUnit.SECONDS),"fixture did not terminate");
            assertEquals(expected,child.exitValue(),"child failed; see fixture log");
        } finally { if (child.isAlive()) { child.destroyForcibly(); child.waitFor(5,TimeUnit.SECONDS); } }
    }
    @Test void interruptedPendingWritesPreventReopen() throws Exception {
        for (String phase:new String[]{"before-append","after-append"}) {
            Path target=root.resolve(phase); runChild(WebsiteCredentialCrashFixture.class,target,phase,41);
            assertTrue(Files.isRegularFile(target.resolve("website-write.pending")));
            assertThrows(IOException.class,() -> WebsiteCredentialJournal.openExisting(target));
            assertTrue(Files.exists(target.resolve("website-write.pending")));
        }
    }
    @Test void finishedWriteSurvivesProcessExit() throws Exception {
        Path target=root.resolve("normal"); runChild(WebsiteCredentialCrashFixture.class,target,"normal",0);
        assertFalse(Files.exists(target.resolve("website-write.pending")));
        try (var journal=WebsiteCredentialJournal.openExisting(target)) {
            assertTrue(WebsitePasswordHasher.verify("synthetic-website-password",journal.snapshot().get("alice").hash()));
        }
    }
    @Test void writerInterruptionRefusesReopenBeforeAndAfterReservation() throws Exception {
        for (String phase:new String[]{"before-append","after-append","after-reserve"}) {
            Path target=root.resolve("writer-"+phase); runChild(WebsiteWriterCrashFixture.class,target,phase,41);
            assertTrue(Files.isRegularFile(target.resolve("website-write.pending")));
            assertThrows(IOException.class,() -> WebsiteCredentialJournal.openExisting(target));
        }
    }
    @Test void completedWriterSurvivesProcessExit() throws Exception {
        Path target=root.resolve("writer-normal"); runChild(WebsiteWriterCrashFixture.class,target,"normal",0);
        assertFalse(Files.exists(target.resolve("website-write.pending")));
        try (var journal=WebsiteCredentialJournal.openExisting(target)) {
            assertTrue(WebsitePasswordHasher.verify("synthetic-website-password",journal.snapshot().get("alice").hash()));
        }
    }

    @Test void bindingProcessInterruptedBeforeAndAfterReservationRequiresReview() throws Exception {
        for (String phase:new String[]{"before-append","after-append","after-reserve"}) {
            Path target=root.resolve("binding-"+phase); runChild(WebsiteBindingCrashFixture.class,target,phase,41);
            assertTrue(Files.isRegularFile(target.resolve("website-write.pending")));
            assertThrows(IOException.class,() -> WebsiteCredentialJournal.openExisting(target));
        }
    }
    @Test void completedBindingSurvivesProcessExit() throws Exception {
        Path target=root.resolve("binding-normal"); runChild(WebsiteBindingCrashFixture.class,target,"normal",0);
        assertFalse(Files.exists(target.resolve("website-write.pending")));
        try (var journal=WebsiteCredentialJournal.openExisting(target)) {
            assertTrue(WebsitePasswordHasher.verify("synthetic-website-password",journal.snapshot().get("alice").hash()));
        }
    }

}
