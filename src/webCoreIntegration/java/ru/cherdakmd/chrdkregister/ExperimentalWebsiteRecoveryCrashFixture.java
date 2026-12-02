package ru.cherdakmd.chrdkregister;

import java.nio.file.Path;
import java.util.Set;

/** Disposable child JVM for synthetic reset crashes; never in the plugin. */
public final class ExperimentalWebsiteRecoveryCrashFixture {
    private ExperimentalWebsiteRecoveryCrashFixture() { }
    public static void main(String[] args) throws Exception {
        if (args.length!=2 || !Set.of("guarded","truncated","header-written","journal-forced","write-marker-removed","complete").contains(args[1]))
            throw new IllegalArgumentException("Invalid synthetic recovery fixture");
        ExperimentalWebsiteCredentialJournal.revokeAllForRecoveryTest(Path.of(args[0]),phase -> {
            if (phase.equals(args[1])) Runtime.getRuntime().halt(42);
        });
        throw new IllegalStateException("Interruption did not run");
    }
}
