package ru.cherdakmd.chrdkregister;

import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/** Synthetic disposable process, not a power-loss or real-plugin test. */
public final class WebsiteBindingCrashFixture {
    private static Runnable at(String phase,String target) {
        return () -> { if (phase.equals(target)) Runtime.getRuntime().halt(41); };
    }
    public static void main(String[] args) throws Exception {
        if (args.length!=2 || !java.util.Set.of("before-append","after-append","after-reserve","normal").contains(args[1]))
            throw new IllegalArgumentException("Invalid synthetic fixture arguments");
        String phase=args[1]; Object monitor=new Object();
        var principal=new CoreWebGateway.Principal(UUID.randomUUID(),"Alice",1,UUID.randomUUID());
        var fence=new WebsiteBindingCoordinator.IdentityFence() {
            public boolean current(CoreWebGateway.Principal p) { return Thread.holdsLock(monitor) && principal.equals(p); }
            public BooleanSupplier prepare(CoreWebGateway.Principal p) { return () -> Thread.holdsLock(monitor) && principal.equals(p); }
        };
        try (var journal=WebsiteCredentialJournal.createNew(Path.of(args[0]))) {
            var writer=new WebsiteCredentialWriter(monitor,journal,at(phase,"before-append"),at(phase,"after-append"),at(phase,"after-reserve"));
            var site=new WebsiteBindingCoordinator(monitor,fence,new ExperimentalWebLoginCodes(2,Duration.ofMinutes(1)),writer,() -> { });
            try {
                String code=site.issue(principal);
                if (!site.bind(code,"Alice","synthetic-website-password").toCompletableFuture().get(10,TimeUnit.SECONDS))
                    throw new IllegalStateException("Synthetic binding failed");
            } finally { site.shutdownAndAwait(10,TimeUnit.SECONDS); }
        }
        if (!phase.equals("normal")) throw new IllegalStateException("Requested interruption did not run");
    }
}
