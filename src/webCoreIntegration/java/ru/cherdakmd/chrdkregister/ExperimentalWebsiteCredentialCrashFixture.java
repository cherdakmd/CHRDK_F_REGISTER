package ru.cherdakmd.chrdkregister;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Disposable child process. Synthetic data only; not shipped or installed. */
public final class ExperimentalWebsiteCredentialCrashFixture {
    private ExperimentalWebsiteCredentialCrashFixture() { }
    private static Runnable at(String actual,String target) {
        return () -> { if (actual.equals(target)) Runtime.getRuntime().halt(41); };
    }
    public static void main(String[] args) throws Exception {
        if (args.length!=2 || !java.util.Set.of("before-append","after-append","after-reserve","normal").contains(args[1]))
            throw new IllegalArgumentException("Invalid synthetic fixture arguments");
        String phase=args[1]; Object identity=new Object();
        String hash=WebsitePasswordHasher.hash("synthetic-website-password");
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(Path.of(args[0]))) {
            var writer=new ExperimentalWebsiteCredentialWriter(identity,journal,
                    at(phase,"before-append"),at(phase,"after-append"),at(phase,"after-reserve"));
            try {
                var result=writer.tryWriteChecked(UUID.randomUUID(),"Alice",hash,() -> true);
                if (result==null) throw new IllegalStateException("Fixture writer refused");
                result.toCompletableFuture().join();
            } finally { writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
        }
        if (!phase.equals("normal")) throw new IllegalStateException("Requested interruption did not run");
    }
}
