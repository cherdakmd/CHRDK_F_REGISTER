package ru.cherdakmd.chrdkfishing.bukkit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkfishing.FishSaleJournal;
import ru.cherdakmd.chrdkregister.api.BankCurrencyEpochProvider;
import ru.cherdakmd.chrdkregister.api.IncomeSourceLineageProvider;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CoreSaleBankCurrencyTest {
    @TempDir Path dir;
    public interface OldApi extends IncomeSourceLineageProvider {
        boolean personalBankAvailable();
        boolean registerIncomeSource(String source, UUID lineage);
        boolean incomeSourceAvailable(String source, UUID lineage);
        Map<String, Long> incomeReceipts(String source, UUID lineage, UUID owner);
        Map<UUID, Map<String, Long>> incomeSourceReceipts(String source, UUID lineage);
        long creditedEntitlement(String source, UUID lineage, String key, UUID owner);
        boolean creditEntitlementMinor(String source, UUID lineage, String key, UUID owner, long total);
    }
    public interface Api extends OldApi, BankCurrencyEpochProvider { }
    @Test void unknownOrCoinCurrencyNeverReadsOrPaysEitherSaleSource() throws Exception {
        var services=mock(ServicesManager.class); var api=mock(Api.class); when(services.load(Api.class)).thenReturn(api);
        UUID line=UUID.randomUUID(), owner=UUID.randomUUID(), tx=UUID.randomUUID();
        for (String source : new String[]{"fishing-sale","fishing-horizons-sale"}) {
            var bank=new CoreSaleBank(services,Api.class,line,source);
            for (String epoch : new String[]{null,"coins-v1","unknown",""}) {
                when(api.bankCurrencyEpoch()).thenReturn(epoch);
                assertNull(bank.receipts(owner)); assertNull(bank.allReceipts());
                assertFalse(bank.accept(owner,FishSaleJournal.receiptKey(tx),100));
            }
        }
        verify(api,never()).incomeSourceAvailable(anyString(),any());
        verify(api,never()).incomeReceipts(anyString(),any(),any());
        verify(api,never()).incomeSourceReceipts(anyString(),any());
        verify(api,never()).creditedEntitlement(anyString(),any(),anyString(),any());
        verify(api,never()).creditEntitlementMinor(anyString(),any(),anyString(),any(),anyLong());
    }
    @Test void missingCapabilityAndServiceReplacementFailClosed() throws Exception {
        var services=mock(ServicesManager.class); var old=mock(OldApi.class); when(services.load(OldApi.class)).thenReturn(old);
        UUID line=UUID.randomUUID(), owner=UUID.randomUUID(), tx=UUID.randomUUID();
        var adapter=new CoreSaleBank(services,OldApi.class,line,"fishing-sale");
        assertNull(adapter.receipts(owner)); assertFalse(adapter.accept(owner,FishSaleJournal.receiptKey(tx),100));
        verify(old,never()).incomeSourceAvailable(anyString(),any());
        var a=mock(Api.class); var b=mock(Api.class); when(services.load(Api.class)).thenReturn(b);
        when(b.bankCurrencyEpoch()).thenReturn("diamonds-v0");
        assertFalse(CoreSaleBank.legacyCurrencyAvailable(services,Api.class,a));
        verify(a,never()).incomeSourceAvailable(anyString(),any()); verify(b,never()).incomeSourceAvailable(anyString(),any());
    }
    @Test void legacyCurrencyReadsAndCreditsWhenSourceIsRegistered() throws Exception {
        var services=mock(ServicesManager.class); var api=mock(Api.class); when(services.load(Api.class)).thenReturn(api);
        UUID line=UUID.randomUUID(), owner=UUID.randomUUID(), tx=UUID.randomUUID(); String source="fishing-horizons-sale";
        when(api.bankCurrencyEpoch()).thenReturn("diamonds-v0"); when(api.incomeSourceAvailable(source,line)).thenReturn(true);
        when(api.incomeReceipts(source,line,owner)).thenReturn(Map.of(tx.toString(),100L));
        when(api.incomeSourceReceipts(source,line)).thenReturn(Map.of(owner,Map.of(tx.toString(),100L)));
        when(api.creditedEntitlement(source,line,tx.toString(),owner)).thenReturn(0L);
        when(api.creditEntitlementMinor(source,line,tx.toString(),owner,100)).thenReturn(true);
        var bank=new CoreSaleBank(services,Api.class,line,source);
        assertEquals(Map.of(FishSaleJournal.receiptKey(tx),100L),bank.receipts(owner));
        assertEquals(Map.of(owner,Map.of(FishSaleJournal.receiptKey(tx),100L)),bank.allReceipts());
        assertTrue(bank.accept(owner,FishSaleJournal.receiptKey(tx),100));
        verify(api).creditEntitlementMinor(source,line,tx.toString(),owner,100);
    }
    @Test void currencyChangeAfterReceiptLookupCannotStartCreditOrConfirmOldReceipt() throws Exception {
        var services=mock(ServicesManager.class); var api=mock(Api.class); when(services.load(Api.class)).thenReturn(api);
        UUID line=UUID.randomUUID(), owner=UUID.randomUUID(), tx=UUID.randomUUID(); String source="fishing-sale";
        when(api.bankCurrencyEpoch()).thenReturn("diamonds-v0","coins-v1");
        when(api.incomeSourceAvailable(source,line)).thenReturn(true);
        when(api.creditedEntitlement(source,line,tx.toString(),owner)).thenReturn(100L);
        var bank=new CoreSaleBank(services,Api.class,line,source);
        assertFalse(bank.accept(owner,FishSaleJournal.receiptKey(tx),100));
        verify(api,never()).creditEntitlementMinor(anyString(),any(),anyString(),any(),anyLong());
    }
    @Test void setupRejectsCurrencyBeforeSaleFilesOrRegistration() throws Exception {
        var services=mock(ServicesManager.class); var api=mock(Api.class); when(services.load(Api.class)).thenReturn(api);
        when(api.personalBankAvailable()).thenReturn(true);
        for (String epoch : new String[]{null,"coins-v1","future"}) {
            when(api.bankCurrencyEpoch()).thenReturn(epoch);
            assertThrows(Exception.class,()->FishSaleSetup.open(dir,services,Api.class,getClass().getClassLoader(),null,new byte[32],p->true,FishingGeneration.LEGACY,false));
            assertFalse(Files.exists(dir.resolve("sale-lineage.txt")));
            assertFalse(Files.exists(dir.resolve("fishing-sales.db")));
        }
        verify(api,never()).incomeSourceLineage(anyString()); verify(api,never()).registerIncomeSource(anyString(),any());
    }
}
