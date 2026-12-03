package ru.cherdakmd.chrdkregister;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Disposable process with synthetic data; deliberately halts at a phase boundary. */
public final class WebsiteWriterCrashFixture {
    private static Runnable at(String phase,String target) {
        return () -> { if (phase.equals(target)) Runtime.getRuntime().halt(41); };
    }
    public static void main(String[] args) throws Exception {
        if (args.length!=2 || !java.util.Set.of("before-append","after-append","after-reserve","normal").contains(args[1]))
            throw new IllegalArgumentException("Invalid synthetic fixture arguments");
        String phase=args[1];
        try (var journal=WebsiteCredentialJournal.createNew(Path.of(args[0]))) {
            var writer=new WebsiteCredentialWriter(new Object(),journal,at(phase,"before-append"),at(phase,"after-append"),at(phase,"after-reserve"));
            try {
                var result=writer.tryWriteChecked(UUID.randomUUID(),"Alice",WebsitePasswordHasher.hash("synthetic-website-password"),() -> true);
                if (result==null) throw new IllegalStateException("Writer refused");
                result.toCompletableFuture().join();
            } finally { writer.shutdownAndAwait(5,TimeUnit.SECONDS); }
        }
        if (!phase.equals("normal")) throw new IllegalStateException("Requested interruption did not run");
    }
}
