package ru.cherdakmd.chrdkgoals;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.api.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Synthetic Core and files only; capability checks are not an atomic lock. */
class GoalsCurrencySafetyTest {
    @TempDir Path dir;
    final UUID payer=UUID.randomUUID();
    final AtomicReference<String> epoch=new AtomicReference<>("diamonds-v0");

    GoalStore store() { var s=new GoalStore(dir,Logger.getAnonymousLogger()); s.load(); return s; }
    CommonGoalsPlugin plugin(GoalStore store, ChrdkRegisterApi core) {
        var plugin=mock(CommonGoalsPlugin.class);
        when(plugin.store()).thenReturn(store);when(plugin.coreApi()).thenReturn(core);
        when(plugin.getDataFolder()).thenReturn(dir.toFile());when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        return plugin;
    }
    ChrdkRegisterApi core() {
        var core=mock(ChrdkRegisterApi.class,withSettings().extraInterfaces(BankCurrencyEpochProvider.class));
        when(core.personalBankAvailable()).thenReturn(true);
        when(((BankCurrencyEpochProvider)core).bankCurrencyEpoch()).thenAnswer(i->epoch.get());
        return core;
    }
    ServicesManager services(ChrdkRegisterApi core) {
        var services=mock(ServicesManager.class);when(services.load(ChrdkRegisterApi.class)).thenReturn(core);return services;
    }
    @Test void unknownStartupNeverCreatesFilesOrSilentlyResumesAndLocksPlayers() throws Exception {
        epoch.set("coins-v1");var core=core();var services=services(core);var store=store();var plugin=plugin(store,core);
        var online=mock(Player.class);var joined=mock(Player.class);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(online));
            var service=new GoalsService(plugin);service.startPayments();service.checkOnlinePayments();
            assertTrue(service.paymentsBusy());verify(online).kick(any(net.kyori.adventure.text.Component.class));
            assertFalse(service.onAuthPayment(joined));verify(joined).kick(any(net.kyori.adventure.text.Component.class));
            assertFalse(Files.exists(dir.resolve("goals-data.json")));assertFalse(Files.exists(dir.resolve("bank-charge.json")));
            epoch.set("diamonds-v0");assertTrue(service.paymentsBusy());assertFalse(service.recoverPending());
            assertThrows(IllegalStateException.class,service::startPayments);
            service.settleRewards();assertThrows(IllegalStateException.class,()->store.addPendingReward("alex",1));
            assertFalse(Files.exists(dir.resolve("goals-data.json")));assertFalse(Files.exists(dir.resolve("bank-charge.json")));
            verify(core,never()).registerIncomeSource(any(),any());verify(core,never()).creditMarketEntitlement(any(),any(),any(),any(),anyLong());
        }
    }
    @Test void unknownStartupDoesNotTouchExistingSourceOrPendingWal() throws Exception {
        var store=store();store.enableBank();store.markBankRegistered();store.replaceGoals(List.of(new GoalState("donate-diamonds",5,10)),1000);store.saveStrict();
        var journal=new ChargeJournal(dir,"common-goals",store.incomeId());
        journal.prepare(payer,5,3,2,0,"before","after",store.snapshot(),store.previewDonation("alex",5,0));
        String source=Files.readString(dir.resolve("goals-data.json")),wal=Files.readString(dir.resolve("bank-charge.json"));
        epoch.set("coins-v1");var core=core();var services=services(core);var plugin=plugin(store,core);var other=mock(Player.class);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var service=new GoalsService(plugin);service.startPayments();assertFalse(service.onAuthPayment(other));
            verify(other).kick(any(net.kyori.adventure.text.Component.class));
            assertEquals(source,Files.readString(dir.resolve("goals-data.json")));assertEquals(wal,Files.readString(dir.resolve("bank-charge.json")));
            verify(core,never()).bankChargeStatus(any());
        }
    }
    @Test void orphanOrUnreadableJournalNeverCreatesOrReidentifiesSource() throws Exception {
        var store=store();var core=core();var services=services(core);var plugin=plugin(store,core);
        new ChargeJournal(dir,"common-goals",UUID.randomUUID());
        String wal=Files.readString(dir.resolve("bank-charge.json"));
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            assertThrows(java.io.IOException.class,()->new GoalsService(plugin).startPayments());
            assertFalse(Files.exists(dir.resolve("goals-data.json")));assertEquals(wal,Files.readString(dir.resolve("bank-charge.json")));
            Files.writeString(dir.resolve("bank-charge.json"),"{broken");
            assertThrows(java.io.IOException.class,()->new GoalsService(plugin).startPayments());
            assertFalse(Files.exists(dir.resolve("goals-data.json")));assertEquals("{broken",Files.readString(dir.resolve("bank-charge.json")));
        }
    }
    @Test void changedCurrencyDuringStatusPreservesPendingThenLegacyRecoveryCompletes() throws Exception {
        var store=store();store.enableBank();store.markBankRegistered();store.replaceGoals(List.of(new GoalState("donate-diamonds",5,10)),1000);store.saveStrict();
        var journal=new ChargeJournal(dir,"common-goals",store.incomeId());
        String inventory=new com.google.gson.Gson().toJson(new String[36]);
        var payment=journal.prepare(payer,5,5,0,0,inventory,inventory,store.snapshot(),store.previewDonation("alex",5,0));
        String source=Files.readString(dir.resolve("goals-data.json")),wal=Files.readString(dir.resolve("bank-charge.json"));
        var core=core();var services=services(core);var plugin=plugin(store,core);
        when(core.bankChargeStatus(payment)).thenReturn(BankCharge.Status.UNAVAILABLE);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var service=new GoalsService(plugin);service.startPayments();
            when(core.bankChargeStatus(payment)).thenAnswer(i->{epoch.set("coins-v1");return BankCharge.Status.COMMITTED;});
            assertFalse(service.recoverPending());
            assertEquals(source,Files.readString(dir.resolve("goals-data.json")));assertEquals(wal,Files.readString(dir.resolve("bank-charge.json")));
            epoch.set("diamonds-v0");doReturn(BankCharge.Status.COMMITTED).when(core).bankChargeStatus(payment);
            assertTrue(service.recoverPending());assertNull(new ChargeJournal(dir,"common-goals",store.incomeId()).pending());
            assertEquals(10,store.entitlementOf("alex"));
        }
    }
    @Test void replacedCoreDuringStatusCannotDiscardPending() throws Exception {
        var store=store();store.enableBank();store.markBankRegistered();store.replaceGoals(List.of(new GoalState("donate-diamonds",5,10)),1000);store.saveStrict();
        var journal=new ChargeJournal(dir,"common-goals",store.incomeId());String inventory=new com.google.gson.Gson().toJson(new String[36]);
        var payment=journal.prepare(payer,5,5,0,0,inventory,inventory,store.snapshot(),store.previewDonation("alex",5,0));
        String wal=Files.readString(dir.resolve("bank-charge.json")),source=Files.readString(dir.resolve("goals-data.json"));
        var core=core();var other=core();var current=new AtomicReference<ChrdkRegisterApi>(core);var plugin=plugin(store,core);
        when(plugin.coreApi()).thenAnswer(i->current.get());var services=mock(ServicesManager.class);
        when(services.load(ChrdkRegisterApi.class)).thenAnswer(i->current.get());
        when(core.bankChargeStatus(payment)).thenReturn(BankCharge.Status.UNAVAILABLE);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var service=new GoalsService(plugin);service.startPayments();
            when(core.bankChargeStatus(payment)).thenAnswer(i->{current.set(other);return BankCharge.Status.MISSING;});
            assertFalse(service.recoverPending());assertTrue(service.paymentsBusy());
            assertEquals(wal,Files.readString(dir.resolve("bank-charge.json")));assertEquals(source,Files.readString(dir.resolve("goals-data.json")));
            verify(other,never()).bankChargeStatus(any());
        }
    }
    @Test void missingCapabilityDefersWithoutCreatingSourceOrJournal() throws Exception {
        var core=mock(ChrdkRegisterApi.class);when(core.personalBankAvailable()).thenReturn(true);
        var store=store();var plugin=plugin(store,core);var services=services(core);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var service=new GoalsService(plugin);service.startPayments();assertTrue(service.paymentsBusy());
            assertFalse(Files.exists(dir.resolve("goals-data.json")));assertFalse(Files.exists(dir.resolve("bank-charge.json")));
            verify(core,never()).bankChargeStatus(any());
        }
    }
    @Test void changingCurrencyWhileResolvingRewardOwnerCannotCreditBank() throws Exception {
        var store=store();store.enableBank();store.markBankRegistered();store.addPendingReward("alex",25);store.saveStrict();
        new ChargeJournal(dir,"common-goals",store.incomeId());
        var core=core();var services=services(core);var plugin=plugin(store,core);
        when(core.incomeSourceAvailable("common-goals",store.incomeId())).thenReturn(true);
        when(core.knownBankPlayer("alex")).thenAnswer(i->{epoch.set("coins-v1");return payer;});
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var service=new GoalsService(plugin);service.startPayments();service.settleRewards();
            verify(core,never()).creditMarketEntitlement(any(),any(),any(),any(),anyLong());
            assertEquals(25,store.entitlementOf("alex"));assertTrue(service.paymentsBusy());
        }
    }
    @Test void changedCurrencyAfterCommitLeavesIntentAndNeverCommitsTwice() throws Exception {
        var store=store();store.enableBank();store.markBankRegistered();store.replaceGoals(List.of(new GoalState("donate-diamonds",5,10)),1000);store.saveStrict();
        new ChargeJournal(dir,"common-goals",store.incomeId());
        var core=core();var services=services(core);var plugin=plugin(store,core);
        var messages=mock(ru.cherdakmd.chrdkregister.Messages.class);when(plugin.messages()).thenReturn(messages);
        var config=mock(GoalsConfig.class);when(plugin.config()).thenReturn(config);
        var player=mock(Player.class);var inventory=mock(org.bukkit.inventory.PlayerInventory.class);
        when(player.getUniqueId()).thenReturn(payer);when(player.getName()).thenReturn("Alex");
        when(player.hasPermission("chrdkgoals.use")).thenReturn(true);when(player.getGameMode()).thenReturn(org.bukkit.GameMode.SURVIVAL);
        when(player.getInventory()).thenReturn(inventory);when(inventory.getStorageContents()).thenReturn(new org.bukkit.inventory.ItemStack[36]);
        when(core.isAuthenticated(player)).thenReturn(true);when(core.incomeSourceAvailable("common-goals",store.incomeId())).thenReturn(true);
        when(core.diamondRate()).thenReturn(new DiamondExchangePolicy.Quote(10000,0,0,0,0,0));
        when(core.auctionBankBalanceMinor(payer)).thenReturn(500L);
        when(core.commitBankCharge(eq(player),any(),any())).thenAnswer(i->{epoch.set("coins-v1");return true;});
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var service=new GoalsService(plugin);service.startPayments();service.donate(player,5);
            var intent=new ChargeJournal(dir,"common-goals",store.incomeId()).pending();assertNotNull(intent);
            assertFalse(store.goal("donate-diamonds").orElseThrow().done);assertEquals(0,store.entitlementOf("alex"));
            assertFalse(service.recoverPending());verify(core,times(1)).commitBankCharge(eq(player),any(),any());
            verify(core,never()).bankChargeStatus(any());verify(core,never()).creditMarketEntitlement(any(),any(),any(),any(),anyLong());
        }
    }
    @Test void explicitlyTaggedGoalFilesAreNotLoadedOrOverwritten() throws Exception {
        var store=store();store.enableBank();String original=Files.readString(dir.resolve("goals-data.json"));
        var object=com.google.gson.JsonParser.parseString(original).getAsJsonObject();object.addProperty("currencyEpoch","coins-v1");
        String tagged=object.toString();Files.writeString(dir.resolve("goals-data.json"),tagged);
        var loaded=store();assertFalse(loaded.healthy());loaded.save();
        assertEquals(tagged,Files.readString(dir.resolve("goals-data.json")));
        assertThrows(IllegalStateException.class,loaded::enableBank);
    }
}
