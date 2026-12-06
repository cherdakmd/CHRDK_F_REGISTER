package ru.cherdakmd.chrdkskills;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.api.ChargeInventory;
import ru.cherdakmd.chrdkregister.api.ChargeJournal;
import ru.cherdakmd.chrdkregister.api.PaidActionStore;
import ru.cherdakmd.chrdkregister.api.events.PlayerAuthCompletedEvent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Synthetic files and mocked players; not a real Paper/playerdata test. */
class SkillXpFinanceStartupTest {
    @TempDir Path dir;

    SkillsPlugin plugin() {
        var plugin=mock(SkillsPlugin.class, CALLS_REAL_METHODS);
        doReturn(dir.toFile()).when(plugin).getDataFolder();
        doReturn(Logger.getAnonymousLogger()).when(plugin).getLogger();
        return plugin;
    }

    @Test void unreadableSourceBlocksOnlineAndAuthenticatingPlayersWithoutReset() throws Exception {
        var source=dir.resolve("paid-actions.json");Files.writeString(source,"{broken source");
        var plugin=plugin();var online=mock(Player.class);var joining=mock(Player.class);
        var config=mock(SkillsConfig.class);doReturn(config).when(plugin).config();
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(online));
            plugin.initializeXpShop();
            assertNull(plugin.xpShop());assertEquals("{broken source",Files.readString(source));
            assertFalse(Files.exists(dir.resolve("bank-charge.json")));
            verify(online).kick(any(net.kyori.adventure.text.Component.class));
            new SkillListener(plugin, mock(SkillService.class)).onAuthenticated(new PlayerAuthCompletedEvent(joining));
            verify(joining).kick(any(net.kyori.adventure.text.Component.class));
            bukkit.verify(Bukkit::getPluginManager,never());
        }
    }

    @Test void unreadableWalBlocksAllPlayersAndPreservesBothFiles() throws Exception {
        var source=new PaidActionStore(dir);source.markRegistered();
        String before=Files.readString(dir.resolve("paid-actions.json"));
        Files.writeString(dir.resolve("bank-charge.json"),"{broken wal");
        var plugin=plugin();var online=mock(Player.class);var joining=mock(Player.class);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(online));
            plugin.initializeXpShop();plugin.checkXpFinance(joining);
            assertNull(plugin.xpShop());
            verify(online).kick(any(net.kyori.adventure.text.Component.class));
            verify(joining).kick(any(net.kyori.adventure.text.Component.class));
            assertEquals(before,Files.readString(dir.resolve("paid-actions.json")));
            assertEquals("{broken wal",Files.readString(dir.resolve("bank-charge.json")));
        }
    }

    @Test void deferredReadableCashIntentLocksOnlyItsPayerEvenIfAlreadyOnline() throws Exception {
        var payerId=UUID.randomUUID();var source=new PaidActionStore(dir);source.markRegistered();
        var journal=new ChargeJournal(dir,"skill-xp",source.lineage());
        journal.prepare(payerId,5,3,2,0,"before","after",source.snapshot(),source.previewValue("x","y"));
        String wal=Files.readString(dir.resolve("bank-charge.json"));
        var plugin=plugin();var payer=mock(Player.class);var other=mock(Player.class);
        when(payer.getUniqueId()).thenReturn(payerId);when(other.getUniqueId()).thenReturn(UUID.randomUUID());
        try(var bukkit=mockStatic(Bukkit.class);var inventory=mockStatic(ChargeInventory.class,CALLS_REAL_METHODS)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(payer,other));
            inventory.when(()->ChargeInventory.valid(any())).thenReturn(true);
            plugin.initializeXpShop();
            assertNotNull(plugin.xpShop());assertTrue(plugin.xpShop().payments().paused());
            verify(payer).kick(any(net.kyori.adventure.text.Component.class));
            verify(other,never()).kick(any(net.kyori.adventure.text.Component.class));
            plugin.checkXpFinance(payer);plugin.checkXpFinance(other);
            verify(payer,times(2)).kick(any(net.kyori.adventure.text.Component.class));
            verify(other,never()).kick(any(net.kyori.adventure.text.Component.class));
            assertEquals(wal,Files.readString(dir.resolve("bank-charge.json")));
        }
    }

    @Test void startupContinuesAndRegistersAuthListenerAfterFinanceFailure() throws Exception {
        String code=Files.readString(Path.of("src/main/java/ru/cherdakmd/chrdkskills/SkillsPlugin.java"));
        String onEnable=code.substring(code.indexOf("public void onEnable()"),code.indexOf("void initializeXpShop()"));
        int initialize=onEnable.indexOf("initializeXpShop();");
        int register=onEnable.indexOf("registerEvents(listener, this)");
        assertTrue(initialize>=0 && register>initialize);
        assertFalse(onEnable.substring(initialize,register).contains("disablePlugin(this)"));
        var method=SkillListener.class.getMethod("onAuthenticated",PlayerAuthCompletedEvent.class);
        var annotation=method.getAnnotation(org.bukkit.event.EventHandler.class);
        assertNotNull(annotation);
        assertEquals(org.bukkit.event.EventPriority.MONITOR,annotation.priority());
    }

    @Test void deferredReadableEmptyJournalDoesNotBlockUnrelatedPlayers() throws Exception {
        var source=new PaidActionStore(dir);new ChargeJournal(dir,"skill-xp",source.lineage());
        var plugin=plugin();var player=mock(Player.class);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(player));
            plugin.initializeXpShop();plugin.checkXpFinance(player);
            assertNotNull(plugin.xpShop());assertTrue(plugin.xpShop().payments().paused());
            verify(player,never()).kick(any(net.kyori.adventure.text.Component.class));
        }
    }
}
