package ru.cherdakmd.chrdkregister.api;

import org.bukkit.Bukkit;
import java.util.function.Supplier;

/** A narrow recovery check, not a cross-process currency lock or a provenance proof. */
final class LegacyPaidActionCurrency {
    private final Supplier<ChrdkRegisterApi> lookup;
    private ChrdkRegisterApi bound;
    LegacyPaidActionCurrency(Supplier<ChrdkRegisterApi> lookup) { this.lookup=lookup; }

    synchronized ChrdkRegisterApi current() {
        try {
            if (!Bukkit.isPrimaryThread()) return null;
            ChrdkRegisterApi api=lookup.get();
            if (api==null || bound!=null&&api!=bound || Bukkit.getServicesManager().load(ChrdkRegisterApi.class)!=api
                    || !(api instanceof BankCurrencyEpochProvider provider) || !api.personalBankAvailable()
                    || !BankCurrencyEpochProvider.LEGACY_DIAMONDS.equals(provider.bankCurrencyEpoch())
                    || lookup.get()!=api || Bukkit.getServicesManager().load(ChrdkRegisterApi.class)!=api) return null;
            if(bound==null) bound=api;
            return api;
        } catch (RuntimeException | LinkageError error) { return null; }
    }
    boolean matches(ChrdkRegisterApi expected) { return expected!=null&&current()==expected; }
}
