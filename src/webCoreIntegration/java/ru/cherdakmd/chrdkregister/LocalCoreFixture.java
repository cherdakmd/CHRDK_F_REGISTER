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
    private final ModerationLedger bans;
    private final ModerationStore moderation;
    public LocalCoreFixture(Path root,UUID gameId,boolean reopen) throws Exception { this(root,gameId,reopen,false); }
    public LocalCoreFixture(Path root,UUID gameId,boolean reopen,boolean totp) throws Exception {
        store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        if (!reopen) {
            if (!store.registerPassword("Alice",gameId,"secret","",System.currentTimeMillis())) throw new AssertionError();
            if (totp) {
                long now=System.currentTimeMillis();
                if (!store.enableTotp("Alice","JBSWY3DPEHPK3PXP",TotpService.getTimeStep(now)-1,now)) throw new AssertionError();
            }
            store.flushBlocking();
        }
        moderation=new ModerationStore(root.resolve("moderation"),Logger.getAnonymousLogger());
        bans=moderation.load();
        if (!reopen) { bans.ban("Alice","synthetic game ban","Admin",System.currentTimeMillis()); if (!moderation.save(bans)) throw new AssertionError(); }
        if (!bans.isBanned("Alice")) throw new AssertionError("Synthetic ban fixture missing");
        var yaml=new YamlConfiguration();
        yaml.set("auth.brute-force.backoff-seconds",java.util.List.of(0));
        yaml.set("auth.captcha-after-attempts",0);
        var config=PluginConfig.fromBukkitConfig(yaml);
        gateway=LocalCoreWebGateway.open(store,moderation,bans,root.resolve("local-web-state"),() -> config,!reopen);
    }
    public CoreWebGateway gateway() { return gateway; }
    public boolean banned() { return bans.isBanned("Alice"); }
    public void ban(boolean enabled) {
        synchronized (moderation) {
            if (enabled) bans.ban("Alice","synthetic game ban","Admin",System.currentTimeMillis());
            else bans.unban("Alice","Admin",System.currentTimeMillis());
            if (!moderation.save(bans)) throw new AssertionError("Could not save ban fixture");
        }
    }
    public void moderator(boolean enabled) {
        synchronized (moderation) {
            if (enabled) bans.addModerator("Alice","Admin",System.currentTimeMillis());
            else bans.removeModerator("Alice","Admin",System.currentTimeMillis());
            if (!moderation.save(bans)) throw new AssertionError("Could not save moderation fixture");
        }
    }
    public static String code(long now) { return TotpService.generateCode("JBSWY3DPEHPK3PXP",now); }
    public void addSyntheticBob(UUID gameId) {
        if (!store.registerPassword("Bob",gameId,"secret-bob","",System.currentTimeMillis())) throw new AssertionError();
        store.flushBlocking();
    }
    public void changePassword() { if (!store.changePassword("Alice","secret","changed")) throw new AssertionError(); }
    @Override public void close() throws Exception { store.flushBlocking(); gateway.close(); }
}
