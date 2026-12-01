package ru.cherdakmd.chrdkregister;

import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.configuration.file.YamlConfiguration;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/** Starts the actual local Core gateway against disposable account files. */
public final class LocalCoreFixture implements AutoCloseable {
    private final RegistrationStore store;
    private final LocalCoreWebGateway gateway;
    public LocalCoreFixture(Path root,UUID gameId,boolean reopen) throws Exception {
        store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        if (!reopen) {
            if (!store.registerPassword("Alice",gameId,"secret","",System.currentTimeMillis())) throw new AssertionError();
            store.flushBlocking();
        }
        var yaml=new YamlConfiguration();
        yaml.set("auth.brute-force.backoff-seconds",java.util.List.of(0));
        yaml.set("auth.captcha-after-attempts",0);
        var config=PluginConfig.fromBukkitConfig(yaml);
        gateway=LocalCoreWebGateway.open(store,root.resolve("local-web-state"),() -> config,!reopen);
    }
    public CoreWebGateway gateway() { return gateway; }
    public void changePassword() { if (!store.changePassword("Alice","secret","changed")) throw new AssertionError(); }
    @Override public void close() throws Exception { store.flushBlocking(); gateway.close(); }
}
