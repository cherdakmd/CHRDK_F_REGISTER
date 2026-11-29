package ru.cherdakmd.chrdkregister;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
    @Test void concurrentGameAndWebStyleFailuresDoNotLoseCounters() throws Exception {
        var store=new RegistrationStore(root,Logger.getAnonymousLogger(), task -> { });
        var config=config(100,List.of());
        var game=new AuthThrottle(store,() -> config);
        var webProbe=new AuthThrottle(store,() -> config);
        var start=new CountDownLatch(1);
        try (var executor=Executors.newFixedThreadPool(12)) {
            var futures=new ArrayList<java.util.concurrent.Future<?>>();
            for (int i=0; i<64; i++) {
                var throttle=i%2 == 0 ? game : webProbe;
                futures.add(executor.submit(() -> { start.await(); throttle.registerFailure("Alice","192.0.2.1",NOW); return null; }));
            }
            start.countDown();
            for (var future : futures) future.get(10,TimeUnit.SECONDS);
        }
        var account=store.getAttempt("ALICE",RegistrationStore.AttemptKind.ACCOUNT).orElseThrow();
        var ip=store.getAttempt("192.0.2.1",RegistrationStore.AttemptKind.IP).orElseThrow();
        assertEquals(64,account.count); assertEquals(64,account.totalFailures);
        assertEquals(64,ip.count); assertEquals(64,ip.totalFailures);
    }
    @Test void failuresAndSuccessesAreSerializedAcrossThrottleInstances() throws Exception {
        var store=new RegistrationStore(root,Logger.getAnonymousLogger(), task -> { });
        var config=config(100,List.of());
        var game=new AuthThrottle(store,() -> config);
        var webProbe=new AuthThrottle(store,() -> config);
        long now=System.currentTimeMillis();
        var start=new CountDownLatch(1);
        try (var executor=Executors.newFixedThreadPool(12)) {
            var futures=new ArrayList<java.util.concurrent.Future<?>>();
            for (int i=0; i<120; i++) {
                final boolean success=i%5 == 0;
                futures.add(executor.submit(() -> {
                    start.await();
                    if (success) game.registerSuccess("Alice","192.0.2.1");
                    else webProbe.registerFailure("Alice","192.0.2.1",now);
                    return null;
                }));
            }
            start.countDown();
            for (var future : futures) future.get(10,TimeUnit.SECONDS);
        }
        int account=store.getAttempt("Alice",RegistrationStore.AttemptKind.ACCOUNT).map(record -> record.count).orElse(0);
        int ip=store.getAttempt("192.0.2.1",RegistrationStore.AttemptKind.IP).map(record -> record.count).orElse(0);
        assertEquals(account,ip);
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
