package ru.cherdakmd.chrdkclaims;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.bukkit.Bukkit;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;
import ru.cherdakmd.chrdkregister.api.BankCurrencyEpochProvider;
import ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi;
import ru.cherdakmd.chrdkregister.api.ClaimExchange;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Synthetic service fixture only: it does not prove data provenance or server-wide exclusivity. */
class ClaimBankBridgeCurrencyTest {
    @Test void requiresLegacyCapabilityAndRejectsServiceReplacement() {
        var plugin=mock(ClaimsPlugin.class); var services=mock(ServicesManager.class);
        var api=mock(ChrdkRegisterApi.class,withSettings().extraInterfaces(BankCurrencyEpochProvider.class));
        var other=mock(ChrdkRegisterApi.class,withSettings().extraInterfaces(BankCurrencyEpochProvider.class));
        var legacy=mock(ChrdkRegisterApi.class); var current=new AtomicReference<ChrdkRegisterApi>(api);
        var epoch=new AtomicReference<String>(null); UUID lineage=UUID.randomUUID();
        when(plugin.coreApi()).thenAnswer(i->current.get());
        when(services.load(ChrdkRegisterApi.class)).thenAnswer(i->current.get());
        when(api.personalBankAvailable()).thenReturn(true);
        when(((BankCurrencyEpochProvider)api).bankCurrencyEpoch()).thenAnswer(i->epoch.get());
        when(api.claimSourceRegistered(lineage)).thenReturn(true);
        when(api.claimExchangeSequence(lineage)).thenReturn(7L);
        when(other.personalBankAvailable()).thenReturn(true);
        when(((BankCurrencyEpochProvider)other).bankCurrencyEpoch()).thenReturn("diamonds-v0");
        try (var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var bridge=new ClaimBankBridge(plugin);
            assertFalse(bridge.currencyReady()); epoch.set("coins-v1");assertFalse(bridge.currencyReady());
            epoch.set("unknown");assertFalse(bridge.currencyReady());
            current.set(legacy);assertFalse(bridge.currencyReady());
            current.set(api);epoch.set("diamonds-v0");assertTrue(bridge.currencyReady());
            assertTrue(bridge.registered(lineage));assertEquals(7,bridge.sequence(lineage));
            current.set(other);assertFalse(bridge.currencyReady());assertFalse(bridge.register(lineage));
            assertEquals(-1,bridge.sequence(lineage));assertEquals(ClaimExchange.Status.UNAVAILABLE,bridge.commit(null));
            verify(other,never()).registerClaimSource(any());verify(other,never()).commitClaimExchange(isNull());
            current.set(api);bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);
            assertFalse(bridge.currencyReady());assertFalse(bridge.register(lineage));
            verify(api,never()).registerClaimSource(any());
        }
    }
    @Test void changedModeDuringReadsAndCommitCannotConfirmLegacyOperation() {
        var plugin=mock(ClaimsPlugin.class); var services=mock(ServicesManager.class);
        var api=mock(ChrdkRegisterApi.class,withSettings().extraInterfaces(BankCurrencyEpochProvider.class));
        var epoch=new AtomicReference<>("diamonds-v0"); UUID lineage=UUID.randomUUID();
        when(plugin.coreApi()).thenReturn(api);when(services.load(ChrdkRegisterApi.class)).thenReturn(api);
        when(api.personalBankAvailable()).thenReturn(true);
        when(((BankCurrencyEpochProvider)api).bankCurrencyEpoch()).thenAnswer(i->epoch.get());
        when(api.claimExchangeSequence(lineage)).thenAnswer(i->{epoch.set("coins-v1");return 3L;});
        when(api.claimExchangeStatus(null)).thenAnswer(i->{epoch.set("coins-v1");return ClaimExchange.Status.COMMITTED;});
        when(api.commitClaimExchange(null)).thenAnswer(i->{epoch.set("coins-v1");return ClaimExchange.Status.COMMITTED;});
        try (var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getServicesManager).thenReturn(services);
            var bridge=new ClaimBankBridge(plugin);
            assertEquals(-1,bridge.sequence(lineage));
            epoch.set("diamonds-v0");assertEquals(ClaimExchange.Status.UNAVAILABLE,bridge.status(null));
            epoch.set("diamonds-v0");assertEquals(ClaimExchange.Status.UNAVAILABLE,bridge.commit(null));
            verify(api,times(1)).commitClaimExchange(null); // It may have committed: caller must not assume failure.
        }
    }
}
