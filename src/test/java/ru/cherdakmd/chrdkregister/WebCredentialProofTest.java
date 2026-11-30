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
    private ExperimentalProfileBindings installed;
    private RegistrationStore store() { return new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger()); }
    // Synthetic test setup only: this is not evidence that a game login occurred.
    private void confirm(RegistrationStore store, ExperimentalProfileBindings bindings) {
        synchronized (store) {
            var credential=store.experimentalGameCredential("Alice",alice);
            assertNotNull(credential);
            assertTrue(bindings.confirm(bindings.begin("Alice",alice).orElseThrow(),credential));
        }
    }
    private RegistrationStore registered() {
        var store=store(); assertTrue(store.registerPassword("Alice",alice,"secret","",NOW));
        installed = new ExperimentalProfileBindings();
        confirm(store,installed);
        store.installExperimentalProfileBindings(installed);
        return store;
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
            assertNull(store.createExperimentalWebProof("Alice","new",null,NOW,0));
            confirm(store,installed);
            var freezeProof=store.createExperimentalWebProof("Alice","new",null,NOW,0);
            assertTrue(store.setLoginFrozen("Alice",true,NOW)); assertTrue(store.setLoginFrozen("Alice",false,NOW+1));
            assertNull(store.consumeExperimentalWebProof(freezeProof));
            assertNull(store.createExperimentalWebProof("Alice","new",null,NOW,0));
            confirm(store,installed);
            var factorProof=store.createExperimentalWebProof("Alice","new",null,NOW,0);
            assertTrue(store.enableTotp("Alice",SECRET,TotpService.getTimeStep(NOW)-1,NOW));
            assertTrue(store.disableTotp("Alice"));
            assertNull(store.consumeExperimentalWebProof(factorProof));
            assertNull(store.createExperimentalWebProof("Alice","new",null,NOW,0));
            confirm(store,installed);
            assertNotNull(store.createExperimentalWebProof("Alice","new",null,NOW,0));
        }
    }
    @Test void proofRequiresTotpAndOrdinaryGameUseDoesNotRevokeIt() throws Exception {
        var store=registered();
        assertTrue(store.enableTotp("Alice",SECRET,TotpService.getTimeStep(NOW)-1,NOW));
        confirm(store,installed);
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
    @Test void evidenceFromAnotherCoreInstanceCannotAuthorize() throws Exception {
        var store=store();
        var other=new RegistrationStore(root.resolve("other"),Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",alice,"secret","",NOW));
        assertTrue(other.registerPassword("Alice",alice,"secret","",NOW));
        var bindings=new ExperimentalProfileBindings();
        var foreign=other.experimentalGameCredential("Alice",alice);
        assertNotNull(foreign);
        assertTrue(bindings.confirm(bindings.begin("Alice",alice).orElseThrow(),foreign));
        store.installExperimentalProfileBindings(bindings);
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            assertNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
            confirm(store,bindings);
            assertNotNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
        }
    }
    @Test void temporaryDuplicateUuidCannotRevivePriorGameEvidence() throws Exception {
        var store=registered();
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            var proof=store.createExperimentalWebProof("Alice","secret",null,NOW,0);
            assertNotNull(proof);
            assertTrue(store.registerPassword("Bob",alice,"other-secret","",NOW));
            assertNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
            assertTrue(store.resetPassword("Bob"));
            assertNull(store.consumeExperimentalWebProof(proof));
            assertNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
            confirm(store,installed);
            assertNotNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
        }
    }
    @Test void observedDuplicateUuidCannotRevivePriorGameEvidence() throws Exception {
        var store=registered();
        UUID bob=UUID.randomUUID();
        assertTrue(store.registerPassword("Bob",bob,"other-secret","",NOW));
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            assertNotNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
            store.recordPlayerSeen(alice,"Bob");
            assertNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
            store.recordPlayerSeen(bob,"Bob");
            assertNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
            confirm(store,installed);
            assertNotNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
        }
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
    @Test void observedUuidCannotReplaceConfirmedBindingAndRevocationInvalidatesProofAndIdentity() throws Exception {
        var store=store(); assertTrue(store.registerPassword("Alice",alice,"secret","",NOW));
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            // Registration and the pre-auth observed UUID alone are insufficient.
            assertNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
            var bindings=new ExperimentalProfileBindings();
            store.installExperimentalProfileBindings(bindings);
            var pending=bindings.begin("Alice",alice).orElseThrow();
            assertNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
            // Model-only confirmation is not sufficient for a proof.
            assertTrue(bindings.confirm(pending));
            assertNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
            confirm(store,bindings); // Synthetic trusted success for this unit test only.
            var identity=store.consumeExperimentalWebProof(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
            assertNotNull(identity);
            assertTrue(store.experimentalWebIdentityValid(identity.accountId(),identity.playerName(),identity.securityRevision(),identity.coreEpoch()));
            var stale=store.createExperimentalWebProof("Alice","secret",null,NOW,0);
            bindings.invalidate("Alice");
            assertNull(store.consumeExperimentalWebProof(stale));
            assertFalse(store.experimentalWebIdentityValid(identity.accountId(),identity.playerName(),identity.securityRevision(),identity.coreEpoch()));
            confirm(store,bindings);
            assertFalse(store.experimentalWebIdentityValid(identity.accountId(),identity.playerName(),identity.securityRevision(),identity.coreEpoch()));
            var fresh=store.consumeExperimentalWebProof(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
            assertNotNull(fresh); assertNotEquals(identity.coreEpoch(),fresh.coreEpoch());
            UUID unverified=UUID.randomUUID();
            store.recordPlayerSeen(unverified,"Alice"); // This happens before full game authentication.
            assertNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
            assertFalse(store.experimentalWebIdentityValid(fresh.accountId(),fresh.playerName(),fresh.securityRevision(),fresh.coreEpoch()));
            store.recordPlayerSeen(alice,"Alice"); // An unverified change back must not revive old evidence.
            assertNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
            assertFalse(store.experimentalWebIdentityValid(fresh.accountId(),fresh.playerName(),fresh.securityRevision(),fresh.coreEpoch()));
            confirm(store,bindings);
            assertNotNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
        }
    }
    @Test void closedJournalPreventsProofConsumption() throws Exception {
        var store=registered(); var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"));
        var proof=store.createExperimentalWebProof("Alice","secret",null,NOW,0); assertNotNull(proof);
        guard.close(); assertNull(store.consumeExperimentalWebProof(proof));
        assertNull(store.createExperimentalWebProof("Alice","secret",null,NOW,0));
    }
}
