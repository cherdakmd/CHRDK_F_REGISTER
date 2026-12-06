package ru.cherdakmd.chrdkclaims;

import org.bukkit.Bukkit;
import ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi;
import ru.cherdakmd.chrdkregister.api.ClaimExchange;
import java.util.*;

/** Legacy diamond-only Claims bank port. It does not establish data provenance or a cross-store lock. */
final class ClaimBankBridge implements ClaimFinance.Bank {
    private final ClaimsPlugin plugin;
    private ChrdkRegisterApi bound;
    ClaimBankBridge(ClaimsPlugin plugin) { this.plugin=plugin; }

    /** Resolve the optional capability from Core's classloader; an older or replaced service fails closed. */
    static boolean legacyCurrencyAvailable(ClaimsPlugin plugin, ChrdkRegisterApi expected) {
        try {
            if (!Bukkit.isPrimaryThread() || expected==null || plugin.coreApi()!=expected
                    || Bukkit.getServicesManager().load(ChrdkRegisterApi.class)!=expected) return false;
            Class<?> provider=Class.forName("ru.cherdakmd.chrdkregister.api.BankCurrencyEpochProvider",false,ChrdkRegisterApi.class.getClassLoader());
            if (!provider.isInstance(expected) || !expected.personalBankAvailable()
                    || !"diamonds-v0".equals(provider.getMethod("bankCurrencyEpoch").invoke(expected))) return false;
            return plugin.coreApi()==expected && Bukkit.getServicesManager().load(ChrdkRegisterApi.class)==expected;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) { return false; }
    }
    private synchronized ChrdkRegisterApi service() {
        ChrdkRegisterApi value=plugin.coreApi();
        if ((bound!=null&&bound!=value)||!legacyCurrencyAvailable(plugin,value)) return null;
        if(bound==null)bound=value;
        return value;
    }
    @Override public boolean currencyReady() { return service()!=null; }
    public boolean registered(UUID id) {
        var api=service(); if(api==null)return false; boolean result=api.claimSourceRegistered(id);
        return legacyCurrencyAvailable(plugin,api)&&result;
    }
    public boolean register(UUID id) {
        var api=service(); if(api==null)return false; boolean result=api.registerClaimSource(id);
        return legacyCurrencyAvailable(plugin,api)&&result;
    }
    public UUID registeredLineage() {
        var api=service(); if(api==null)return null; UUID result=api.claimSourceLineage();
        return legacyCurrencyAvailable(plugin,api)?result:null;
    }
    public long sequence(UUID lineage) {
        var api=service(); if(api==null)return -1; long result=api.claimExchangeSequence(lineage);
        return legacyCurrencyAvailable(plugin,api)?result:-1;
    }
    public boolean ready(String name) {
        var api=service();
        if(api==null||!plugin.store().moneyAvailable()||plugin.store().financialPending()!=null
                ||name==null||name.isBlank()||plugin.finance()==null||!plugin.finance().binding()) return false;
        boolean result=api.knownBankPlayer(name)!=null&&api.bankBalanceMinor(name)>=0;
        return legacyCurrencyAvailable(plugin,api)&&result;
    }
    public boolean minor() { return true; }
    /** Whole-unit view for legacy domain math; fractional balances are conservatively rounded down. */
    public long balance(String name) {
        var api=service(); if(api==null||!ready(name)||!legacyCurrencyAvailable(plugin,api))return 0;
        long minor=api.bankBalanceMinor(name);return minor<0||!legacyCurrencyAvailable(plugin,api)?0:minor/100;
    }
    /** No inventory tender: only spendable personal-bank funds count. */
    public long spendable(String name) {
        var api=service(); if(api==null||!ready(name)||!legacyCurrencyAvailable(plugin,api))return 0;
        var id=api.knownBankPlayer(name); if(id==null||!legacyCurrencyAvailable(plugin,api))return 0;
        long minor=api.spendableBankBalanceMinor(id);return minor<0||!legacyCurrencyAvailable(plugin,api)?0:minor/100;
    }
    public boolean exchange(Map<String,Long> changes,String payer) { return false; }
    public Map<UUID,Long> resolve(Map<String,Long> changes,String payer) {
        var api=service(); if(api==null||changes==null||changes.isEmpty()) return null;
        var baseDeltas=new LinkedHashMap<UUID,Long>(); var balances=new LinkedHashMap<UUID,Long>();
        try {
            for(var e:changes.entrySet()) {
                if(e.getValue()==null||!ready(e.getKey())||!legacyCurrencyAvailable(plugin,api)) return null;
                var id=api.knownBankPlayer(e.getKey()); if(id==null) return null;
                long minor=api.bankBalanceMinor(e.getKey()); if(minor<0||!legacyCurrencyAvailable(plugin,api))return null;
                Long prior=balances.putIfAbsent(id,minor); if(prior!=null&&prior.longValue()!=minor)return null;
                baseDeltas.merge(id,e.getValue(),Math::addExact);
            }
            var quote=api.diamondRate(); var resolved=new LinkedHashMap<UUID,Long>();
            for(var e:baseDeltas.entrySet()) {
                long base=e.getValue(); long magnitude=base<0?Math.negateExact(base):base;
                long scaled=quote.scaleMinor(Math.multiplyExact(magnitude,100L));
                long delta=base<0?Math.negateExact(scaled):scaled;
                long after=Math.addExact(balances.get(e.getKey()),delta);
                if(after<0||after>100_000_000_000L)return null;
                resolved.put(e.getKey(),delta);
            }
            return legacyCurrencyAvailable(plugin,api)?resolved:null;
        } catch(RuntimeException | LinkageError e) { return null; }
    }
    public ClaimExchange.Status status(ClaimExchange t) {
        var api=service(); if(api==null)return ClaimExchange.Status.UNAVAILABLE;
        var result=api.claimExchangeStatus(t);return legacyCurrencyAvailable(plugin,api)&&result!=null?result:ClaimExchange.Status.UNAVAILABLE;
    }
    public ClaimExchange.Status commit(ClaimExchange t) {
        var api=service(); if(api==null)return ClaimExchange.Status.UNAVAILABLE;
        var result=api.commitClaimExchange(t);return legacyCurrencyAvailable(plugin,api)&&result!=null?result:ClaimExchange.Status.UNAVAILABLE;
    }
}
