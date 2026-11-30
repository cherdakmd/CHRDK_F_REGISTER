package ru.cherdakmd.chrdkregister;

import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;
import org.bukkit.BanList;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

/** Local ledger observations do not represent external/vanilla bans. */
class ExperimentalModerationWebStateTest {
    @Test void snapshotsAreBoundToOwnerNameAndEveryBanMutation() {
        var ledger=new ModerationLedger();
        var other=new ModerationLedger();
        assertNull(ledger.experimentalWebBanClear(null));
        assertNull(ledger.experimentalWebBanClear(" Alice "));
        var clear=ledger.experimentalWebBanClear("Alice");
        assertNotNull(clear);
        assertFalse(clear.toString().contains("Alice"));
        assertTrue(ledger.experimentalWebBanClearValid(clear,"ALICE"));
        assertFalse(other.experimentalWebBanClearValid(clear,"Alice"));
        assertFalse(ledger.experimentalWebBanClearValid(clear,"Bob"));
        assertFalse(ledger.unban("Alice","Admin",1));
        assertTrue(ledger.experimentalWebBanClearValid(clear,"Alice"));
        ledger.ban("ALICE","reason","Admin",2);
        assertNull(ledger.experimentalWebBanClear("alice"));
        assertFalse(ledger.experimentalWebBanClearValid(clear,"Alice"));
        assertTrue(ledger.unban("alice","Admin",3));
        assertFalse(ledger.experimentalWebBanClearValid(clear,"Alice"));
        var next=ledger.experimentalWebBanClear("Alice");
        assertNotNull(next);
        // Conservative global revision: changes to a different player's ban also revoke.
        ledger.ban("Bob","reason","Admin",4);
        assertFalse(ledger.experimentalWebBanClearValid(next,"Alice"));
    }
    @Test void realModerationServiceMutationInvalidatesEvenAfterUnban(@TempDir Path folder) {
        var storage=new ModerationStore(folder,Logger.getAnonymousLogger());
        var ledger=storage.load();
        assertFalse(storage.playerLoadFailed());
        var plugin=mock(RegisterPlugin.class);
        when(plugin.messages()).thenReturn(mock(Messages.class));
        var staff=mock(CommandSender.class);
        when(staff.getName()).thenReturn("Admin");
        when(staff.hasPermission(ModerationService.PERMISSION_PANEL)).thenReturn(true);
        var list=mock(BanList.class);
        try (var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(() -> Bukkit.getBanList(BanList.Type.NAME)).thenReturn(list);
            bukkit.when(() -> Bukkit.getPlayerExact("Alice")).thenReturn(null);
            bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of());
            var service=new ModerationService(plugin,ledger,storage,ModerationConfig.DEFAULT);
            var old=ledger.experimentalWebBanClear("Alice");
            assertTrue(service.ban(staff,"Alice","test"));
            assertNull(ledger.experimentalWebBanClear("Alice"));
            assertTrue(service.unban(staff,"Alice"));
            assertFalse(ledger.experimentalWebBanClearValid(old,"Alice"));
            assertNotNull(ledger.experimentalWebBanClear("Alice"));
            verify(list).pardon("Alice");
        }
    }
    @Test void restoresInvalidateOldSnapshotsEvenForSameState() {
        var ledger=new ModerationLedger();
        var old=ledger.experimentalWebBanClear("Alice");
        ledger.restore(ledger.snapshot());
        assertFalse(ledger.experimentalWebBanClearValid(old,"Alice"));
        var current=ledger.experimentalWebBanClear("Alice");
        assertNotNull(current);
        ledger.restore(null);
        assertFalse(ledger.experimentalWebBanClearValid(current,"Alice"));
    }
}
