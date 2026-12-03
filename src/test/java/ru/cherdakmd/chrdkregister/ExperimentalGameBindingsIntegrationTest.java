package ru.cherdakmd.chrdkregister;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Runs the actual AccessManager join, password and TOTP handlers with mocked Bukkit. */
class ExperimentalGameBindingsIntegrationTest {
    @TempDir Path directory;
    private static final String SECRET="JBSWY3DPEHPK3PXP";
    private final UUID id=UUID.randomUUID();

    private final class Fixture implements AutoCloseable {
        final RegistrationStore store;
        final ExperimentalProfileBindings bindings=new ExperimentalProfileBindings();
        final ExperimentalGameBindings game;
        final AccessManager access;
        final Player player=mock(Player.class);
        final RegisterPlugin plugin=mock(RegisterPlugin.class);
        final MockedStatic<Bukkit> bukkit;
        final MockedStatic<io.papermc.paper.registry.RegistryAccess> registryAccess;
        Fixture(boolean totp, int sessionMinutes, boolean restoreSession) { this(totp, sessionMinutes, restoreSession, true, false); }
        Fixture(boolean totp, int sessionMinutes, boolean restoreSession, boolean registered, boolean requiredTotp) {
            this(totp, sessionMinutes, restoreSession, registered, requiredTotp, true);
        }
        Fixture(boolean totp, int sessionMinutes, boolean restoreSession, boolean registered, boolean requiredTotp, boolean installObserver) {
            var yaml=new YamlConfiguration();
            yaml.set("auth.session-minutes",sessionMinutes); yaml.set("auth.dialogs",false);
            yaml.set("totp.required",requiredTotp);
            yaml.set("anti-multialt.enabled",false); yaml.set("ranks.enabled",false);
            yaml.set("reward-boost.welcome-hours",0);
            var config=PluginConfig.fromBukkitConfig(yaml);
            when(plugin.getDataFolder()).thenReturn(directory.toFile());
            when(plugin.getName()).thenReturn("CHRDK_Core"); when(plugin.namespace()).thenReturn("chrdk_core");
            when(plugin.getConfig()).thenReturn(yaml);
            when(plugin.externalHooks()).thenReturn(mock(ExternalHooks.class));
            var location=mock(Location.class); when(location.clone()).thenReturn(location);
            when(player.getName()).thenReturn("Alice"); when(player.getUniqueId()).thenReturn(id);
            when(player.isOnline()).thenReturn(true); when(player.getLocation()).thenReturn(location);
            var inventory=mock(org.bukkit.inventory.PlayerInventory.class);
            when(inventory.getContents()).thenReturn(new org.bukkit.inventory.ItemStack[0]);
            when(player.getInventory()).thenReturn(inventory);
            when(player.getAddress()).thenReturn(new InetSocketAddress("192.0.2.7",25565));
            store=new RegistrationStore(directory,Logger.getAnonymousLogger());
            if (registered) assertTrue(store.registerPassword("Alice",id,"secret123",restoreSession ? "192.0.2.7" : "",System.currentTimeMillis()));
            if (restoreSession || !registered) store.grantPassManual("Alice",System.currentTimeMillis(),86_400_000L);
            if (totp) assertTrue(store.enableTotp("Alice",SECRET,TotpService.getTimeStep(System.currentTimeMillis())-1,System.currentTimeMillis()));
            var messages=Messages.from(getClass().getResourceAsStream("/messages.yml"),null,Logger.getAnonymousLogger());
            bukkit=mockStatic(Bukkit.class); bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));
            registryAccess=mockStatic(io.papermc.paper.registry.RegistryAccess.class);
            var registryProvider=mock(io.papermc.paper.registry.RegistryAccess.class, invocation -> {
                if (!invocation.getMethod().getName().equals("getRegistry")) return null;
                return java.lang.reflect.Proxy.newProxyInstance(org.bukkit.Registry.class.getClassLoader(),
                        new Class<?>[]{org.bukkit.Registry.class}, (proxy, method, args) -> {
                            if (method.getName().equals("getOrThrow") || method.getName().equals("get"))
                                return java.lang.reflect.Proxy.newProxyInstance(org.bukkit.Sound.class.getClassLoader(),
                                        new Class<?>[]{org.bukkit.Sound.class}, (p, m, a) -> null);
                            if (method.getName().equals("iterator")) return java.util.Collections.emptyIterator();
                            return null;
                        });
            });
            registryAccess.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(registryProvider);
            try {
                access=new AccessManager(plugin,config,store,new DonatePayClient(config),messages,Logger.getAnonymousLogger());
                game=new ExperimentalGameBindings(store,bindings);
                if (installObserver) access.installExperimentalGameBindings(game);
            } catch (RuntimeException | Error error) { registryAccess.close(); bukkit.close(); throw error; }
        }
        @Override public void close() { registryAccess.close(); bukkit.close(); }
    }

    @Test void websiteBindingNeedsFreshCompletedExactGameConnectionAndCurrentIdentity() throws Exception {
        try (var f=new Fixture(false,0,false)) {
            f.store.flushBlocking();
            try (var checkpoint=f.store.provisionWebSecurityState(directory.resolve("website-checkpoint"));
                 var guard=TotpReplayBootstrap.provision(f.store,directory.resolve("website-replay"))) {
                var bridge=new ExperimentalGameWebsiteBinding(f.store,f.access,f.game);
                f.access.onPlayerJoin(f.player);
                assertNull(bridge.principalFor(f.player));
                f.access.handleLoginCommand(f.player,"secret123");
                var principal=bridge.principalFor(f.player); assertNotNull(principal);
                assertEquals("Alice",principal.playerName()); assertNotEquals(id,principal.accountId());
                assertNull(bridge.principalFor(mock(Player.class)));
                assertTrue(f.store.changePassword("Alice","secret123","new-secret"));
                assertNull(bridge.principalFor(f.player));
            }
        }
    }
    @Test void websiteBindingWaitsForGameTotpAndRejectsDisconnectAndIpRestore() throws Exception {
        try (var f=new Fixture(true,0,false)) {
            f.store.flushBlocking();
            try (var checkpoint=f.store.provisionWebSecurityState(directory.resolve("website-checkpoint"));
                 var guard=TotpReplayBootstrap.provision(f.store,directory.resolve("website-replay"))) {
                var bridge=new ExperimentalGameWebsiteBinding(f.store,f.access,f.game);
                f.access.onPlayerJoin(f.player); f.access.handleLoginCommand(f.player,"secret123");
                assertNull(bridge.principalFor(f.player));
                f.access.handleTwoFactorLoginCode(f.player,TotpService.generateCode(SECRET,System.currentTimeMillis()));
                assertNotNull(bridge.principalFor(f.player));
                f.access.onPlayerQuit(f.player); assertNull(bridge.principalFor(f.player));
            }
        }
    }
    @Test void restoredIpSessionAloneCannotIssueWebsiteBinding() throws Exception {
        try (var f=new Fixture(false,30,true)) {
            f.store.flushBlocking();
            try (var checkpoint=f.store.provisionWebSecurityState(directory.resolve("website-checkpoint"));
                 var guard=TotpReplayBootstrap.provision(f.store,directory.resolve("website-replay"))) {
                var bridge=new ExperimentalGameWebsiteBinding(f.store,f.access,f.game);
                f.access.onPlayerJoin(f.player);
                assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
                assertNull(bridge.principalFor(f.player));
            }
        }
    }
    @Test void actualPasswordLoginConfirmsOnlyAfterCompletion() {
        try (var f=new Fixture(false,0,false)) {
            f.access.onPlayerJoin(f.player);
            assertTrue(f.bindings.resolve("Alice").isEmpty());
            assertTrue(f.access.handleLoginCommand(f.player,"secret123"));
            assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
            assertEquals(id,f.bindings.resolve("Alice").orElseThrow().id());
        }
    }
    @Test void realGameEvidenceCannotAuthorizeNewProofAfterAccountChange() throws Exception {
        try (var f=new Fixture(false,0,false)) {
            f.store.installExperimentalProfileBindings(f.bindings);
            try (var guard=TotpReplayBootstrap.provision(f.store,directory.resolve("journal"))) {
                f.access.onPlayerJoin(f.player);
                f.access.handleLoginCommand(f.player,"secret123");
                var proof=f.store.createExperimentalWebProof("Alice","secret123",null,System.currentTimeMillis(),0);
                assertNotNull(proof);
                var identity=f.store.consumeExperimentalWebProof(proof);
                assertNotNull(identity);
                assertTrue(f.store.changePassword("Alice","secret123","new-secret"));
                assertFalse(f.store.experimentalWebIdentityValid(identity.accountId(),identity.playerName(),identity.securityRevision(),identity.coreEpoch()));
                assertNull(f.store.createExperimentalWebProof("Alice","new-secret",null,System.currentTimeMillis(),0));
                f.access.onPlayerQuit(f.player);
                f.access.onPlayerJoin(f.player);
                f.access.handleLoginCommand(f.player,"new-secret");
                assertNotNull(f.store.createExperimentalWebProof("Alice","new-secret",null,System.currentTimeMillis(),0));
            }
        }
    }
    @Test void actualRegistrationConfirmsOnlyAfterCompletion() {
        try (var f=new Fixture(false,0,false,false,false)) {
            f.access.onPlayerJoin(f.player);
            assertEquals(AccessManager.PlayerStage.NEEDS_REGISTER,f.access.getStage(f.player));
            assertTrue(f.access.handleRegisterCommand(f.player,"Safe-Secret-9876","Safe-Secret-9876"));
            assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
            assertEquals(id,f.bindings.resolve("Alice").orElseThrow().id());
        }
    }
    @Test void registrationWithRequiredEnrollmentConfirmsAfterTotp() {
        try (var f=new Fixture(false,0,false,false,true)) {
            f.access.onPlayerJoin(f.player);
            assertTrue(f.access.handleRegisterCommand(f.player,"Safe-Secret-9876","Safe-Secret-9876"));
            assertEquals(AccessManager.PlayerStage.NEEDS_2FA_SETUP,f.access.getStage(f.player));
            assertTrue(f.bindings.resolve("Alice").isEmpty());
            String secret=f.access.getPendingTotpSecret(id).orElseThrow();
            assertTrue(f.access.handleTwoFactorConfirmSetup(f.player,TotpService.generateCode(secret,System.currentTimeMillis())));
            assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
            assertEquals(id,f.bindings.resolve("Alice").orElseThrow().id());
        }
    }
    @Test void passwordLoginWithRequiredEnrollmentConfirmsAfterTotp() {
        try (var f=new Fixture(false,0,false,true,true)) {
            f.access.onPlayerJoin(f.player);
            f.access.handleLoginCommand(f.player,"secret123");
            assertEquals(AccessManager.PlayerStage.NEEDS_2FA_SETUP,f.access.getStage(f.player));
            assertTrue(f.bindings.resolve("Alice").isEmpty());
            String secret=f.access.getPendingTotpSecret(id).orElseThrow();
            f.access.handleTwoFactorConfirmSetup(f.player,TotpService.generateCode(secret,System.currentTimeMillis()));
            assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
            assertEquals(id,f.bindings.resolve("Alice").orElseThrow().id());
        }
    }
    @Test void passwordChangedBeforeRequiredEnrollmentDoesNotRefreshEvidence() {
        try (var f=new Fixture(false,0,false,true,true)) {
            f.access.onPlayerJoin(f.player);
            f.access.handleLoginCommand(f.player,"secret123");
            assertEquals(AccessManager.PlayerStage.NEEDS_2FA_SETUP,f.access.getStage(f.player));
            assertTrue(f.store.changePassword("Alice","secret123","new-secret"));
            String secret=f.access.getPendingTotpSecret(id).orElseThrow();
            f.access.handleTwoFactorConfirmSetup(f.player,TotpService.generateCode(secret,System.currentTimeMillis()));
            assertTrue(f.store.isTotpEnabled("Alice"));
            assertTrue(f.bindings.resolve("Alice").isEmpty());
        }
    }
    @Test void ipRestorationWithRequiredEnrollmentDoesNotCreatePasswordEvidence() {
        try (var f=new Fixture(false,30,true,true,true)) {
            f.access.onPlayerJoin(f.player);
            assertEquals(AccessManager.PlayerStage.NEEDS_2FA_SETUP,f.access.getStage(f.player));
            String secret=f.access.getPendingTotpSecret(id).orElseThrow();
            f.access.handleTwoFactorConfirmSetup(f.player,TotpService.generateCode(secret,System.currentTimeMillis()));
            assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
            assertTrue(f.bindings.resolve("Alice").isEmpty());
        }
    }
    @Test void actualTotpLoginWaitsForSecondFactor() {
        try (var f=new Fixture(true,0,false)) {
            f.access.onPlayerJoin(f.player);
            assertTrue(f.access.handleLoginCommand(f.player,"secret123"));
            assertEquals(AccessManager.PlayerStage.NEEDS_2FA,f.access.getStage(f.player));
            assertTrue(f.bindings.resolve("Alice").isEmpty());
            assertTrue(f.access.handleTwoFactorLoginCode(f.player,TotpService.generateCode(SECRET,System.currentTimeMillis())));
            assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
            assertEquals(id,f.bindings.resolve("Alice").orElseThrow().id());
        }
    }
    @Test void changedPasswordBetweenGameFactorsCannotConfirmOldBinding() {
        try (var f=new Fixture(true,0,false)) {
            f.access.onPlayerJoin(f.player);
            assertTrue(f.access.handleLoginCommand(f.player,"secret123"));
            assertTrue(f.store.changePassword("Alice","secret123","new-secret"));
            assertTrue(f.access.handleTwoFactorLoginCode(f.player,TotpService.generateCode(SECRET,System.currentTimeMillis())));
            assertTrue(f.bindings.resolve("Alice").isEmpty());
        }
    }
    @Test void legacySocialFactorDoesNotBlockPasswordOrRemoveState() throws Exception {
        var file=directory.resolve("vk-second-factor.json");
        String legacy="{\"schema\":1,\"accounts\":{\"alice\":77}}";
        java.nio.file.Files.writeString(file,legacy);
        try (var f=new Fixture(false,0,false)) {
            f.access.onPlayerJoin(f.player);
            assertTrue(f.access.handleLoginCommand(f.player,"secret123"));
            assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
            assertEquals(id,f.bindings.resolve("Alice").orElseThrow().id());
        }
        assertEquals(legacy,java.nio.file.Files.readString(file));
    }
    @Test void legacySocialFactorStillRequiresExistingTotp() throws Exception {
        java.nio.file.Files.writeString(directory.resolve("vk-second-factor.json"),"{\"schema\":1,\"accounts\":{\"alice\":77}}");
        try (var f=new Fixture(true,0,false)) {
            f.access.onPlayerJoin(f.player);
            assertTrue(f.access.handleLoginCommand(f.player,"secret123"));
            assertEquals(AccessManager.PlayerStage.NEEDS_2FA,f.access.getStage(f.player));
            assertTrue(f.access.handleTwoFactorLoginCode(f.player,TotpService.generateCode(SECRET,System.currentTimeMillis())));
            assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
        }
    }
    @Test void restoredIpSessionIsNotAConfirmedBinding() {
        try (var f=new Fixture(false,30,true)) {
            f.access.onPlayerJoin(f.player);
            assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
            assertTrue(f.bindings.resolve("Alice").isEmpty());
        }
    }
    @Test void changeAfterEnrollmentBeforeCompletionRejectsRefreshedEvidence() {
        var store=new RegistrationStore(directory,Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",id,"secret123","",System.currentTimeMillis()));
        var bindings=new ExperimentalProfileBindings();
        var observer=new ExperimentalGameBindings(store,bindings);
        var player=mock(Player.class);
        when(player.getName()).thenReturn("Alice"); when(player.getUniqueId()).thenReturn(id);
        when(player.isOnline()).thenReturn(true);
        observer.join(player);
        synchronized (store) {
            assertTrue(store.verifyPassword("Alice","secret123"));
            observer.passwordVerified(player);
        }
        assertTrue(observer.enableRequiredTotp(player,SECRET,1,System.currentTimeMillis()));
        assertTrue(store.changePassword("Alice","secret123","new-secret"));
        observer.completed(player);
        assertTrue(bindings.resolve("Alice").isEmpty());
    }
    @Test void disconnectWhileEnrollmentWaitsForCoreCannotReviveAttempt() throws Exception {
        var store=new RegistrationStore(directory,Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",id,"secret123","",System.currentTimeMillis()));
        var bindings=new ExperimentalProfileBindings();
        var observer=new ExperimentalGameBindings(store,bindings);
        var player=mock(Player.class);
        when(player.getName()).thenReturn("Alice"); when(player.getUniqueId()).thenReturn(id);
        when(player.isOnline()).thenReturn(true);
        observer.join(player);
        synchronized (store) {
            assertTrue(store.verifyPassword("Alice","secret123"));
            observer.passwordVerified(player);
        }
        var started=new java.util.concurrent.CountDownLatch(1);
        try (var executor=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            java.util.concurrent.Future<Boolean> result;
            synchronized (store) {
                result=executor.submit(() -> { started.countDown(); return observer.enableRequiredTotp(player,SECRET,1,System.currentTimeMillis()); });
                assertTrue(started.await(5,java.util.concurrent.TimeUnit.SECONDS));
                observer.disconnect(player);
            }
            assertTrue(result.get(5,java.util.concurrent.TimeUnit.SECONDS));
            observer.completed(player);
            assertTrue(bindings.resolve("Alice").isEmpty());
        }
    }
    @Test void wrongPasswordAndDisconnectedPlayerNeverConfirm() {
        try (var f=new Fixture(false,0,false)) {
            f.access.onPlayerJoin(f.player);
            assertTrue(f.access.handleLoginCommand(f.player,"wrong"));
            assertTrue(f.bindings.resolve("Alice").isEmpty());
            f.access.onPlayerQuit(f.player);
            assertTrue(f.bindings.resolve("Alice").isEmpty());
        }
    }
    @Test void namelessFenceRequiresFreshPasswordAndExactLiveConnection() {
        try (var f=new Fixture(false,0,false,true,false,false)) {
            f.access.onPlayerJoin(f.player);
            assertFalse(f.access.namelessFreshLoginAllowed(f.player));
            f.access.handleLoginCommand(f.player,"secret123");
            assertTrue(f.access.namelessFreshLoginAllowed(f.player));
            var other=mock(Player.class);
            when(other.getName()).thenReturn("Alice"); when(other.getUniqueId()).thenReturn(id);
            when(other.isOnline()).thenReturn(true);
            assertFalse(f.access.namelessFreshLoginAllowed(other));
            assertTrue(f.store.changePassword("Alice","secret123","changed-password"));
            assertFalse(f.access.namelessFreshLoginAllowed(f.player));
        }
    }
    @Test void namelessFenceDeniesIpRestoreEvenAfterSecondFactor() {
        try (var f=new Fixture(true,30,true,true,false,false)) {
            f.access.onPlayerJoin(f.player);
            assertFalse(f.access.namelessFreshLoginAllowed(f.player));
            f.access.handleTwoFactorLoginCode(f.player,TotpService.generateCode(SECRET,System.currentTimeMillis()));
            assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
            assertFalse(f.access.namelessFreshLoginAllowed(f.player));
        }
    }
    @Test void namelessFenceAllowsPasswordOnlyAfterTotpAndRevokesOnLogout() {
        try (var f=new Fixture(true,0,false,true,false,false)) {
            f.access.onPlayerJoin(f.player);
            f.access.handleLoginCommand(f.player,"secret123");
            assertFalse(f.access.namelessFreshLoginAllowed(f.player));
            f.access.handleTwoFactorLoginCode(f.player,TotpService.generateCode(SECRET,System.currentTimeMillis()));
            assertTrue(f.access.namelessFreshLoginAllowed(f.player));
            f.access.handleLogoutCommand(f.player);
            assertFalse(f.access.namelessFreshLoginAllowed(f.player));
        }
    }
    @Test void namelessFenceRetainsFreshPasswordThroughRequiredEnrollment() {
        try (var f=new Fixture(false,0,false,true,true,false)) {
            f.access.onPlayerJoin(f.player);
            f.access.handleLoginCommand(f.player,"secret123");
            assertFalse(f.access.namelessFreshLoginAllowed(f.player));
            String secret=f.access.getPendingTotpSecret(id).orElseThrow();
            f.access.handleTwoFactorConfirmSetup(f.player,TotpService.generateCode(secret,System.currentTimeMillis()));
            assertTrue(f.access.namelessFreshLoginAllowed(f.player));
            f.access.onPlayerQuit(f.player);
            assertFalse(f.access.namelessFreshLoginAllowed(f.player));
        }
    }
    @Test void namelessFenceDoesNotTurnIpSessionEnrollmentIntoPasswordProof() {
        try (var f=new Fixture(false,30,true,true,true,false)) {
            f.access.onPlayerJoin(f.player);
            assertFalse(f.access.namelessFreshLoginAllowed(f.player));
            String secret=f.access.getPendingTotpSecret(id).orElseThrow();
            f.access.handleTwoFactorConfirmSetup(f.player,TotpService.generateCode(secret,System.currentTimeMillis()));
            assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
            assertFalse(f.access.namelessFreshLoginAllowed(f.player));
        }
    }

    @Test void namelessFenceDeniesRestoredIpWithoutTotpAndClearsOnQuit() {
        try (var f=new Fixture(false,30,true,true,false,false)) {
            f.access.onPlayerJoin(f.player);
            assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
            assertFalse(f.access.namelessFreshLoginAllowed(f.player));
            f.access.onPlayerQuit(f.player);
            assertFalse(f.access.namelessFreshLoginAllowed(f.player));
        }
    }
    @Test void namelessFenceAcceptsActualNewRegistrationAfterAdmission() {
        try (var f=new Fixture(false,0,false,false,false,false)) {
            f.access.onPlayerJoin(f.player);
            assertFalse(f.access.namelessFreshLoginAllowed(f.player));
            f.access.handleRegisterCommand(f.player,"Safe-Secret-9876","Safe-Secret-9876");
            assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
            assertTrue(f.access.namelessFreshLoginAllowed(f.player));
        }
    }
    @Test void namelessFenceInvalidatesWhenTwoFactorIsReset() {
        try (var f=new Fixture(true,0,false,true,false,false)) {
            f.access.onPlayerJoin(f.player);
            f.access.handleLoginCommand(f.player,"secret123");
            f.access.handleTwoFactorLoginCode(f.player,TotpService.generateCode(SECRET,System.currentTimeMillis()));
            assertTrue(f.access.namelessFreshLoginAllowed(f.player));
            assertTrue(f.store.disableTotp("Alice"));
            assertFalse(f.access.namelessFreshLoginAllowed(f.player));
        }
    }

    @Test void logoutAllowsFreshLoginWithoutPassWhenPassGateIsDisabled() {
        try (var f=new Fixture(false,0,false,true,false,false)) {
            f.access.onPlayerJoin(f.player);
            f.access.handleLoginCommand(f.player,"secret123");
            assertTrue(f.access.namelessFreshLoginAllowed(f.player));
            assertFalse(f.store.hasActivePass("Alice",System.currentTimeMillis()));
            clearInvocations(f.player);
            f.access.handleLogoutCommand(f.player);
            verify(f.player).closeInventory();
            assertEquals(AccessManager.PlayerStage.NEEDS_LOGIN,f.access.getStage(f.player));
            assertFalse(f.access.namelessFreshLoginAllowed(f.player));
            f.access.handleLoginCommand(f.player,"secret123");
            assertTrue(f.access.namelessFreshLoginAllowed(f.player));
        }
    }

}
