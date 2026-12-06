package ru.cherdakmd.chrdkregister;

import org.bukkit.Bukkit;
import org.bukkit.plugin.ServicesManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.api.*;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Synthetic snapshots; these checks do not establish cross-store exclusivity or data provenance. */
class PaidActionsCurrencyRecoveryTest {
    @TempDir Path dir;
    final UUID player=UUID.randomUUID();
    final String source="claim-teleports";
    private BankCharge pending() throws Exception {
        var s=new PaidActionStore(dir);s.markRegistered();
        var j=new ChargeJournal(dir,source,s.lineage());
        var items=ChargeInventory.encode(new org.bukkit.inventory.ItemStack[36]);
        return j.prepareMinor(player,100,100,0,0,10000,items,items,s.snapshot(),s.previewValue("target","synthetic"));
    }
    private JavaPlugin plugin() {
        var plugin=mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(dir.toFile());when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        return plugin;
    }
    @Test void unknownAndChangedEpochLeavePendingUntilConfirmedLegacyRecovery() throws Exception {
        var payment=pending();String before=Files.readString(dir.resolve("paid-actions.json"));String wal=Files.readString(dir.resolve("bank-charge.json"));
        var api=mock(ChrdkRegisterApi.class,withSettings().extraInterfaces(BankCurrencyEpochProvider.class));
        var epoch=new AtomicReference<>("diamonds-v0");
        when(api.personalBankAvailable()).thenReturn(true);
        when(((BankCurrencyEpochProvider)api).bankCurrencyEpoch()).thenAnswer(i->epoch.get());
        when(api.bankChargeStatus(payment)).thenReturn(BankCharge.Status.UNAVAILABLE);
        var services=mock(ServicesManager.class);when(services.load(ChrdkRegisterApi.class)).thenReturn(api);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var actions=new PaidActions(plugin(),()->api,()->null,source,true);
            epoch.set("coins-v1");assertTrue(actions.paused());assertFalse(actions.recover(null));actions.tick();
            assertThrows(IllegalStateException.class,()->actions.store().putValue("other","value"));
            assertEquals(before,Files.readString(dir.resolve("paid-actions.json")));assertEquals(wal,Files.readString(dir.resolve("bank-charge.json")));
            verify(api,times(1)).bankChargeStatus(payment);verify(api,never()).creditEntitlementMinor(any(),any(),any(),any(),anyLong());
            doAnswer(i->{epoch.set("coins-v1");return BankCharge.Status.COMMITTED;}).when(api).bankChargeStatus(payment);
            epoch.set("diamonds-v0");assertFalse(actions.recover(null));
            assertEquals(before,Files.readString(dir.resolve("paid-actions.json")));assertEquals(wal,Files.readString(dir.resolve("bank-charge.json")));
            doReturn(BankCharge.Status.COMMITTED).when(api).bankChargeStatus(payment);
            when(api.bankChargeSequence(source,payment.lineage())).thenReturn(1L);
            when(api.incomeSourceAvailable(source,payment.lineage())).thenReturn(true);
            epoch.set("diamonds-v0");assertTrue(actions.recover(null));
            assertNull(new ChargeJournal(dir,source,payment.lineage()).pending());
            assertEquals("synthetic",new PaidActionStore(dir).values().get("target"));
            verify(api,times(3)).bankChargeStatus(payment);
        }
    }
    @Test void replacedCoreDuringStatusCannotRollbackMissingReceipt() throws Exception {
        var payment=pending();String before=Files.readString(dir.resolve("paid-actions.json"));String wal=Files.readString(dir.resolve("bank-charge.json"));
        var api=mock(ChrdkRegisterApi.class,withSettings().extraInterfaces(BankCurrencyEpochProvider.class));
        var other=mock(ChrdkRegisterApi.class,withSettings().extraInterfaces(BankCurrencyEpochProvider.class));
        when(api.personalBankAvailable()).thenReturn(true);when(other.personalBankAvailable()).thenReturn(true);
        when(((BankCurrencyEpochProvider)api).bankCurrencyEpoch()).thenReturn("diamonds-v0");
        when(((BankCurrencyEpochProvider)other).bankCurrencyEpoch()).thenReturn("diamonds-v0");
        var current=new AtomicReference<ChrdkRegisterApi>(api);var services=mock(ServicesManager.class);
        when(services.load(ChrdkRegisterApi.class)).thenAnswer(i->current.get());
        when(api.bankChargeStatus(payment)).thenAnswer(i->{current.set(other);return BankCharge.Status.MISSING;});
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var actions=new PaidActions(plugin(),current::get,()->null,source,true);
            assertTrue(actions.paused());assertFalse(actions.recover(null));
            assertEquals(before,Files.readString(dir.resolve("paid-actions.json")));assertEquals(wal,Files.readString(dir.resolve("bank-charge.json")));
            verify(other,never()).bankChargeStatus(any());
            current.set(api);doReturn(BankCharge.Status.MISSING).when(api).bankChargeStatus(payment);
            when(api.bankChargeSequence(source,payment.lineage())).thenReturn(0L);
            when(api.incomeSourceAvailable(source,payment.lineage())).thenReturn(true);
            assertTrue(actions.recover(null));assertNull(new ChargeJournal(dir,source,payment.lineage()).pending());
            assertEquals(before,Files.readString(dir.resolve("paid-actions.json")));
        }
    }
    @Test void nullUnknownUnavailableBankAndOffThreadCannotReadStatus() throws Exception {
        pending();String before=Files.readString(dir.resolve("paid-actions.json"));String wal=Files.readString(dir.resolve("bank-charge.json"));
        var api=mock(ChrdkRegisterApi.class,withSettings().extraInterfaces(BankCurrencyEpochProvider.class));
        var epoch=new AtomicReference<String>(null);var available=new java.util.concurrent.atomic.AtomicBoolean(true);
        when(api.personalBankAvailable()).thenAnswer(i->available.get());
        when(((BankCurrencyEpochProvider)api).bankCurrencyEpoch()).thenAnswer(i->epoch.get());
        var services=mock(ServicesManager.class);when(services.load(ChrdkRegisterApi.class)).thenReturn(api);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var actions=new PaidActions(plugin(),()->api,()->null,source,true);
            assertFalse(actions.recover(null));epoch.set("unknown");assertFalse(actions.recover(null));
            epoch.set("diamonds-v0");available.set(false);assertFalse(actions.recover(null));
            available.set(true);bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);assertFalse(actions.recover(null));
            verify(api,never()).bankChargeStatus(any());
            assertEquals(before,Files.readString(dir.resolve("paid-actions.json")));assertEquals(wal,Files.readString(dir.resolve("bank-charge.json")));
        }
    }
    @Test void unknownStartupCreatesNoFilesOrRegistrationAndRequiresRestart() throws Exception {
        var api=mock(ChrdkRegisterApi.class,withSettings().extraInterfaces(BankCurrencyEpochProvider.class));
        var epoch=new AtomicReference<>("coins-v1");
        when(api.personalBankAvailable()).thenReturn(true);
        when(((BankCurrencyEpochProvider)api).bankCurrencyEpoch()).thenAnswer(i->epoch.get());
        var services=mock(ServicesManager.class);when(services.load(ChrdkRegisterApi.class)).thenReturn(api);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var actions=new PaidActions(plugin(),()->api,()->null,source,true);
            assertFalse(Files.exists(dir.resolve("paid-actions.json")));assertFalse(Files.exists(dir.resolve("bank-charge.json")));
            epoch.set("diamonds-v0");actions.tick();assertTrue(actions.paused());assertFalse(actions.recover(null));
            assertThrows(IllegalStateException.class,()->actions.store().putValue("x","y"));
            String before=actions.store().snapshot();
            String after=before.replace("\"registered\": false","\"registered\": true").replace("\"valuesInitialized\": false","\"valuesInitialized\": true");
            assertNotEquals(before,after);
            assertThrows(java.io.IOException.class,()->actions.store().publish(before,after));
            assertFalse(Files.exists(dir.resolve("paid-actions.json")));assertFalse(Files.exists(dir.resolve("bank-charge.json")));
            verify(api,never()).registerIncomeSource(any(),any());verify(api,never()).bankChargeStatus(any());
            var restarted=new PaidActions(plugin(),()->api,()->null,source,true);
            assertTrue(Files.isRegularFile(dir.resolve("paid-actions.json")));assertTrue(Files.isRegularFile(dir.resolve("bank-charge.json")));
            assertNotNull(restarted.store());
        }
    }
    @Test void unknownStartupDoesNotReplaceMissingJournalOrCreateSourceBesideExistingJournal() throws Exception {
        var api=mock(ChrdkRegisterApi.class); // missing capability
        var services=mock(ServicesManager.class);when(services.load(ChrdkRegisterApi.class)).thenReturn(api);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var store=new PaidActionStore(dir);store.markRegistered();String original=Files.readString(dir.resolve("paid-actions.json"));
            var actions=new PaidActions(plugin(),()->api,()->null,source,true);assertTrue(actions.paused());
            assertEquals(original,Files.readString(dir.resolve("paid-actions.json")));assertFalse(Files.exists(dir.resolve("bank-charge.json")));
            Files.delete(dir.resolve("paid-actions.json"));
            new ChargeJournal(dir,source,UUID.randomUUID());String wal=Files.readString(dir.resolve("bank-charge.json"));
            assertThrows(java.io.IOException.class,()->new PaidActions(plugin(),()->api,()->null,source,true));
            assertFalse(Files.exists(dir.resolve("paid-actions.json")));assertEquals(wal,Files.readString(dir.resolve("bank-charge.json")));
        }
    }
    @Test void deferredStartupStillLocksPlayerWithHistoricalCashIntent() throws Exception {
        var s=new PaidActionStore(dir);s.markRegistered();var j=new ChargeJournal(dir,source,s.lineage());
        j.prepare(player,5,3,2,0,"before","after",s.snapshot(),s.previewValue("target","value"));
        String wal=Files.readString(dir.resolve("bank-charge.json")),before=Files.readString(dir.resolve("paid-actions.json"));
        var actor=mock(org.bukkit.entity.Player.class);when(actor.getUniqueId()).thenReturn(player);
        try(var bukkit=mockStatic(Bukkit.class);var inventory=mockStatic(ChargeInventory.class,org.mockito.Mockito.CALLS_REAL_METHODS)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            inventory.when(()->ChargeInventory.valid(any())).thenReturn(true);
            var actions=new PaidActions(plugin(),()->null,()->null,source,true);
            assertFalse(actions.recover(actor));
            verify(actor).kick(any(net.kyori.adventure.text.Component.class));
            assertEquals(wal,Files.readString(dir.resolve("bank-charge.json")));assertEquals(before,Files.readString(dir.resolve("paid-actions.json")));
        }
    }
    @Test void guildChargeWithChangedEpochAfterCommitPreservesIntentAndNeverCommitsTwice() throws Exception {
        var s=new PaidActionStore(dir);s.markRegistered();new ChargeJournal(dir,"guilds",s.lineage());
        var api=mock(ChrdkRegisterApi.class,withSettings().extraInterfaces(BankCurrencyEpochProvider.class));
        var epoch=new AtomicReference<>("diamonds-v0");
        when(api.personalBankAvailable()).thenReturn(true);
        when(((BankCurrencyEpochProvider)api).bankCurrencyEpoch()).thenAnswer(i->epoch.get());
        when(api.incomeSourceAvailable("guilds",s.lineage())).thenReturn(true);
        when(api.bankChargeSequence("guilds",s.lineage())).thenReturn(0L);
        when(api.diamondRate()).thenReturn(new DiamondExchangePolicy.Quote(10000,0,0,0,0,0));
        when(api.commitGuildBankCharge(any(),eq(false))).thenAnswer(i->{epoch.set("coins-v1");return true;});
        var services=mock(ServicesManager.class);when(services.load(ChrdkRegisterApi.class)).thenReturn(api);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var actions=new PaidActions(plugin(),()->api,()->null,"guilds");
            assertFalse(actions.putGuildBankValue(player,5,"level","new",false));
            var journal=new ChargeJournal(dir,"guilds",s.lineage());var intent=journal.pending();assertNotNull(intent);
            assertFalse(new PaidActionStore(dir).values().containsKey("level"));
            verify(api,times(1)).commitGuildBankCharge(any(),eq(false));verify(api,never()).bankChargeStatus(any());
            epoch.set("diamonds-v0");when(api.bankChargeStatus(intent.payment())).thenReturn(BankCharge.Status.COMMITTED);
            when(api.bankChargeSequence("guilds",s.lineage())).thenReturn(1L);
            assertTrue(actions.recover(null));assertNull(new ChargeJournal(dir,"guilds",s.lineage()).pending());
            assertEquals("new",new PaidActionStore(dir).values().get("level"));
            verify(api,times(1)).commitGuildBankCharge(any(),eq(false));
        }
    }
    @Test void generatorManualRebaseRefusesChangedCurrencyOrCoreAndPreservesEvidence() throws Exception {
        String generator="generator-upgrades";
        var s=new PaidActionStore(dir);s.markRegistered();var journal=new ChargeJournal(dir,generator,s.lineage());
        String items=ChargeInventory.encode(new org.bukkit.inventory.ItemStack[36]);
        var payment=journal.prepare(player,5,5,0,0,items,items,s.snapshot(),s.previewValue("tier","2"));
        String originalSource=Files.readString(dir.resolve("paid-actions.json"));
        String originalWal=Files.readString(dir.resolve("bank-charge.json"));
        Path archive=dir.resolve("bank-charge-lost-"+payment.transaction()+".json");
        var api=mock(ChrdkRegisterApi.class,withSettings().extraInterfaces(BankCurrencyEpochProvider.class));
        var other=mock(ChrdkRegisterApi.class,withSettings().extraInterfaces(BankCurrencyEpochProvider.class));
        var epoch=new AtomicReference<>("diamonds-v0");var current=new AtomicReference<ChrdkRegisterApi>(api);
        when(api.personalBankAvailable()).thenReturn(true);when(other.personalBankAvailable()).thenReturn(true);
        when(((BankCurrencyEpochProvider)api).bankCurrencyEpoch()).thenAnswer(i->epoch.get());
        when(((BankCurrencyEpochProvider)other).bankCurrencyEpoch()).thenReturn("diamonds-v0");
        when(api.bankChargeStatus(payment)).thenReturn(BankCharge.Status.UNAVAILABLE);
        when(api.incomeSourceAvailable(generator,s.lineage())).thenReturn(true);
        when(api.bankChargeSequence(generator,s.lineage())).thenReturn(5L);
        var services=mock(ServicesManager.class);when(services.load(ChrdkRegisterApi.class)).thenAnswer(i->current.get());
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var actions=new PaidActions(plugin(),current::get,()->null,generator,true);
            when(api.bankChargeStatus(payment)).thenAnswer(i->{epoch.set("coins-v1");return BankCharge.Status.CONFLICT;});
            assertFalse(actions.rebaseLostGeneratorHistory(payment.transaction(),"Console"));
            assertEquals(originalWal,Files.readString(dir.resolve("bank-charge.json")));assertFalse(Files.exists(archive));
            epoch.set("diamonds-v0");doReturn(BankCharge.Status.CONFLICT).when(api).bankChargeStatus(payment);
            when(api.bankChargeSequence(generator,s.lineage())).thenAnswer(i->{current.set(other);return 5L;});
            assertFalse(actions.rebaseLostGeneratorHistory(payment.transaction(),"Console"));
            assertEquals(originalWal,Files.readString(dir.resolve("bank-charge.json")));assertFalse(Files.exists(archive));
            assertEquals(originalSource,Files.readString(dir.resolve("paid-actions.json")));
            current.set(api);doReturn(5L).when(api).bankChargeSequence(generator,s.lineage());
            assertTrue(actions.rebaseLostGeneratorHistory(payment.transaction(),"Console"));
            assertEquals(originalWal,Files.readString(archive));
            var reopened=new ChargeJournal(dir,generator,s.lineage());assertNull(reopened.pending());assertEquals(6,reopened.nextSequence());
            assertEquals(originalSource,Files.readString(dir.resolve("paid-actions.json")));
            verify(other,never()).bankChargeStatus(any());verify(api,never()).creditEntitlementMinor(any(),any(),any(),any(),anyLong());
        }
    }
    @Test void deferredGeneratorStartupCannotManuallyRebaseAfterBankAppears() throws Exception {
        String generator="generator-upgrades";
        var s=new PaidActionStore(dir);s.markRegistered();var journal=new ChargeJournal(dir,generator,s.lineage());
        String items=ChargeInventory.encode(new org.bukkit.inventory.ItemStack[36]);
        var payment=journal.prepare(player,5,5,0,0,items,items,s.snapshot(),s.previewValue("tier","2"));
        String wal=Files.readString(dir.resolve("bank-charge.json"));
        var api=mock(ChrdkRegisterApi.class,withSettings().extraInterfaces(BankCurrencyEpochProvider.class));
        var epoch=new AtomicReference<>("coins-v1");
        when(api.personalBankAvailable()).thenReturn(true);
        when(((BankCurrencyEpochProvider)api).bankCurrencyEpoch()).thenAnswer(i->epoch.get());
        var services=mock(ServicesManager.class);when(services.load(ChrdkRegisterApi.class)).thenReturn(api);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var actions=new PaidActions(plugin(),()->api,()->null,generator,true);
            epoch.set("diamonds-v0");
            assertFalse(actions.rebaseLostGeneratorHistory(payment.transaction(),"Console"));
            assertEquals(wal,Files.readString(dir.resolve("bank-charge.json")));
            assertFalse(Files.exists(dir.resolve("bank-charge-lost-"+payment.transaction()+".json")));
            verify(api,never()).bankChargeStatus(any());
        }
    }
    @Test void changedContextAfterSourcePublicationKeepsWalUntilConfirmed() throws Exception {
        var payment=pending(); var journal=new ChargeJournal(dir,source,payment.lineage()); var store=new PaidActionStore(dir);
        var allowed=new java.util.concurrent.atomic.AtomicBoolean(true);
        ChargeInventory.Source changedAfterPublish=new ChargeInventory.Source() {
            public String snapshot() { return store.snapshot(); }
            public void publish(String before,String after) throws java.io.IOException { store.publish(before,after);allowed.set(false); }
        };
        assertEquals(ChargeRecovery.Decision.WAIT,ChargeRecovery.recover(journal,BankCharge.Status.COMMITTED,null,changedAfterPublish,allowed::get));
        assertNotNull(journal.pending());assertEquals("synthetic",store.values().get("target"));
        allowed.set(true);
        assertEquals(ChargeRecovery.Decision.COMPLETE,ChargeRecovery.recover(journal,BankCharge.Status.COMMITTED,null,store,allowed::get));
        assertNull(journal.pending());assertEquals("synthetic",store.values().get("target"));
    }
    @Test void absentCapabilityOrBankRefusesRecoveryWithoutTouchingExistingFiles() throws Exception {
        pending();var before=Files.readString(dir.resolve("paid-actions.json"));var wal=Files.readString(dir.resolve("bank-charge.json"));
        var api=mock(ChrdkRegisterApi.class);when(api.personalBankAvailable()).thenReturn(true);
        var services=mock(ServicesManager.class);when(services.load(ChrdkRegisterApi.class)).thenReturn(api);
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var actions=new PaidActions(plugin(),()->api,()->null,source,true);
            assertTrue(actions.paused());assertFalse(actions.recover(null));
            assertEquals(before,Files.readString(dir.resolve("paid-actions.json")));assertEquals(wal,Files.readString(dir.resolve("bank-charge.json")));
            verify(api,never()).bankChargeStatus(any());
        }
    }
}
