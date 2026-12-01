package ru.cherdakmd.chrdkregister;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Isolated security composition, not a production login service. */
class ExperimentalAppealWebSecurityTest {
    @TempDir Path root;
    static final long NOW=1_800_000_000_000L;
    final InetAddress peer=InetAddress.getLoopbackAddress();
    final AtomicLong now=new AtomicLong(NOW);
    static PluginConfig config(int captcha) {
        var yaml=new YamlConfiguration();
        yaml.set("auth.captcha-after-attempts",captcha);
        yaml.set("auth.brute-force.backoff-seconds",List.of(0));
        return PluginConfig.fromBukkitConfig(yaml);
    }
    @Test void durableBudgetCannotBeResetByGameSuccessOrJournalReopen() throws Exception {
        var store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",UUID.randomUUID(),"secret","",NOW));
        var policy=new AtomicReference<>(config(0)); var throttle=new AuthThrottle(store,policy::get);
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("totp"));
             var journal=ExperimentalWebAttemptJournal.createNew(root.resolve("attempts"))) {
            store.enableExperimentalAppealIds();
            var security=new ExperimentalAppealWebSecurity(store,throttle,journal,policy::get,now::get);
            for (int i=0;i<5;i++) {
                assertNull(security.prepare("Alice","wrong",null,peer));
                throttle.registerSuccess("Alice",peer.getHostAddress());
            }
            assertNull(security.prepare("Alice","secret",null,peer));
        }
        var restarted=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        var newThrottle=new AuthThrottle(restarted,policy::get);
        try (var guard=TotpReplayBootstrap.openRequired(restarted,root.resolve("totp"));
             var journal=ExperimentalWebAttemptJournal.openExisting(root.resolve("attempts"))) {
            restarted.enableExperimentalAppealIds();
            var security=new ExperimentalAppealWebSecurity(restarted,newThrottle,journal,policy::get,now::get);
            assertNull(security.prepare("Alice","secret",null,peer));
            now.addAndGet(600_000);
            var proof=security.prepare("Alice","secret",null,peer); assertNotNull(proof);
            var verified=security.complete(proof,v -> v); assertNotNull(verified); assertTrue(security.valid(verified));
            assertNull(security.complete(proof,v -> v));
            assertTrue(restarted.changePassword("Alice","secret","new-secret"));
            assertFalse(security.valid(verified));
        }
    }
    @Test void captchaAndPolicyChangeDenyIssuance() throws Exception {
        var store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",UUID.randomUUID(),"secret","",NOW));
        var policy=new AtomicReference<>(config(3)); var throttle=new AuthThrottle(store,policy::get);
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("totp"));
             var journal=ExperimentalWebAttemptJournal.createNew(root.resolve("attempts"))) {
            store.enableExperimentalAppealIds();
            var security=new ExperimentalAppealWebSecurity(store,throttle,journal,policy::get,now::get);
            var proof=security.prepare("Alice","secret",null,peer); assertNotNull(proof);
            policy.set(config(3)); assertNull(security.complete(proof,v -> v));
            for (int i=0;i<3;i++) assertNull(security.prepare("Alice","wrong",null,peer));
            assertEquals(3,throttle.totalFailures("Alice"));
            assertNull(security.prepare("Alice","secret",null,peer));
        }
    }
}
