package ru.cherdakmd.chrdkregister;

import com.google.gson.JsonParser;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.bukkit.Bukkit;
import org.bukkit.plugin.ServicesManager;
import org.mockito.MockedStatic;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.api.*;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** The service must not convert an untagged legacy bank receipt by guessing its units. */
class PaidActionsLegacyTransitionTest {
    @TempDir Path dir;
    final UUID owner = UUID.randomUUID();
    final String source = "teleports";
    final AtomicReference<ChrdkRegisterApi> current=new AtomicReference<>();
    MockedStatic<Bukkit> bukkit;
    @BeforeEach void setupBukkit() {
        var services=mock(ServicesManager.class);
        when(services.load(ChrdkRegisterApi.class)).thenAnswer(i->current.get());
        bukkit=mockStatic(Bukkit.class);
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
        bukkit.when(Bukkit::getServicesManager).thenReturn(services);
    }
    @AfterEach void closeBukkit() { bukkit.close(); }

    private PaidActionStore legacyWithRefund() throws Exception {
        var store = new PaidActionStore(dir); store.markRegistered();
        Path file = dir.resolve("paid-actions.json");
        var json = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        json.addProperty("schema", 1); Files.writeString(file, json.toString());
        store = new PaidActionStore(dir);
        var action = new PaidActionStore.Action(UUID.randomUUID(), owner, owner, 5, "tpa", "target", PaidActionStore.Phase.READY);
        store.publish(store.snapshot(), store.preview(action)); assertTrue(store.refundReady(action.id()));
        new ChargeJournal(dir, source, store.lineage());
        return store;
    }

    private BankStore bank() {
        var bank = new BankStore(dir.resolve("bank"), Logger.getAnonymousLogger()); bank.load(); assertTrue(bank.available()); return bank;
    }
    private ChrdkRegisterApi api(BankStore bank, boolean receiptsAvailable) { return api(bank, receiptsAvailable, false); }
    private ChrdkRegisterApi api(BankStore bank, boolean receiptsAvailable, boolean loseCreditAck) {
        return (ChrdkRegisterApi) Proxy.newProxyInstance(ChrdkRegisterApi.class.getClassLoader(), new Class<?>[]{ChrdkRegisterApi.class,BankCurrencyEpochProvider.class}, (proxy, method, a) -> switch (method.getName()) {
            case "bankCurrencyEpoch" -> "diamonds-v0";
            case "personalBankAvailable" -> bank.available();
            case "bankChargeSequence" -> bank.bankChargeSequence((String)a[0], (UUID)a[1]);
            case "incomeSourceAvailable" -> bank.incomeSourceAvailable((String)a[0], (UUID)a[1]);
            case "registerIncomeSource" -> bank.registerIncomeSource((String)a[0], (UUID)a[1]);
            case "incomeSourceReceipts" -> receiptsAvailable ? bank.incomeSourceReceipts((String)a[0], (UUID)a[1]) : null;
            case "creditEntitlementMinor" -> {
                boolean committed = bank.creditEntitlementMinor((String)a[0], (UUID)a[1], (String)a[2], (UUID)a[3], (long)a[4]);
                yield committed && !loseCreditAck;
            }
            case "creditEntitlement" -> throw new AssertionError("legacy credit must never be called");
            default -> throw new AssertionError("unexpected API " + method.getName());
        });
    }
    private PaidActions open(ChrdkRegisterApi api) throws Exception {
        var plugin = mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(dir.toFile());
        when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        current.set(api);
        return new PaidActions(plugin, () -> api, () -> null, source);
    }

    @Test void emptyAuthoritativeReceiptsConvertBeforeRefundAndReplayOnce() throws Exception {
        var legacy = legacyWithRefund(); var bank = bank(); assertTrue(bank.registerIncomeSource(source, legacy.lineage()));
        var payments = open(api(bank, true));
        assertFalse(payments.paused()); assertTrue(payments.store().minor());
        assertEquals(500, payments.store().refunds().get(owner)); assertEquals(500, bank.balanceMinor(owner));
        assertEquals(500, bank.creditedEntitlement(source, legacy.lineage(), owner.toString(), owner));
        payments.tick(); assertEquals(500, bank.balanceMinor(owner));
        payments = open(api(bank(), true)); assertFalse(payments.paused());
        assertEquals(500, bank().balanceMinor(owner));
    }

    @Test void readyIsConvertedBeforeRefundButExecutingRemainsUnresolved() throws Exception {
        var legacy=legacyWithRefund(); var other=UUID.randomUUID();
        var ready=new PaidActionStore.Action(UUID.randomUUID(), owner, owner, 3, "tpa", "target", PaidActionStore.Phase.READY);
        var executing=new PaidActionStore.Action(UUID.randomUUID(), other, other, 2, "tpa", "target", PaidActionStore.Phase.READY);
        legacy.publish(legacy.snapshot(),legacy.preview(ready));
        legacy.publish(legacy.snapshot(),legacy.preview(executing)); assertTrue(legacy.begin(executing.id()));
        var bank=bank(); assertTrue(bank.registerIncomeSource(source,legacy.lineage()));
        var payments=open(api(bank,true)); assertFalse(payments.paused());
        assertEquals(800,bank.balanceMinor(owner)); assertEquals(0,bank.balanceMinor(other));
        assertEquals(1,payments.store().actions().size());
        var kept=payments.store().actions().getFirst(); assertEquals(PaidActionStore.Phase.EXECUTING,kept.phase()); assertEquals(200,kept.price());
    }

    @Test void existingLegacyReceiptPausesWithoutRewritingOrRecrediting() throws Exception {
        var legacy = legacyWithRefund(); var bank = bank(); assertTrue(bank.registerIncomeSource(source, legacy.lineage()));
        assertTrue(bank.creditEntitlement(source, legacy.lineage(), owner.toString(), owner, 5));
        String beforeSource = Files.readString(dir.resolve("paid-actions.json"));
        String beforeBank = Files.readString(bank.file()); String beforeJournal = Files.readString(dir.resolve("bank-charge.json"));
        var payments = open(api(bank, true));
        assertTrue(payments.paused()); assertFalse(payments.store().minor());
        assertThrows(IllegalStateException.class, () -> payments.store().enableMinor());
        payments.flushRefunds(); payments.tick();
        assertEquals(beforeSource, Files.readString(dir.resolve("paid-actions.json")));
        assertEquals(beforeBank, Files.readString(bank.file())); assertEquals(beforeJournal, Files.readString(dir.resolve("bank-charge.json")));
        assertEquals(500, bank.balanceMinor(owner));
        var restarted = open(api(bank(), true)); assertTrue(restarted.paused()); assertFalse(restarted.store().minor());
        assertEquals(500, bank().balanceMinor(owner));
    }

    @Test void unavailableReceiptSnapshotAndBankCannotBecomeAnEmptyHistory() throws Exception {
        var legacy = legacyWithRefund(); var bank = bank(); assertTrue(bank.registerIncomeSource(source, legacy.lineage()));
        String beforeSource = Files.readString(dir.resolve("paid-actions.json")); String beforeBank = Files.readString(bank.file());
        var payments = open(api(bank, false)); assertTrue(payments.paused()); payments.flushRefunds(); payments.tick();
        assertEquals(beforeSource, Files.readString(dir.resolve("paid-actions.json"))); assertEquals(beforeBank, Files.readString(bank.file()));
        var disconnected = open(null); assertTrue(disconnected.paused());
        assertEquals(beforeSource, Files.readString(dir.resolve("paid-actions.json"))); assertEquals(beforeBank, Files.readString(bank.file()));
    }

    @Test void pristineUnregisteredSourceCanRegisterAndUpgrade() throws Exception {
        var initial=new PaidActionStore(dir); Path file=dir.resolve("paid-actions.json");
        var json=JsonParser.parseString(Files.readString(file)).getAsJsonObject(); json.addProperty("schema",1); Files.writeString(file,json.toString());
        new ChargeJournal(dir,source,initial.lineage()); var bank=bank();
        var payments=open(api(bank,true));
        assertFalse(payments.paused()); assertTrue(payments.store().minor()); assertTrue(payments.store().registered());
        assertTrue(bank.incomeSourceAvailable(source,initial.lineage())); assertTrue(bank.incomeSourceReceipts(source,initial.lineage()).isEmpty());
    }

    @Test void missingBankRegistrationWithObligationsDoesNotCreateSource() throws Exception {
        var legacy=legacyWithRefund(); var bank=bank(); String before=Files.readString(dir.resolve("paid-actions.json"));
        var payments=open(api(bank,true)); assertTrue(payments.paused()); assertFalse(payments.store().minor());
        assertFalse(bank.incomeSourceAvailable(source,legacy.lineage())); assertEquals(before,Files.readString(dir.resolve("paid-actions.json")));
        assertEquals(0,bank.balanceMinor(owner));
    }

    @Test void unresolvedChargeBlocksUpgradeAndRefund() throws Exception {
        var legacy=legacyWithRefund(); var bank=bank(); assertTrue(bank.registerIncomeSource(source,legacy.lineage()));
        var journal=new ChargeJournal(dir,source,legacy.lineage());
        var action=new PaidActionStore.Action(UUID.randomUUID(),owner,owner,3,"tpa","target",PaidActionStore.Phase.READY);
        String before=legacy.snapshot(), after=legacy.preview(action);
        String inventory=ChargeInventory.encode(new org.bukkit.inventory.ItemStack[36]);
        journal.prepare(owner,3,3,0,0,inventory,inventory,before,after);
        String sourceBefore=Files.readString(dir.resolve("paid-actions.json")); String journalBefore=Files.readString(dir.resolve("bank-charge.json"));
        var delegate=api(bank,true);
        var unknown=(ChrdkRegisterApi)Proxy.newProxyInstance(ChrdkRegisterApi.class.getClassLoader(),new Class<?>[]{ChrdkRegisterApi.class,BankCurrencyEpochProvider.class},
                (proxy,method,args)->method.getName().equals("bankChargeStatus") ? BankCharge.Status.UNAVAILABLE : method.invoke(delegate,args));
        var payments=open(unknown); assertTrue(payments.paused()); assertFalse(payments.store().minor());
        assertEquals(sourceBefore,Files.readString(dir.resolve("paid-actions.json")));
        assertEquals(journalBefore,Files.readString(dir.resolve("bank-charge.json"))); assertEquals(0,bank.balanceMinor(owner));
    }

    @Test void mismatchedBankChargeCursorBlocksUpgrade() throws Exception {
        var legacy=legacyWithRefund(); var bank=bank(); assertTrue(bank.registerIncomeSource(source,legacy.lineage()));
        bank.deposit(owner,"Synthetic",10); bank.saveNow(); String hash="a".repeat(64);
        var charge=new BankCharge(source,legacy.lineage(),1,UUID.randomUUID(),owner,1,1,0,0,hash,hash);
        assertTrue(bank.settleCharge(charge));
        String before=Files.readString(dir.resolve("paid-actions.json"));
        var payments=open(api(bank,true)); assertTrue(payments.paused()); assertFalse(payments.store().minor());
        assertEquals(before,Files.readString(dir.resolve("paid-actions.json"))); assertEquals(900,bank.balanceMinor(owner));
    }

    @Test void otherOwnersReceiptAlsoBlocksUpgrade() throws Exception {
        var legacy = legacyWithRefund(); var bank = bank(); assertTrue(bank.registerIncomeSource(source, legacy.lineage()));
        UUID other=UUID.randomUUID(); assertTrue(bank.creditEntitlement(source, legacy.lineage(), other.toString(), other, 4));
        String before=Files.readString(dir.resolve("paid-actions.json"));
        var payments=open(api(bank,true)); assertTrue(payments.paused()); assertFalse(payments.store().minor());
        assertEquals(before,Files.readString(dir.resolve("paid-actions.json"))); assertEquals(0,bank.balanceMinor(owner));
    }

    @Test void sourceUpgradeAcknowledgementLostThenRestartPaysOnce() throws Exception {
        var legacy=legacyWithRefund(); var bank=bank(); assertTrue(bank.registerIncomeSource(source,legacy.lineage()));
        var ambiguous=new PaidActionStore(dir,()->{throw new java.io.IOException("after replace");});
        assertThrows(java.io.IOException.class,ambiguous::enableMinor); assertFalse(ambiguous.healthy());
        assertEquals(0,bank.balanceMinor(owner));
        var recovered=open(api(bank(),true)); assertFalse(recovered.paused());
        assertTrue(recovered.store().minor()); assertEquals(500,bank().balanceMinor(owner));
        recovered.tick(); assertEquals(500,bank().balanceMinor(owner));
    }

    @Test void bankCreditAcknowledgementLostThenRestartDoesNotPayTwice() throws Exception {
        var legacy=legacyWithRefund(); var bank=bank(); assertTrue(bank.registerIncomeSource(source,legacy.lineage()));
        var payments=open(api(bank,true,true)); assertFalse(payments.paused()); assertEquals(500,bank.balanceMinor(owner));
        var restarted=open(api(bank(),true)); assertFalse(restarted.paused()); assertEquals(500,bank().balanceMinor(owner));
        restarted.tick(); assertEquals(500,bank().balanceMinor(owner));
    }

    @Test void failedSourceWriteDoesNotPayAndRestartCanFinish() throws Exception {
        var legacy = legacyWithRefund(); var bank = bank(); assertTrue(bank.registerIncomeSource(source, legacy.lineage()));
        String beforeSource = Files.readString(dir.resolve("paid-actions.json")); String beforeBank = Files.readString(bank.file());
        Path tmp = dir.resolve("paid-actions.json.tmp"); Files.createDirectory(tmp);
        var failed = open(api(bank, true)); assertTrue(failed.paused()); assertFalse(failed.store().healthy());
        assertEquals(beforeSource, Files.readString(dir.resolve("paid-actions.json"))); assertEquals(beforeBank, Files.readString(bank.file()));
        Files.delete(tmp);
        var recovered = open(api(bank(), true)); assertFalse(recovered.paused());
        assertEquals(500, bank().balanceMinor(owner)); recovered.tick(); assertEquals(500, bank().balanceMinor(owner));
    }
}
