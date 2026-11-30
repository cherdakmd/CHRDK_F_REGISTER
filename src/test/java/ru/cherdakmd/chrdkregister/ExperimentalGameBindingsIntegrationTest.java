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
        final MockedStatic<Bukkit> bukkit;
        Fixture(boolean totp, int sessionMinutes, boolean restoreSession) {
            var yaml=new YamlConfiguration();
            yaml.set("auth.session-minutes",sessionMinutes); yaml.set("auth.dialogs",false);
            yaml.set("anti-multialt.enabled",false); yaml.set("ranks.enabled",false);
            var config=PluginConfig.fromBukkitConfig(yaml);
            var plugin=mock(RegisterPlugin.class); when(plugin.getDataFolder()).thenReturn(directory.toFile());
            when(plugin.getName()).thenReturn("CHRDK_Core"); when(plugin.namespace()).thenReturn("chrdk_core");
            when(plugin.getConfig()).thenReturn(yaml);
            when(plugin.externalHooks()).thenReturn(mock(ExternalHooks.class));
            var location=mock(Location.class); when(location.clone()).thenReturn(location);
            when(player.getName()).thenReturn("Alice"); when(player.getUniqueId()).thenReturn(id);
            when(player.isOnline()).thenReturn(true); when(player.getLocation()).thenReturn(location);
            when(player.getAddress()).thenReturn(new InetSocketAddress("192.0.2.7",25565));
            store=new RegistrationStore(directory,Logger.getAnonymousLogger());
            assertTrue(store.registerPassword("Alice",id,"secret123",restoreSession ? "192.0.2.7" : "",System.currentTimeMillis()));
            if (restoreSession) store.grantPassManual("Alice",System.currentTimeMillis(),86_400_000L);
            if (totp) assertTrue(store.enableTotp("Alice",SECRET,TotpService.getTimeStep(System.currentTimeMillis())-1,System.currentTimeMillis()));
            var messages=Messages.from(getClass().getResourceAsStream("/messages.yml"),null,Logger.getAnonymousLogger());
            bukkit=mockStatic(Bukkit.class); bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));
            try {
                access=new AccessManager(plugin,config,store,new DonatePayClient(config),messages,Logger.getAnonymousLogger());
                access.installExperimentalGameBindings(new ExperimentalGameBindings(store,bindings));
            } catch (RuntimeException | Error error) { bukkit.close(); throw error; }
        }
        @Override public void close() { bukkit.close(); }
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
    @Test void restoredIpSessionIsNotAConfirmedBinding() {
        try (var f=new Fixture(false,30,true)) {
            f.access.onPlayerJoin(f.player);
            assertEquals(AccessManager.PlayerStage.AUTHENTICATED,f.access.getStage(f.player));
            assertTrue(f.bindings.resolve("Alice").isEmpty());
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
