package ru.cherdakmd.chrdkregister;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Isolated composite checks; these are not production authorization guarantees. */
class ExperimentalCoreWebSecurityTest {
    @TempDir Path root;
    static final long NOW=1_800_000_000_000L;
    static final String SECRET="JBSWY3DPEHPK3PXP";
    final UUID id=UUID.randomUUID();
    final AtomicLong time=new AtomicLong(NOW);
    final AtomicBoolean allowed=new AtomicBoolean(true);
    final AtomicReference<PluginConfig> policy=new AtomicReference<>(config(false,3));
    final InetAddress peer=InetAddress.getLoopbackAddress();
    RegistrationStore store;
    ExperimentalProfileBindings bindings;
    AuthThrottle throttle;
    ExperimentalWebAttemptJournal attempts;
    ModerationStore moderationStore;
    ModerationLedger moderation;
    @AfterEach void closeAttempts() throws Exception { if(attempts!=null) attempts.close(); }
    ExperimentalCoreWebSecurity security;

    static PluginConfig config(boolean totpRequired,int captcha) {
        var yaml=new YamlConfiguration();
        yaml.set("totp.enabled",true); yaml.set("totp.required",totpRequired);
        yaml.set("totp.window-steps",0); yaml.set("auth.captcha-after-attempts",captcha);
        yaml.set("auth.brute-force.backoff-seconds",List.of(0));
        return PluginConfig.fromBukkitConfig(yaml);
    }
    void setup() throws Exception {
        store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",id,"secret","",NOW));
        bindings=new ExperimentalProfileBindings(); confirm(); store.installExperimentalProfileBindings(bindings);
        throttle=new AuthThrottle(store,policy::get);
        attempts=ExperimentalWebAttemptJournal.createNew(root.resolve("attempts"));
        moderationStore=new ModerationStore(root.resolve("moderation"),Logger.getAnonymousLogger());
        moderation=moderationStore.load(); assertTrue(moderationStore.save(moderation));
        security=new ExperimentalCoreWebSecurity(store,throttle,attempts,moderation,moderationStore,policy::get,i -> allowed.get(),time::get);
    }
    void confirm() {
        synchronized (store) {
            assertTrue(bindings.confirm(bindings.begin("Alice",id).orElseThrow(),store.experimentalGameCredential("Alice",id)));
        }
    }
    ExperimentalCoreWebSecurity.Proof proof(String password,String code) { return security.prepare("Alice",password,code,peer); }

    @Test void passwordAndTotpAreRequiredAndReplaysFail() throws Exception {
        setup(); assertTrue(store.enableTotp("Alice",SECRET,TotpService.getTimeStep(NOW)-1,NOW)); confirm();
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            assertNull(proof("secret",null));
            var code=TotpService.generateCode(SECRET,NOW);
            var p=proof("secret",code); assertNotNull(p);
            assertFalse(p.toString().contains("secret"));
            assertNull(proof("secret",code));
            var verified=security.consume(p); assertNotNull(verified); assertTrue(security.valid(verified));
            assertNull(security.consume(p));
            assertFalse(verified.toString().contains(id.toString()));
        }
    }
    @Test void throttleCaptchaAndRequiredEnrollmentFailClosed() throws Exception {
        setup();
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            policy.set(config(true,3)); assertNull(proof("secret",null));
            policy.set(config(false,3));
            for (int i=0;i<3;i++) assertNull(proof("wrong",null));
            assertEquals(3,throttle.totalFailures("Alice"));
            assertNull(proof("secret",null)); // CAPTCHA cannot be completed through this experiment.
            assertEquals(3,throttle.totalFailures("Alice"));
        }
    }
    @Test void delayRejectsWithoutDoingAnotherAttemptAndExpires() throws Exception {
        setup();
        var yaml=new YamlConfiguration();
        yaml.set("auth.brute-force.backoff-seconds",List.of(0,5));
        yaml.set("auth.captcha-after-attempts",0);
        policy.set(PluginConfig.fromBukkitConfig(yaml));
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            assertNull(proof("wrong",null));
            assertNull(proof("secret",null));
            assertEquals(1,throttle.totalFailures("Alice"));
            time.addAndGet(5_000);
            assertNotNull(security.consume(proof("secret",null)));
        }
    }
    @Test void webBudgetSurvivesGameSuccessAndJournalRestart() throws Exception {
        setup(); policy.set(config(false,0));
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            for (int i=0;i<5;i++) {
                assertNull(proof("wrong",null));
                throttle.registerSuccess("Alice",peer.getHostAddress()); // game success clears only game counters
            }
            assertNull(proof("secret",null));
            assertEquals(0,throttle.totalFailures("Alice"));
            attempts.close(); attempts=ExperimentalWebAttemptJournal.openExisting(root.resolve("attempts"));
            security=new ExperimentalCoreWebSecurity(store,throttle,attempts,moderation,moderationStore,policy::get,i -> allowed.get(),time::get);
            assertNull(proof("secret",null));
            time.addAndGet(600_000);
            var p=proof("secret",null); assertNotNull(p);
            attempts.close(); assertNull(security.consume(p));
        }
    }
    @Test void passwordChangesInvalidateEvidence() throws Exception {
        setup();
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            var first=security.consume(proof("secret",null)); assertNotNull(first);
            assertTrue(store.changePassword("Alice","secret","new"));
            assertFalse(security.valid(first));
            confirm(); assertNotNull(security.consume(proof("new",null)));
        }
    }
    @Test void ledgerBanAndUnbanBetweenChecksNeverRevivesEvidence() throws Exception {
        setup();
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            var first=security.consume(proof("secret",null));
            var pending=proof("secret",null);
            assertNotNull(first); assertNotNull(pending);
            moderation.ban("alice","test","Admin",NOW);
            assertNull(proof("secret",null));
            moderation.unban("ALICE","Admin",NOW+1);
            // No request occurred during the ban, but both pieces of evidence are stale.
            assertFalse(security.valid(first)); assertNull(security.consume(pending));
            var fresh=security.consume(proof("secret",null)); assertNotNull(fresh);
            moderation.restore(moderation.snapshot());
            assertFalse(security.valid(fresh));
        }
    }
    @Test void moderationFailureAndMissingDataRevokeEvidenceWithoutResurrectingIt() throws Exception {
        setup();
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            var verified=security.consume(proof("secret",null));
            var pending=proof("secret",null);
            assertNotNull(verified); assertNotNull(pending);
            var bans=moderationStore.bansFile(); byte[] saved=java.nio.file.Files.readAllBytes(bans);
            java.nio.file.Files.delete(bans);
            assertFalse(security.valid(verified)); assertNull(security.consume(pending));
            java.nio.file.Files.write(bans,saved);
            assertFalse(security.valid(verified)); assertNull(proof("secret",null),"обнаруженную потерю нельзя скрыть возвратом файла");
        }
    }
    @Test void moderationSaveInvalidatesOldEvidenceAndAcceptsFreshEvidence() throws Exception {
        setup();
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            var verified=security.consume(proof("secret",null)); var pending=proof("secret",null);
            assertNotNull(verified); assertNotNull(pending);
            assertTrue(moderationStore.save(moderation));
            assertFalse(security.valid(verified)); assertNull(security.consume(pending));
            assertNotNull(security.consume(proof("secret",null)));
        }
    }
    @Test void corruptedModerationNeverYieldsWebEvidence() throws Exception {
        setup();
        java.nio.file.Files.writeString(moderationStore.bansFile(),"schema: 1\nbans: [broken\n");
        moderation=moderationStore.load(); assertTrue(moderationStore.playerLoadFailed());
        security=new ExperimentalCoreWebSecurity(store,throttle,attempts,moderation,moderationStore,policy::get,i -> true,time::get);
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            assertNull(proof("secret",null));
        }
    }
    @Test void proofIsSingleUseAndBoundToInstanceAndPolicy() throws Exception {
        setup();
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal")); var pool=Executors.newFixedThreadPool(6)) {
            var p=proof("secret",null); assertNotNull(p);
            var other=new ExperimentalCoreWebSecurity(store,throttle,attempts,moderation,moderationStore,policy::get,i -> true,time::get);
            assertNull(other.consume(p));
            var futures=new java.util.ArrayList<java.util.concurrent.Future<ExperimentalCoreWebSecurity.Verified>>();
            for(int i=0;i<6;i++) futures.add(pool.submit(() -> security.consume(p)));
            int winners=0; ExperimentalCoreWebSecurity.Verified winner=null;
            for(var f:futures) { var v=f.get(); if(v!=null) { winners++; winner=v; } }
            assertEquals(1,winners); assertFalse(other.valid(winner));
            allowed.set(false); assertFalse(security.valid(winner)); allowed.set(true);
            policy.set(config(false,3)); assertFalse(security.valid(winner));
        }
    }
}
