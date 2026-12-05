package ru.cherdakmd.chrdkfishing.bukkit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkfishing.RodToken;
import ru.cherdakmd.chrdkfishing.RodUpgradeJournal;
import ru.cherdakmd.chrdkregister.api.AuctionPayment;
import ru.cherdakmd.chrdkregister.api.BankCharge;
import ru.cherdakmd.chrdkregister.api.BankCurrencyEpochProvider;
import ru.cherdakmd.chrdkregister.api.ChargeInventory;
import ru.cherdakmd.chrdkregister.api.IncomeSourceLineageProvider;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CoreRodBankCurrencyTest {
    @TempDir Path dir;
    public interface OldApi extends IncomeSourceLineageProvider {
        boolean personalBankAvailable();
        boolean registerIncomeSource(String source, UUID lineage);
        long bankChargeSequence(String source, UUID lineage);
        BankCharge.Status bankChargeStatus(BankCharge payment);
        boolean commitBankCharge(Player player, BankCharge payment, ItemStack[] expected);
        long spendableBankBalanceMinor(UUID owner);
    }
    public interface Api extends OldApi, BankCurrencyEpochProvider { }
    private final UUID line=UUID.randomUUID(), owner=UUID.randomUUID(), transaction=UUID.randomUUID();
    private RodUpgradeJournal.Charge charge() { return new RodUpgradeJournal.Charge(line,1,transaction,owner,100,"before","after"); }
    private CoreRodBank bank(ServicesManager services, Class<?> api, String source) throws Exception {
        return new CoreRodBank(services,api,getClass().getClassLoader(),source);
    }
    @Test void unknownCurrencyBlocksAllFourSourcesAndBankOperations() throws Exception {
        var services=mock(ServicesManager.class); var api=mock(Api.class); when(services.load(Api.class)).thenReturn(api);
        for (String source : new String[]{"fishing-upgrades","fishing-bait","fishing-horizons-rod","fishing-horizons-bait"}) {
            var bank=bank(services,Api.class,source);
            for (String epoch : new String[]{null,"coins-v1","future",""}) {
                when(api.bankCurrencyEpoch()).thenReturn(epoch);
                assertEquals(-1,bank.spendable(owner)); assertEquals(-1,bank.cursor(line));
                assertEquals(RodUpgradeJournal.Status.UNAVAILABLE,bank.status(charge()));
                assertFalse(bank.supportsSnapshotCharge()); bank.charge(charge());
            }
        }
        verify(api,never()).spendableBankBalanceMinor(any()); verify(api,never()).bankChargeSequence(anyString(),any());
        verify(api,never()).bankChargeStatus(any()); verify(api,never()).commitBankCharge(any(),any(),any());
    }
    @Test void legacyCoreWithoutCapabilityOrReplacementFailsClosed() throws Exception {
        var services=mock(ServicesManager.class); var api=mock(OldApi.class); when(services.load(OldApi.class)).thenReturn(api);
        var bank=bank(services,OldApi.class,"fishing-bait");
        assertEquals(-1,bank.cursor(line)); assertEquals(-1,bank.spendable(owner));
        assertEquals(RodUpgradeJournal.Status.UNAVAILABLE,bank.status(charge())); bank.charge(charge());
        verify(api,never()).bankChargeSequence(anyString(),any()); verify(api,never()).bankChargeStatus(any());
        var first=mock(Api.class); var replacement=mock(Api.class); when(services.load(Api.class)).thenReturn(replacement);
        assertFalse(bank(services,Api.class,"fishing-upgrades").legacyCurrencyAvailable(first));
        verify(replacement,never()).bankChargeSequence(anyString(),any());
    }
    @Test void diamondBankUsesExpectedSourceChargeAndAmount() throws Exception {
        var services=mock(ServicesManager.class); var api=mock(Api.class); when(services.load(Api.class)).thenReturn(api);
        when(api.bankCurrencyEpoch()).thenReturn("diamonds-v0");
        when(api.bankChargeSequence("fishing-horizons-bait",line)).thenReturn(4L);
        when(api.spendableBankBalanceMinor(owner)).thenReturn(1234L);
        when(api.bankChargeStatus(any())).thenReturn(BankCharge.Status.COMMITTED);
        var bank=bank(services,Api.class,"fishing-horizons-bait");
        assertEquals(4,bank.cursor(line)); assertEquals(1234,bank.spendable(owner));
        assertEquals(RodUpgradeJournal.Status.COMMITTED,bank.status(charge()));
        var captor=org.mockito.ArgumentCaptor.forClass(BankCharge.class);
        verify(api).bankChargeStatus(captor.capture()); var payment=captor.getValue();
        assertEquals("fishing-horizons-bait",payment.source()); assertEquals(line,payment.lineage());
        assertEquals(owner,payment.payer()); assertEquals(transaction,payment.transaction());
        assertEquals(100,payment.price()); assertEquals(100,payment.debit()); assertEquals(0,payment.cash());
        assertTrue(payment.minor()); assertEquals(10000,payment.rateBps());
        assertEquals(AuctionPayment.hash("before","after"),payment.stateHash());
        var player=mock(Player.class); var items=new ItemStack[0];
        try (var bukkit=mockStatic(Bukkit.class); var codec=mockStatic(ChargeInventory.class)) {
            bukkit.when(()->Bukkit.getPlayer(owner)).thenReturn(player);
            codec.when(()->ChargeInventory.decode("before")).thenReturn(items);
            bank.charge(charge());
        }
        verify(api).commitBankCharge(eq(player),any(),same(items));
    }
    @Test void changedCurrencyCannotConfirmStatusOrBeginDebit() throws Exception {
        var services=mock(ServicesManager.class); var api=mock(Api.class); when(services.load(Api.class)).thenReturn(api);
        var bank=bank(services,Api.class,"fishing-upgrades");
        when(api.bankCurrencyEpoch()).thenReturn("diamonds-v0","coins-v1");
        when(api.bankChargeStatus(any())).thenReturn(BankCharge.Status.COMMITTED);
        assertEquals(RodUpgradeJournal.Status.UNAVAILABLE,bank.status(charge()));
        when(api.bankCurrencyEpoch()).thenReturn("diamonds-v0","coins-v1");
        when(api.spendableBankBalanceMinor(owner)).thenReturn(1234L);
        assertEquals(-1,bank.spendable(owner));
        when(api.bankCurrencyEpoch()).thenReturn("diamonds-v0","coins-v1");
        when(api.bankChargeSequence("fishing-upgrades",line)).thenReturn(2L);
        assertEquals(-1,bank.cursor(line));
        when(api.bankCurrencyEpoch()).thenReturn("diamonds-v0","coins-v1");
        var player=mock(Player.class); var items=new ItemStack[0];
        try (var bukkit=mockStatic(Bukkit.class); var codec=mockStatic(ChargeInventory.class)) {
            bukkit.when(()->Bukkit.getPlayer(owner)).thenReturn(player);
            codec.when(()->ChargeInventory.decode("before")).thenReturn(items);
            bank.charge(charge());
        }
        verify(api,never()).commitBankCharge(any(),any(),any());
    }
    @Test void setupRejectsBeforeWritingEitherJournalOrRegisteringSource() throws Exception {
        var services=mock(ServicesManager.class); var api=mock(Api.class); when(services.load(Api.class)).thenReturn(api);
        when(api.personalBankAvailable()).thenReturn(true);
        for (String epoch : new String[]{null,"coins-v1","future"}) {
            when(api.bankCurrencyEpoch()).thenReturn(epoch);
            assertThrows(Exception.class,()->RodUpgradeSetup.open(dir,services,Api.class,getClass().getClassLoader(),null,new byte[32],p->true,FishingGeneration.LEGACY));
            assertThrows(Exception.class,()->BaitPurchaseSetup.open(dir,services,Api.class,getClass().getClassLoader(),null,new byte[32],p->true,FishingGeneration.HORIZONS));
            for (String name : new String[]{"rod-lineage.txt","fishing-rods.db","bait-lineage.txt","fishing-bait.db"}) assertFalse(Files.exists(dir.resolve(name)));
        }
        verify(api,never()).incomeSourceLineage(anyString()); verify(api,never()).registerIncomeSource(anyString(),any());
    }
    @Test void pendingRodIsNotDebitedOrDeliveredWhenEpochChanges() throws Exception {
        var services=mock(ServicesManager.class); var api=mock(Api.class); when(services.load(Api.class)).thenReturn(api);
        when(api.bankCurrencyEpoch()).thenReturn("diamonds-v0");
        when(api.bankChargeSequence("fishing-upgrades",line)).thenReturn(0L);
        var bank=bank(services,Api.class,"fishing-upgrades"); byte[] key=new byte[32];
        var inventory=mock(RodUpgradeJournal.Inventory.class);
        try (var journal=new RodUpgradeJournal(dir.resolve("rod.db"),line,key,true)) {
            var token=RodToken.issue(key,UUID.randomUUID(),2);
            assertEquals(RodUpgradeJournal.Result.WAIT,journal.prepare(owner,transaction,null,token,100,"before","after",bank));
            when(api.bankCurrencyEpoch()).thenReturn("coins-v1");
            assertEquals(RodUpgradeJournal.Result.WAIT,journal.recover(bank,inventory,true));
            assertEquals(owner,journal.pendingOwner()); verifyNoInteractions(inventory);
            verify(api,never()).bankChargeStatus(any()); verify(api,never()).commitBankCharge(any(),any(),any());
        }
    }
}
