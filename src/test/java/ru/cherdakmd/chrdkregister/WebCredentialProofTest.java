package ru.cherdakmd.chrdkregister;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WebCredentialProofTest {
    @TempDir Path root;
    private static final String SECRET="JBSWY3DPEHPK3PXP";
    private static final long NOW=1_800_000_000_000L;
    private final UUID alice=UUID.randomUUID();
    private RegistrationStore store() { return new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger()); }
    private RegistrationStore registered() {
        var store=store(); assertTrue(store.registerPassword("Alice",alice,"secret","",NOW)); return store;
    }
    @Test void proofRequiresGuardIsRedactedAndCanBeConsumedOnce() throws Exception {
        var store=registered();
        assertNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            assertNull(store.createExperimentalWebProof("Alice","wrong",null,NOW,0));
            var proof=store.createExperimentalWebProof("alice","secret",null,NOW,0);
            assertNotNull(proof); assertFalse(proof.toString().contains("secret")); assertFalse(proof.toString().contains(alice.toString()));
            var result=store.consumeExperimentalWebProof(proof);
            assertNotNull(result); assertEquals(alice,result.accountId()); assertEquals("Alice",result.playerName());
            assertNull(store.consumeExperimentalWebProof(proof));
        }
    }
    @Test void passwordFreezeAndFactorChangesInvalidateProofEvenIfReverted() throws Exception {
        var store=registered();
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            var passwordProof=store.createExperimentalWebProof("Alice","secret",null,NOW,0);
            assertTrue(store.changePassword("Alice","secret","new"));
            assertNull(store.consumeExperimentalWebProof(passwordProof));
            var freezeProof=store.createExperimentalWebProof("Alice","new",null,NOW,0);
            assertTrue(store.setLoginFrozen("Alice",true,NOW)); assertTrue(store.setLoginFrozen("Alice",false,NOW+1));
            assertNull(store.consumeExperimentalWebProof(freezeProof));
            var factorProof=store.createExperimentalWebProof("Alice","new",null,NOW,0);
            assertTrue(store.enableTotp("Alice",SECRET,TotpService.getTimeStep(NOW)-1,NOW));
            assertTrue(store.disableTotp("Alice"));
            assertNull(store.consumeExperimentalWebProof(factorProof));
        }
    }
    @Test void proofRequiresTotpAndOrdinaryGameUseDoesNotRevokeIt() throws Exception {
        var store=registered();
        assertTrue(store.enableTotp("Alice",SECRET,TotpService.getTimeStep(NOW)-1,NOW));
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            assertNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
            String code=TotpService.generateCode(SECRET,NOW);
            var proof=store.createExperimentalWebProof("Alice","secret",code,NOW,0);
            assertNotNull(proof); assertNull(store.createExperimentalWebProof("Alice","secret",code,NOW,0));
            long next=NOW+30_000;
            assertTrue(store.verifyTotp("Alice",TotpService.generateCode(SECRET,next),next,0));
            assertNotNull(store.consumeExperimentalWebProof(proof));
        }
    }
    @Test void duplicateIdentityExpiryGuardFailureAndRestartAreRejected() throws Exception {
        var store=registered();
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            var expired=store.createExperimentalWebProof("Alice","secret",null,NOW,0);
            assertNull(store.consumeExperimentalWebProof(expired,Long.MAX_VALUE));
            var proof=store.createExperimentalWebProof("Alice","secret",null,NOW,0);
            assertNull(store().consumeExperimentalWebProof(proof));
            assertTrue(store.registerPassword("Bob",alice,"secret","",NOW));
            assertNull(store.consumeExperimentalWebProof(proof));
            assertNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
        }
        var other=store(); var id=UUID.randomUUID(); assertTrue(other.registerPassword("Carol",id,"secret","",NOW));
        // A store without an active guard cannot issue or consume a proof.
        assertNull(other.createExperimentalWebProof("Carol","secret",null,NOW,0));
    }
    @Test void concurrentConsumptionHasExactlyOneWinner() throws Exception {
        var store=registered();
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal")); var executor=Executors.newFixedThreadPool(6)) {
            var proof=store.createExperimentalWebProof("Alice","secret",null,NOW,0); assertNotNull(proof);
            var start=new CountDownLatch(1); var futures=new java.util.ArrayList<java.util.concurrent.Future<RegistrationStore.WebVerifiedIdentity>>();
            for (int i=0; i<6; i++) futures.add(executor.submit(() -> { start.await(); return store.consumeExperimentalWebProof(proof); }));
            start.countDown(); int successes=0;
            for (var future : futures) if (future.get(5,TimeUnit.SECONDS) != null) successes++;
            assertEquals(1,successes);
        }
    }
    @Test void closedJournalPreventsProofConsumption() throws Exception {
        var store=registered(); var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"));
        var proof=store.createExperimentalWebProof("Alice","secret",null,NOW,0); assertNotNull(proof);
        guard.close(); assertNull(store.consumeExperimentalWebProof(proof));
        assertNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
    }
}
