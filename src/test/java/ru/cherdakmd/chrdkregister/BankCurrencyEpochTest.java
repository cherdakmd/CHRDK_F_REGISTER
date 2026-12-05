package ru.cherdakmd.chrdkregister;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.api.BankCurrencyEpochProvider;
import ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BankCurrencyEpochTest {
    @TempDir Path dir;
    private BankStore load() {
        var bank = new BankStore(dir, Logger.getAnonymousLogger()); bank.load(); return bank;
    }
    private ChrdkRegisterApiImpl api(RegisterPlugin plugin, BankStore bank) {
        return new ChrdkRegisterApiImpl(plugin, null, null, null, null, bank, null);
    }
    @Test void emptyAndPersistedLegacyBanksReportDiamondsWhenReady() throws Exception {
        var bank = load();
        var plugin = mock(RegisterPlugin.class); var service = mock(BankService.class);
        when(plugin.isEnabled()).thenReturn(true); when(plugin.bank()).thenReturn(service); when(service.enabled()).thenReturn(true);
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            ChrdkRegisterApi api = api(plugin, bank);
            assertInstanceOf(BankCurrencyEpochProvider.class, api);
            var capability = (BankCurrencyEpochProvider) api;
            assertEquals("diamonds-v0", capability.bankCurrencyEpoch());
            assertNotEquals(BankCurrencyEpochProvider.COINS_V1, capability.bankCurrencyEpoch());
            assertEquals(7, bank.deposit(UUID.randomUUID(), "Synthetic", 7)); bank.saveNow();
            var restored = api(plugin, load());
            assertEquals(BankCurrencyEpochProvider.LEGACY_DIAMONDS, restored.bankCurrencyEpoch());
            assertFalse(Files.readString(dir.resolve("bank.json")).contains("currencyEpoch"));
        }
    }
    @Test void absentDisabledOrOffThreadBankDoesNotClaimAnEpoch() {
        assertNull(api(null, null).bankCurrencyEpoch());
        var bank = load(); var plugin = mock(RegisterPlugin.class); var service = mock(BankService.class);
        when(plugin.bank()).thenReturn(service); when(service.enabled()).thenReturn(true);
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            var api = api(plugin, bank);
            assertNull(api.bankCurrencyEpoch(), "disabled plugin");
            when(plugin.isEnabled()).thenReturn(true); when(service.enabled()).thenReturn(false);
            assertNull(api.bankCurrencyEpoch(), "disabled service");
            when(service.enabled()).thenReturn(true); bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);
            assertNull(api.bankCurrencyEpoch(), "off main thread");
            when(plugin.bank()).thenReturn(null);
            assertNull(api.bankCurrencyEpoch(), "missing service");
        }
    }
    @Test void taggedOrFailedBankNeverClaimsLegacyOrCoins() throws Exception {
        Path file = dir.resolve("bank.json");
        String data = "{\"schema\":1,\"currencyEpoch\":\"coins-v1\",\"accounts\":{}}";
        Files.writeString(file, data); var bank = load(); assertFalse(bank.available());
        var plugin = mock(RegisterPlugin.class); var service = mock(BankService.class);
        when(plugin.isEnabled()).thenReturn(true); when(plugin.bank()).thenReturn(service); when(service.enabled()).thenReturn(true);
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            assertNull(api(plugin, bank).bankCurrencyEpoch(), "underlying bank unavailable even if service lies");
        }
        bank.flush(); assertEquals(data, Files.readString(file));
    }
}
