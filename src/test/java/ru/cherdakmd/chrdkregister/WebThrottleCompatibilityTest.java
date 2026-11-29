package ru.cherdakmd.chrdkregister;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Characterizes the real game throttle; this does not implement web authentication. */
class WebThrottleCompatibilityTest {
    @TempDir Path root;
    private static final long NOW=1_800_000_000_000L;
    private PluginConfig config(int ipLimit, List<Integer> backoff) {
        var yaml=new YamlConfiguration();
        yaml.set("auth.brute-force.per-ip-max-attempts",ipLimit);
        yaml.set("auth.brute-force.temp-ip-ban-minutes",15);
        yaml.set("auth.brute-force.backoff-seconds",backoff);
        return PluginConfig.fromBukkitConfig(yaml);
    }
    @Test void sharedThrottleCountersAffectGameAndSuccessClearsSharedAccount() {
        var store=new RegistrationStore(root,Logger.getAnonymousLogger());
        var config=config(2,List.of());
        var game=new AuthThrottle(store,() -> config);
        var webProbe=new AuthThrottle(store,() -> config);
        assertEquals(AuthThrottle.Decision.ALLOW,game.check("ALICE","192.0.2.1",NOW).decision());
        webProbe.registerFailure("Alice","192.0.2.1",NOW);
        assertEquals(1,game.totalFailures("alice"));
        game.registerFailure("Alice","192.0.2.1",NOW+1);
        assertTrue(webProbe.check("Bob","192.0.2.1",NOW+2).blocked());
        // Demonstrates why the web cannot reset shared counters merely after password verification.
        webProbe.registerSuccess("Alice","192.0.2.1");
        assertEquals(0,game.totalFailures("Alice"));
        assertFalse(game.check("Bob","192.0.2.1",NOW+3).blocked());
    }
    @Test void deferredSnapshotCanLoseFailuresOnAbruptRestart() {
        var scheduled=new ArrayList<Runnable>();
        var store=new RegistrationStore(root,Logger.getAnonymousLogger(),scheduled::add);
        var config=config(10,List.of());
        var throttle=new AuthThrottle(store,() -> config);
        throttle.registerFailure("Alice","192.0.2.1",NOW);
        assertEquals(1,throttle.totalFailures("Alice"));
        store.flush(); // Schedules but does not execute the write.
        assertFalse(scheduled.isEmpty());
        var afterCrash=new AuthThrottle(new RegistrationStore(root,Logger.getAnonymousLogger()),() -> config);
        assertEquals(0,afterCrash.totalFailures("Alice"));
        store.flushBlocking();
        var afterFlush=new AuthThrottle(new RegistrationStore(root,Logger.getAnonymousLogger()),() -> config);
        assertEquals(1,afterFlush.totalFailures("Alice"));
    }
    @Test void currentDelayVerdictDoesNotExpireJustBecauseTimePasses() {
        var store=new RegistrationStore(root,Logger.getAnonymousLogger());
        var config=config(10,List.of(0,1));
        var throttle=new AuthThrottle(store,() -> config);
        throttle.registerFailure("Alice","192.0.2.1",NOW);
        assertEquals(AuthThrottle.Decision.DELAY,throttle.check("Alice","192.0.2.1",NOW+1).decision());
        assertEquals(AuthThrottle.Decision.DELAY,throttle.check("Alice","192.0.2.1",NOW+86_400_000).decision());
    }
}
