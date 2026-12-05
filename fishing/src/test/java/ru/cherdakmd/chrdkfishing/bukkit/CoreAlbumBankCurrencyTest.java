package ru.cherdakmd.chrdkfishing.bukkit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkfishing.AlbumRewardJournal;
import ru.cherdakmd.chrdkregister.api.BankCurrencyEpochProvider;
import ru.cherdakmd.chrdkregister.api.IncomeSourceLineageProvider;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CoreAlbumBankCurrencyTest {
    @TempDir Path dir;
    public interface OldApi extends IncomeSourceLineageProvider {
        boolean personalBankAvailable();
        boolean incomeSourceAvailable(String source, UUID lineage);
        boolean registerIncomeSource(String source, UUID lineage);
        Map<UUID, Map<String, Long>> incomeSourceReceipts(String source, UUID lineage);
        boolean creditEntitlementMinor(String source, UUID lineage, String key, UUID owner, long total);
    }
    public interface Api extends OldApi, BankCurrencyEpochProvider { }

    @Test void wrongOrUnknownCurrencyNeverCallsReceiptsCreditOrSource() throws Exception {
        var services=mock(ServicesManager.class); var api=mock(Api.class); UUID line=UUID.randomUUID(), owner=UUID.randomUUID();
        when(services.load(Api.class)).thenReturn(api);
        var adapter=new CoreAlbumBank(services,Api.class);
        for (String epoch : new String[]{null,"coins-v1","future",""}) {
            when(api.bankCurrencyEpoch()).thenReturn(epoch);
            assertFalse(adapter.legacyCurrencyAvailable(api));
            assertNull(adapter.receipts(line)); assertFalse(adapter.credit(line,owner,50));
        }
        verify(api,never()).incomeSourceAvailable(anyString(),any());
        verify(api,never()).incomeSourceReceipts(anyString(),any());
        verify(api,never()).creditEntitlementMinor(anyString(),any(),anyString(),any(),anyLong());
        when(api.bankCurrencyEpoch()).thenReturn("diamonds-v0");
        when(api.incomeSourceAvailable("fishing-album",line)).thenReturn(true);
        when(api.incomeSourceReceipts("fishing-album",line)).thenReturn(Map.of(owner,Map.of(owner.toString(),50L)));
        when(api.creditEntitlementMinor("fishing-album",line,owner.toString(),owner,150)).thenReturn(true);
        assertTrue(adapter.legacyCurrencyAvailable(api));
        assertEquals(Map.of(owner,50L),adapter.receipts(line));
        assertTrue(adapter.credit(line,owner,150));
        assertFalse(adapter.legacyCurrencyAvailable(mock(Api.class)),"different service must not be registered");
    }
    @Test void oldCoreWithoutCapabilityCannotReadOrCredit() throws Exception {
        var services=mock(ServicesManager.class); var api=mock(OldApi.class); UUID line=UUID.randomUUID(), owner=UUID.randomUUID();
        when(services.load(OldApi.class)).thenReturn(api);
        var adapter=new CoreAlbumBank(services,OldApi.class);
        assertFalse(adapter.legacyCurrencyAvailable(api));
        assertNull(adapter.receipts(line)); assertFalse(adapter.credit(line,owner,50));
        verify(api,never()).incomeSourceAvailable(anyString(),any());
        verify(api,never()).incomeSourceReceipts(anyString(),any());
        verify(api,never()).creditEntitlementMinor(anyString(),any(),anyString(),any(),anyLong());
    }
    @Test void setupRejectsBeforeCreatingRewardIdentityDatabaseOrLatch() throws Exception {
        var services=mock(ServicesManager.class); var api=mock(Api.class); when(services.load(Api.class)).thenReturn(api);
        when(api.personalBankAvailable()).thenReturn(true);
        for (String epoch : new String[]{null,"coins-v1","future"}) {
            when(api.bankCurrencyEpoch()).thenReturn(epoch);
            assertThrows(Exception.class,()->AlbumRewardsSetup.open(dir,services,Api.class,getClass().getClassLoader(),null,p->true,true,true));
            assertFalse(Files.exists(dir.resolve("album-rewards-lineage.txt")));
            assertFalse(Files.exists(dir.resolve("album-rewards.db")));
            assertFalse(Files.exists(dir.resolve("horizons-rewards-started")));
        }
        verify(api,never()).incomeSourceLineage(anyString());
        verify(api,never()).creditEntitlementMinor(anyString(),any(),anyString(),any(),anyLong());
    }
    @Test void setupRejectsServiceReplacementBeforeRegistrationOrFiles() throws Exception {
        var services=mock(ServicesManager.class); var original=mock(Api.class); var replacement=mock(Api.class);
        when(services.load(Api.class)).thenReturn(original,replacement);
        when(original.personalBankAvailable()).thenReturn(true);
        when(replacement.bankCurrencyEpoch()).thenReturn("diamonds-v0");
        assertThrows(Exception.class,()->AlbumRewardsSetup.open(dir,services,Api.class,getClass().getClassLoader(),null,p->true,false,false));
        assertFalse(Files.exists(dir.resolve("album-rewards-lineage.txt")));
        assertFalse(Files.exists(dir.resolve("album-rewards.db")));
        verify(original,never()).incomeSourceLineage(anyString());
        verify(original,never()).registerIncomeSource(anyString(),any());
        verify(replacement,never()).registerIncomeSource(anyString(),any());
    }
    @Test void currencyChangeAfterLostBankResponseStopsRecoveryWithoutSecondCredit() throws Exception {
        var services=mock(ServicesManager.class); var api=mock(Api.class); UUID line=UUID.randomUUID(), owner=UUID.randomUUID();
        when(services.load(Api.class)).thenReturn(api); var epoch=new AtomicReference<>("diamonds-v0");
        when(api.bankCurrencyEpoch()).thenAnswer(x->epoch.get());
        when(api.incomeSourceAvailable("fishing-album",line)).thenReturn(true);
        var snapshot=new AtomicReference<Map<UUID,Map<String,Long>>>(Map.of());
        when(api.incomeSourceReceipts("fishing-album",line)).thenAnswer(x->snapshot.get());
        when(api.creditEntitlementMinor("fishing-album",line,owner.toString(),owner,150)).thenAnswer(x->{
            snapshot.set(Map.of(owner,Map.of(owner.toString(),150L))); throw new IllegalStateException("lost acknowledgement");
        });
        var bank=new CoreAlbumBank(services,Api.class);
        try (var journal=new AlbumRewardJournal(dir.resolve("album.db"),line,true)) {
            assertThrows(Exception.class,()->journal.claim(owner,10,bank));
            assertTrue(journal.hasUnsettled());
            epoch.set("coins-v1");
            assertEquals(AlbumRewardJournal.Result.CONFLICT,journal.recover(owner,bank));
            assertTrue(journal.hasUnsettled());
            verify(api,times(1)).creditEntitlementMinor("fishing-album",line,owner.toString(),owner,150);
            epoch.set("diamonds-v0");
            // The earlier outcome is still unresolved; this test does not authorize a retry.
        }
    }
}
