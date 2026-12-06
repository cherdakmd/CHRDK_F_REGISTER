package ru.cherdakmd.chrdkgoals;

import org.bukkit.Bukkit;
import ru.cherdakmd.chrdkregister.api.BankCurrencyEpochProvider;
import ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi;
import java.util.function.Supplier;

/** Observational fence, not a lock or proof of financial data provenance. */
final class GoalsLegacyCurrency {
    private final Supplier<ChrdkRegisterApi> lookup;
    private ChrdkRegisterApi bound;

    GoalsLegacyCurrency(Supplier<ChrdkRegisterApi> lookup) { this.lookup=lookup; }

    synchronized ChrdkRegisterApi current() {
        try {
            if (!Bukkit.isPrimaryThread()) return null;
            var api=lookup.get();
            if (api==null || bound!=null && api!=bound || Bukkit.getServicesManager().load(ChrdkRegisterApi.class)!=api
                    || !(api instanceof BankCurrencyEpochProvider provider) || !api.personalBankAvailable()
                    || !BankCurrencyEpochProvider.LEGACY_DIAMONDS.equals(provider.bankCurrencyEpoch())
                    || lookup.get()!=api || Bukkit.getServicesManager().load(ChrdkRegisterApi.class)!=api) return null;
            if (bound==null) bound=api;
            return api;
        } catch (RuntimeException | LinkageError error) { return null; }
    }

    boolean matches(ChrdkRegisterApi expected) { return expected!=null && current()==expected; }
}
