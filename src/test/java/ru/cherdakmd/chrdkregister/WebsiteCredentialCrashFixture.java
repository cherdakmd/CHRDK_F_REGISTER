package ru.cherdakmd.chrdkregister;

import java.nio.file.Path;
import java.util.UUID;

/** Disposable JVM fixture, synthetic data only; never deployed. */
public final class WebsiteCredentialCrashFixture {
    public static void main(String[] args) throws Exception {
        if (args.length!=2 || !java.util.Set.of("before-append","after-append","normal").contains(args[1]))
            throw new IllegalArgumentException("Invalid fixture arguments");
        String phase=args[1];
        String hash=WebsitePasswordHasher.hash("synthetic-website-password");
        try (var journal=WebsiteCredentialJournal.createNew(Path.of(args[0]))) {
            journal.beginPendingWrite();
            if (phase.equals("before-append")) Runtime.getRuntime().halt(41);
            journal.putPending(UUID.randomUUID(),"Alice",hash);
            if (phase.equals("after-append")) Runtime.getRuntime().halt(41);
            journal.finishPendingWrite();
        }
    }
}
