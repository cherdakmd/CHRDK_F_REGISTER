package ru.cherdakmd.chrdkregister;

import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Account-scoped appeal identity prototype; no actual web gateway is installed. */
class ExperimentalAppealIdentityTest {
    @TempDir Path root;
    private static final long NOW=1_800_000_000_000L;
    private final UUID minecraftId=UUID.randomUUID();
    private RegistrationStore open() { return new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger()); }
    private RegistrationStore.ExperimentalAppealIdentity login(RegistrationStore store,String password) {
        return store.consumeExperimentalAppealProof(store.createExperimentalAppealProof("Alice",password,null,NOW,0));
    }
    @Test void stableIdSurvivesRestartWithoutGameLoginAndIgnoresObservedUuid() throws Exception {
        var first=open(); assertTrue(first.registerPassword("Alice",minecraftId,"secret","",NOW));
        RegistrationStore.ExperimentalAppealIdentity identity;
        try (var guard=TotpReplayBootstrap.provision(first,root.resolve("journal"))) {
            first.enableExperimentalAppealIds();
            identity=login(first,"secret"); assertNotNull(identity);
            assertNotEquals(minecraftId,identity.accountId());
            assertFalse(identity.toString().contains(identity.accountId().toString()));
        }
        var restarted=open();
        try (var guard=TotpReplayBootstrap.openRequired(restarted,root.resolve("journal"))) {
            restarted.enableExperimentalAppealIds();
            assertFalse(restarted.experimentalAppealIdentityValid(identity)); // sessions never survive Core restart
            var fresh=login(restarted,"secret"); assertNotNull(fresh);
            assertEquals(identity.accountId(),fresh.accountId());
            // A pre-auth observed UUID must never become the private appeal owner.
            restarted.recordPlayerSeen(UUID.randomUUID(),"Alice");
            assertFalse(restarted.experimentalAppealIdentityValid(fresh));
            var after=login(restarted,"secret"); assertNotNull(after);
            assertEquals(identity.accountId(),after.accountId());
        }
    }
    @Test void boundIdLookupRefreshesCurrentCoreEpochButDoesNotAuthenticate() throws Exception {
        var store=open(); assertTrue(store.registerPassword("Alice",minecraftId,"secret","",NOW));
        RegistrationStore.ExperimentalAppealIdentity first;
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            store.enableExperimentalAppealIds();
            first=login(store,"secret"); assertNotNull(first);
            assertEquals(first,store.experimentalAppealIdentityForBoundId(first.accountId()));
            assertNull(store.experimentalAppealIdentityForBoundId(minecraftId));
        }
        var restarted=open();
        try (var guard=TotpReplayBootstrap.openRequired(restarted,root.resolve("journal"))) {
            restarted.enableExperimentalAppealIds();
            var fresh=restarted.experimentalAppealIdentityForBoundId(first.accountId()); assertNotNull(fresh);
            assertEquals(first.accountId(),fresh.accountId()); assertNotEquals(first.epoch(),fresh.epoch());
            assertFalse(restarted.experimentalAppealIdentityValid(first));
            assertTrue(restarted.experimentalAppealIdentityValid(fresh));
            assertTrue(restarted.resetPassword("Alice"));
            assertNull(restarted.experimentalAppealIdentityForBoundId(first.accountId()));
        }
    }
    @Test void accountResetDoesNotTransferAppealsToNewRegistration() throws Exception {
        var store=open(); assertTrue(store.registerPassword("Alice",minecraftId,"secret","",NOW));
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            store.enableExperimentalAppealIds();
            var before=login(store,"secret"); assertNotNull(before);
            assertTrue(store.resetPassword("Alice"));
            assertTrue(store.registerPassword("Alice",minecraftId,"new-secret","",NOW));
            assertFalse(store.experimentalAppealIdentityValid(before));
            assertNull(login(store,"new-secret"),"new ID must be checkpointed and reloaded explicitly");
            store.enableExperimentalAppealIds();
            var after=login(store,"new-secret"); assertNotNull(after);
            assertNotEquals(before.accountId(),after.accountId());
        }
    }
    @Test void passwordChangeAndMissingStorageRevokeExistingEvidence() throws Exception {
        var store=open(); assertTrue(store.registerPassword("Alice",minecraftId,"secret","",NOW));
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            store.enableExperimentalAppealIds();
            var proof=store.createExperimentalAppealProof("Alice","secret",null,NOW,0); assertNotNull(proof);
            var identity=login(store,"secret"); assertNotNull(identity);
            assertTrue(store.changePassword("Alice","secret","changed"));
            assertNull(store.consumeExperimentalAppealProof(proof));
            assertFalse(store.experimentalAppealIdentityValid(identity));
            assertNull(login(store,"changed"),"security change requires a durable recheck");
            store.enableExperimentalAppealIds();
            var fresh=login(store,"changed"); assertNotNull(fresh);
            Path hash=root.resolve("core/data.json.sha256"); byte[] bytes=Files.readAllBytes(hash);
            Files.delete(hash);
            assertFalse(store.experimentalAppealIdentityValid(fresh));
            Files.write(hash,bytes);
            assertNull(login(store,"changed"),"observed storage loss requires explicit recovery");
        }
    }
    @Test void legacyAccountRequiresExplicitMigration() throws Exception {
        var store=open(); assertTrue(store.registerPassword("Alice",minecraftId,"secret","",NOW));
        Path file=root.resolve("core/data.json"), hash=root.resolve("core/data.json.sha256");
        var data=JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        data.getAsJsonObject("accounts").getAsJsonObject("alice").remove("webAccountId");
        writeSnapshot(file,hash,data.toString());
        var legacy=open();
        assertThrows(java.io.IOException.class,legacy::enableExperimentalAppealIds);
        String newId=UUID.randomUUID().toString();
        data.getAsJsonObject("accounts").getAsJsonObject("alice").addProperty("webAccountId",newId);
        writeSnapshot(file,hash,data.toString());
        var migrated=open();
        try (var guard=TotpReplayBootstrap.provision(migrated,root.resolve("journal"))) {
            migrated.enableExperimentalAppealIds();
            var identity=login(migrated,"secret"); assertNotNull(identity); assertEquals(newId,identity.accountId().toString());
        }
    }
    @Test void totpIsStillRequiredAndCannotBeReusedAfterRestart() throws Exception {
        String secret="JBSWY3DPEHPK3PXP";
        var store=open(); assertTrue(store.registerPassword("Alice",minecraftId,"secret","",NOW));
        assertTrue(store.enableTotp("Alice",secret,TotpService.getTimeStep(NOW)-1,NOW));
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            store.enableExperimentalAppealIds();
            assertNull(login(store,"secret"));
            String code=TotpService.generateCode(secret,NOW);
            var proof=store.createExperimentalAppealProof("Alice","secret",code,NOW,0);
            assertNotNull(store.consumeExperimentalAppealProof(proof));
        }
        var restarted=open();
        try (var guard=TotpReplayBootstrap.openRequired(restarted,root.resolve("journal"))) {
            restarted.enableExperimentalAppealIds();
            assertNull(restarted.createExperimentalAppealProof("Alice","secret",TotpService.generateCode(secret,NOW),NOW,0));
            assertNotNull(restarted.consumeExperimentalAppealProof(restarted.createExperimentalAppealProof(
                    "Alice","secret",TotpService.generateCode(secret,NOW+30_000),NOW+30_000,0)));
        }
    }
    @Test void isolatedWebsitePasswordProofLeavesGameTotpUntouched() throws Exception {
        String secret="JBSWY3DPEHPK3PXP";
        var store=open(); assertTrue(store.registerPassword("Alice",minecraftId,"secret","",NOW));
        assertTrue(store.enableTotp("Alice",secret,TotpService.getTimeStep(NOW)-1,NOW));
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            store.enableExperimentalAppealIds();
            assertNull(store.createExperimentalWebsitePasswordProof("Alice","wrong"));
            assertNull(store.createExperimentalWebsitePasswordProof("Unknown","secret"));
            assertNull(store.createExperimentalAppealProof("Alice","secret",null,NOW,0),
                    "The old game-factor proof must still require game TOTP");
            var proof=store.createExperimentalWebsitePasswordProof("Alice","secret");
            assertNotNull(proof); assertFalse(proof.toString().contains("secret"));
            var identity=store.consumeExperimentalWebsitePasswordProof(proof);
            assertNotNull(identity); assertTrue(store.experimentalAppealIdentityValid(identity));
            assertNull(store.consumeExperimentalWebsitePasswordProof(proof),"Proof is one-use");
            assertTrue(store.isTotpEnabled("Alice")); assertEquals(0,store.sessionCount("Alice"));
            var code=TotpService.generateCode(secret,NOW);
            assertTrue(store.verifyTotp("Alice",code,NOW,0),"Website password stage must not consume the game code");
            assertFalse(store.verifyTotp("Alice",code,NOW,0),"Game still rejects replay");
        }
    }
    @Test void isolatedWebsitePasswordProofIsInvalidatedBySecurityChange() throws Exception {
        var store=open(); assertTrue(store.registerPassword("Alice",minecraftId,"secret","",NOW));
        try (var guard=TotpReplayBootstrap.provision(store,root.resolve("journal"))) {
            store.enableExperimentalAppealIds();
            var stale=store.createExperimentalWebsitePasswordProof("Alice","secret"); assertNotNull(stale);
            var valid=store.consumeExperimentalWebsitePasswordProof(store.createExperimentalWebsitePasswordProof("Alice","secret"));
            assertNotNull(valid);
            assertTrue(store.changePassword("Alice","secret","changed"));
            assertNull(store.consumeExperimentalWebsitePasswordProof(stale));
            assertFalse(store.experimentalAppealIdentityValid(valid));
            assertNull(store.createExperimentalWebsitePasswordProof("Alice","secret"));
            assertNull(store.createExperimentalWebsitePasswordProof("Alice","changed"),"Requires a durable recheck");
            store.enableExperimentalAppealIds();
            assertNotNull(store.createExperimentalWebsitePasswordProof("Alice","changed"));
            assertTrue(store.setLoginFrozen("Alice",true,NOW+1));
            assertNull(store.createExperimentalWebsitePasswordProof("Alice","changed"));
        }
    }
    private static void writeSnapshot(Path file,Path hash,String json) throws Exception {
        Files.writeString(file,json,StandardCharsets.UTF_8);
        Files.writeString(hash,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.getBytes(StandardCharsets.UTF_8))),StandardCharsets.US_ASCII);
    }
}
