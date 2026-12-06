package ru.cherdakmd.chrdkclaims;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi;
import ru.cherdakmd.chrdkregister.api.events.PlayerAuthCompletedEvent;
import java.nio.file.*;
import java.util.List;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ClaimTeleportStartupSafetyTest {
    @TempDir Path dir;
    @Test void unreadablePaymentSourceDoesNotDisableClaimsAndBlocksUnknownPlayerdata() throws Exception {
        var file=dir.resolve("paid-actions.json");Files.writeString(file,"{bad financial snapshot");
        var plugin=mock(ClaimsPlugin.class,CALLS_REAL_METHODS);
        var core=mock(ChrdkRegisterApi.class);var services=mock(ServicesManager.class);var player=mock(Player.class);
        doReturn(core).when(plugin).coreApi();doReturn(dir.toFile()).when(plugin).getDataFolder();
        doReturn(Logger.getAnonymousLogger()).when(plugin).getLogger();
        when(services.load(ChrdkRegisterApi.class)).thenReturn(core);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(player));
            plugin.initializeTeleportFinance();
            assertNull(plugin.teleportPayments());
            assertEquals("{bad financial snapshot",Files.readString(file));
            assertFalse(Files.exists(dir.resolve("bank-charge.json")));
            verify(player).kick(any(net.kyori.adventure.text.Component.class));
            bukkit.verify(Bukkit::getPluginManager,never());
            plugin.onTeleportFinanceAuth(new PlayerAuthCompletedEvent(player));
            verify(player,times(2)).kick(any(net.kyori.adventure.text.Component.class));
        }
    }
    @Test void paymentFailureDoesNotReturnBeforeProtectionListenerRegistration() throws Exception {
        String code=Files.readString(Path.of("src/main/java/ru/cherdakmd/chrdkclaims/ClaimsPlugin.java"));
        String onEnable=code.substring(code.indexOf("public void onEnable()"),code.indexOf("void initializeTeleportFinance()"));
        assertTrue(onEnable.indexOf("initializeTeleportFinance();")<onEnable.indexOf("new ClaimProtectionListener(this)"));
        assertFalse(onEnable.contains("disablePlugin(this)"));
        assertTrue(onEnable.contains("registerEvents(protection, this)"));
    }
}
