package ru.cherdakmd.chrdkregister;

import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;

/** Executed against the pinned RC.63 Core JAR only, in a fresh disposable directory. */
public final class LegacyCoreFixture {
    public static void main(String[] args) {
        if (args.length < 1 || args.length > 2) throw new IllegalArgumentException();
        var store=new RegistrationStore(Path.of(args[0]),Logger.getAnonymousLogger());
        if (args.length == 2) {
            if (!args[1].equals("verify") || !store.verifyPassword("Alice","synthetic-secret")
                    || !store.verifyPassword("Bob","synthetic-bob-secret")
                    || store.verifyPassword("Alice","incorrect") || store.statsSnapshot(System.currentTimeMillis()).totpEnabled()!=1)
                throw new IllegalStateException("Historical restored credentials not intact");
            long now=System.currentTimeMillis();
            String code=TotpService.generateCode("JBSWY3DPEHPK3PXP",now);
            if (!store.verifyTotp("Bob",code,now,1) || store.verifyTotp("Bob",code,now,1))
                throw new IllegalStateException("Historical restored TOTP verification failed");
            return;
        }
        long now=System.currentTimeMillis();
        if (!store.registerPassword("Alice",UUID.randomUUID(),"synthetic-secret","",now)
                || !store.registerPassword("Bob",UUID.randomUUID(),"synthetic-bob-secret","",now)
                || !store.enableTotp("Bob","JBSWY3DPEHPK3PXP",-1,now))
            throw new IllegalStateException("Synthetic account setup failed");
        store.flushBlocking();
    }
}
