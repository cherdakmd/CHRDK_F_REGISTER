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
        final AccessManager access;
        final Player player=mock(Player.class);
        final RegisterPlugin plugin=mock(RegisterPlugin.class);
        final MockedStatic<Bukkit> bukkit;
        final MockedStatic<io.papermc.paper.registry.RegistryAccess> registryAccess;
        Fixture(boolean totp, int sessionMinutes, boolean restoreSession) { this(totp, sessionMinutes, restoreSession, true, false); }
        Fixture(boolean totp, int sessionMinutes, boolean restoreSession, boolean registered, boolean requiredTotp) {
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
                access.installExperimentalGameBindings(new ExperimentalGameBindings(store,bindings));
            } catch (RuntimeException | Error error) { registryAccess.close(); bukkit.close(); throw error; }
        }
        @Override public void close() { registryAccess.close(); bukkit.close(); }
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
    @Test void vkLoginWaitsForDeliveredCodeButExperimentStillRefusesBinding() throws Exception {
        java.nio.file.Files.writeString(directory.resolve("vk-second-factor.json"), "{\"schema\":1,\"accounts\":{\"alice\":77}}");
        try (var f=new Fixture(false,0,false)) {
            var scheduler=mock(org.bukkit.scheduler.BukkitScheduler.class);
            when(f.plugin.isEnabled()).thenReturn(true);
            when(scheduler.runTask(eq(f.plugin),any(Runnable.class))).thenAnswer(invocation -> {
                invocation.getArgument(1,Runnable.class).run();
                return mock(org.bukkit.scheduler.BukkitTask.class);
            });
            f.bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            var code=new java.util.concurrent.atomic.AtomicReference<String>();
            f.access.registerVkCodeDelivery((recipient,name,value,purpose,ack) -> {
                assertEquals(77,recipient); assertEquals("Alice",name); assertEquals("LOGIN",purpose);
                code.set(value); ack.accept(true);
            });
            f.access.onPlayerJoin(f.player);
            f.access.handleLoginCommand(f.player,"secret123");
            assertTrue(f.access.vkLoginPending(f.player));
            assertEquals(AccessManager.PlayerStage.NEEDS_2FA,f.access.getStage(f.player));
            assertTrue(f.bindings.resolve("Alice").isEmpty());
            assertNotNull(code.get());
            f.access.handleTwoFactorLoginCode(f.player,code.get());
            assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
            assertTrue(f.bindings.resolve("Alice").isEmpty()); // VK transitions are deliberately not trusted yet.
        }
    }
    @Test void realVkQueueInvalidatesCompositeEvidenceBeforeAsyncCommit() throws Exception {
        java.nio.file.Files.writeString(directory.resolve("vk-second-factor.json"),"{\"schema\":1,\"accounts\":{}}");
        try (var f=new Fixture(false,0,false);
             var attempts=ExperimentalWebAttemptJournal.createNew(directory.resolve("web-attempts"))) {
            f.store.installExperimentalProfileBindings(f.bindings);
            try (var guard=TotpReplayBootstrap.provision(f.store,directory.resolve("journal"))) {
                var scheduler=mock(org.bukkit.scheduler.BukkitScheduler.class);
                when(f.plugin.isEnabled()).thenReturn(true);
                when(scheduler.runTask(eq(f.plugin),any(Runnable.class))).thenAnswer(invocation -> {
                    invocation.getArgument(1,Runnable.class).run(); return mock(org.bukkit.scheduler.BukkitTask.class);
                });
                var queued=new java.util.concurrent.atomic.AtomicReference<Runnable>();
                when(scheduler.runTaskAsynchronously(eq(f.plugin),any(Runnable.class))).thenAnswer(invocation -> {
                    queued.set(invocation.getArgument(1,Runnable.class)); return mock(org.bukkit.scheduler.BukkitTask.class);
                });
                f.bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
                var code=new java.util.concurrent.atomic.AtomicReference<String>();
                f.access.registerVkCodeDelivery((recipient,name,value,purpose,ack) -> { code.set(value); ack.accept(true); });
                f.access.onPlayerJoin(f.player); f.access.handleLoginCommand(f.player,"secret123");
                assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
                var security=f.access.experimentalWebSecurity(attempts,new ModerationLedger(),identity -> true,System::currentTimeMillis);
                var peer=java.net.InetAddress.getLoopbackAddress();
                var proof=security.prepare("Alice","secret123",null,peer);
                var verified=security.consume(security.prepare("Alice","secret123",null,peer));
                assertNotNull(proof); assertNotNull(verified); assertTrue(security.valid(verified));
                assertTrue(f.access.requestVkTwoFactor(f.player,77,true)); assertNotNull(code.get());
                assertTrue(f.access.confirmVkTwoFactor(f.player,77,code.get())); assertNotNull(queued.get());
                // The actual AccessManager has queued a write, but it has not reached VkSecondFactor.commit yet.
                assertTrue(f.access.vkTwoFactorEnabled("Alice"));
                assertFalse(security.valid(verified)); assertNull(security.consume(proof));
                assertNull(security.prepare("Alice","secret123",null,peer));
                queued.get().run();
                assertTrue(f.access.vkTwoFactorEnabled("Alice"));
                assertFalse(security.valid(verified)); assertNull(security.prepare("Alice","secret123",null,peer));
            }
        }
    }
    @Test void vkSchedulerFailureKeepsGamePendingAndRejectsWebEvidence() throws Exception {
        java.nio.file.Files.writeString(directory.resolve("vk-second-factor.json"),"{\"schema\":1,\"accounts\":{}}");
        try (var f=new Fixture(false,0,false);
             var attempts=ExperimentalWebAttemptJournal.createNew(directory.resolve("web-attempts"))) {
            f.store.installExperimentalProfileBindings(f.bindings);
            try (var guard=TotpReplayBootstrap.provision(f.store,directory.resolve("journal"))) {
                var scheduler=mock(org.bukkit.scheduler.BukkitScheduler.class);
                when(f.plugin.isEnabled()).thenReturn(true);
                when(scheduler.runTask(eq(f.plugin),any(Runnable.class))).thenAnswer(invocation -> {
                    invocation.getArgument(1,Runnable.class).run(); return mock(org.bukkit.scheduler.BukkitTask.class);
                });
                when(scheduler.runTaskAsynchronously(eq(f.plugin),any(Runnable.class))).thenThrow(new IllegalStateException("scheduler unavailable"));
                f.bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
                var code=new java.util.concurrent.atomic.AtomicReference<String>();
                f.access.registerVkCodeDelivery((recipient,name,value,purpose,ack) -> { code.set(value); ack.accept(true); });
                f.access.onPlayerJoin(f.player); f.access.handleLoginCommand(f.player,"secret123");
                var security=f.access.experimentalWebSecurity(attempts,new ModerationLedger(),identity -> true,System::currentTimeMillis);
                var peer=java.net.InetAddress.getLoopbackAddress();
                var verified=security.consume(security.prepare("Alice","secret123",null,peer)); assertNotNull(verified);
                assertTrue(f.access.requestVkTwoFactor(f.player,77,true));
                assertTrue(f.access.confirmVkTwoFactor(f.player,77,code.get()));
                assertTrue(f.access.vkTwoFactorEnabled("Alice"));
                assertFalse(security.valid(verified)); assertNull(security.prepare("Alice","secret123",null,peer));
            }
        }
    }
    @Test void corruptVkStateDoesNotConfirmBinding() throws Exception {
        java.nio.file.Files.writeString(directory.resolve("vk-second-factor.json"), "broken");
        try (var f=new Fixture(false,0,false)) {
            f.access.onPlayerJoin(f.player);
            f.access.handleLoginCommand(f.player,"secret123");
            assertNotEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
            assertTrue(f.bindings.resolve("Alice").isEmpty());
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
        observer.completed(player,true);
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
            observer.completed(player,true);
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
}
