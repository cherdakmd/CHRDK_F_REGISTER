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

/** Runs the real CHRDK authentication path and Nameless gate with mocked Bukkit. */
class NamelessAuthenticationIntegrationTest {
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
