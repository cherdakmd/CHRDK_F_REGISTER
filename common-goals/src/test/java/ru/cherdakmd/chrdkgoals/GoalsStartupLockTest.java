package ru.cherdakmd.chrdkgoals;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import ru.cherdakmd.chrdkregister.api.BankCurrencyEpochProvider;
import ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi;
import ru.cherdakmd.chrdkregister.api.events.PlayerAuthCompletedEvent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Synthetic failures, mocked Bukkit only; no real playerdata or server. */
class GoalsStartupLockTest {
    @TempDir Path dir;

    CommonGoalsPlugin plugin(ChrdkRegisterApi core) throws Exception {
        var plugin=mock(CommonGoalsPlugin.class,CALLS_REAL_METHODS);
        doReturn(dir.toFile()).when(plugin).getDataFolder();
        doReturn(Logger.getAnonymousLogger()).when(plugin).getLogger();
        var field=CommonGoalsPlugin.class.getDeclaredField("coreApi");field.setAccessible(true);field.set(plugin,core);
        return plugin;
    }

    @Test void corruptedSourcePreservesFilesAndInstallsAuthOnlyLock() throws Exception {
        var file=dir.resolve("goals-data.json");Files.writeString(file,"{damaged source");
        var plugin=plugin(mock(ChrdkRegisterApi.class));
        var manager=mock(PluginManager.class);var online=mock(Player.class);var joining=mock(Player.class);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getPluginManager).thenReturn(manager);
            bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(online));
            assertFalse(plugin.initializeFinance());
            var captor=ArgumentCaptor.forClass(Listener.class);
            verify(manager).registerEvents(captor.capture(),same(plugin));
            assertInstanceOf(GoalFinanceLock.class,captor.getValue());
            verify(manager,never()).disablePlugin(any());
            verify(online).kick(any(net.kyori.adventure.text.Component.class));
            ((GoalFinanceLock)captor.getValue()).onAuthenticated(new PlayerAuthCompletedEvent(joining));
            verify(joining).kick(any(net.kyori.adventure.text.Component.class));
            assertEquals("{damaged source",Files.readString(file));
            assertFalse(Files.exists(dir.resolve("bank-charge.json")));
            plugin.onDisable();assertEquals("{damaged source",Files.readString(file));
        }
    }

    @Test void unreadableWalDoesNotOverwriteSourceAndBlocksPlayers() throws Exception {
        var existing=new GoalStore(dir,Logger.getAnonymousLogger());existing.enableBank();
        String source=Files.readString(dir.resolve("goals-data.json"));
        Files.writeString(dir.resolve("bank-charge.json"),"{damaged wal");
        var core=mock(ChrdkRegisterApi.class,withSettings().extraInterfaces(BankCurrencyEpochProvider.class));
        when(core.personalBankAvailable()).thenReturn(true);
        when(((BankCurrencyEpochProvider)core).bankCurrencyEpoch()).thenReturn("diamonds-v0");
        var services=mock(ServicesManager.class);when(services.load(ChrdkRegisterApi.class)).thenReturn(core);
        var plugin=plugin(core);var manager=mock(PluginManager.class);var online=mock(Player.class);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            bukkit.when(Bukkit::getPluginManager).thenReturn(manager);bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(online));
            assertFalse(plugin.initializeFinance());
            verify(online).kick(any(net.kyori.adventure.text.Component.class));
            verify(manager).registerEvents(any(GoalFinanceLock.class),same(plugin));
            verify(manager,never()).disablePlugin(any());
            assertEquals(source,Files.readString(dir.resolve("goals-data.json")));
            assertEquals("{damaged wal",Files.readString(dir.resolve("bank-charge.json")));
            plugin.onDisable();assertEquals(source,Files.readString(dir.resolve("goals-data.json")));
        }
    }

    @Test void configurationFailureBeforeFinanceInitializationAlsoInstallsLock() throws Exception {
        var plugin=plugin(mock(ChrdkRegisterApi.class));var manager=mock(PluginManager.class);var online=mock(Player.class);
        doThrow(new IllegalStateException("configuration failed")).when(plugin).saveDefaultConfig();
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getPluginManager).thenReturn(manager);bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(online));
            plugin.onEnable();
            verify(manager).registerEvents(any(GoalFinanceLock.class),same(plugin));
            verify(manager,never()).disablePlugin(any());
            verify(online).kick(any(net.kyori.adventure.text.Component.class));
            assertFalse(Files.exists(dir.resolve("goals-data.json")));
            assertFalse(Files.exists(dir.resolve("bank-charge.json")));
        }
    }

    @Test void normalStartupDoesNotInstallFailureLock() throws Exception {
        var core=mock(ChrdkRegisterApi.class,withSettings().extraInterfaces(BankCurrencyEpochProvider.class));
        when(core.personalBankAvailable()).thenReturn(true);
        when(((BankCurrencyEpochProvider)core).bankCurrencyEpoch()).thenReturn("diamonds-v0");
        var services=mock(ServicesManager.class);when(services.load(ChrdkRegisterApi.class)).thenReturn(core);
        var plugin=plugin(core);var manager=mock(PluginManager.class);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            bukkit.when(Bukkit::getPluginManager).thenReturn(manager);
            assertTrue(plugin.initializeFinance());assertNotNull(plugin.service());
            verify(manager,never()).registerEvents(any(),any());
            assertTrue(Files.exists(dir.resolve("goals-data.json")));assertTrue(Files.exists(dir.resolve("bank-charge.json")));
        }
    }

    @Test void failurePathExitsBeforeNormalListenersAndTasks() throws Exception {
        String code=Files.readString(Path.of("src/main/java/ru/cherdakmd/chrdkgoals/CommonGoalsPlugin.java"));
        String enable=code.substring(code.indexOf("public void onEnable()"),code.indexOf("boolean initializeFinance()"));
        int stop=enable.indexOf("if (!initializeFinance()) return;");
        assertTrue(stop>=0 && stop<enable.indexOf("new GoalListeners(this)"));
        assertTrue(stop<enable.indexOf("runTaskTimer"));
        var annotation=GoalFinanceLock.class.getMethod("onAuthenticated",PlayerAuthCompletedEvent.class).getAnnotation(EventHandler.class);
        assertNotNull(annotation);assertEquals(EventPriority.MONITOR,annotation.priority());
    }
}
