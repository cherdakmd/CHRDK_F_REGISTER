package ru.cherdakmd.chrdkrandombox;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Experimental Core adapter, NOT registered as a plugin service. The host must
 * hold a real exclusive lease against all writers/restores of BOTH the journal
 * and this bank source for the complete delivery, not just one method call.
 * The boolean callback reports that external lease; this class cannot acquire or
 * verify it. A full snapshot, correct bank currency and lineage are mandatory.
 * The first successfully verified service is pinned for this adapter's lifetime;
 * a replacement or changed context fails closed rather than mixing snapshots.
 * This detects some changes, not an ABA, mutation within one service, or races
 * between checks. It does not replace the exclusive lease.
 */
public final class CoreCoinBank implements BoxCoinDelivery.Bank {
    private static final long MAX_CREDIT_MINOR = 100_000_000_000L;
    private final Supplier<?> services;
    private final BooleanSupplier exclusive;
    private final UUID lineage;
    private final Class<?> api, epochProvider;
    private final Method available, epoch, sourceAvailable, allReceipts, credited, credit;
    // Accessed only while holding this instance's monitor. Never silently adopt a replacement.
    private Object boundService;

    /** Resolve the capability on Core's own classloader. Older Core fails closed. */
    public CoreCoinBank(Class<?> api, Supplier<?> services, UUID lineage, BooleanSupplier exclusive)
            throws ReflectiveOperationException {
        this.api=Objects.requireNonNull(api); this.services=Objects.requireNonNull(services);
        this.lineage=Objects.requireNonNull(lineage); this.exclusive=Objects.requireNonNull(exclusive);
        epochProvider=Class.forName("ru.cherdakmd.chrdkregister.api.BankCurrencyEpochProvider", false, api.getClassLoader());
        epoch=epochProvider.getMethod("bankCurrencyEpoch");
        available=api.getMethod("personalBankAvailable");
        sourceAvailable=api.getMethod("incomeSourceAvailable",String.class,UUID.class);
        allReceipts=api.getMethod("incomeSourceReceipts",String.class,UUID.class);
        credited=api.getMethod("creditedEntitlement",String.class,UUID.class,String.class,UUID.class);
        credit=api.getMethod("creditEntitlementMinor",String.class,UUID.class,String.class,UUID.class,long.class);
        if (epoch.getReturnType()!=String.class || available.getReturnType()!=boolean.class
                || sourceAvailable.getReturnType()!=boolean.class || !Map.class.isAssignableFrom(allReceipts.getReturnType())
                || credited.getReturnType()!=long.class || credit.getReturnType()!=boolean.class)
            throw new NoSuchMethodException("unsupported bank capability signatures");
    }
    private Object ready(String source, UUID requested, String requiredEpoch) throws Exception {
        if (!BoxCoinDelivery.SOURCE.equals(source) || !lineage.equals(requested)
                || !BoxCoinDelivery.EPOCH.equals(requiredEpoch) || !exclusive.getAsBoolean()) return null;
        Object service=services.get();
        if ((boundService!=null && boundService!=service) || !api.isInstance(service) || !epochProvider.isInstance(service)) return null;
        if (!Boolean.TRUE.equals(available.invoke(service)) || !BoxCoinDelivery.EPOCH.equals(epoch.invoke(service))
                || !Boolean.TRUE.equals(sourceAvailable.invoke(service,source,lineage))) return null;
        // Verify again after potentially re-entrant calls before pinning/using it.
        if (!Boolean.TRUE.equals(available.invoke(service)) || !BoxCoinDelivery.EPOCH.equals(epoch.invoke(service))
                || !exclusive.getAsBoolean() || services.get()!=service) return null;
        if (boundService==null) boundService=service;
        return service;
    }
    private static boolean canonicalKey(String key) {
        if (key==null) return false;
        try { return UUID.fromString(key).toString().equals(key); }
        catch (IllegalArgumentException invalid) { return false; }
    }
    @Override public synchronized boolean verifiedCoinContext(String source, UUID requested, String requiredEpoch) throws Exception {
        return ready(source,requested,requiredEpoch)!=null;
    }
    @Override public synchronized Map<UUID, Map<String, Long>> receipts(String source, UUID requested) throws Exception {
        Object service=ready(source,requested,BoxCoinDelivery.EPOCH); if (service==null) return null;
        Object value=allReceipts.invoke(service,source,lineage); if (value==null) return null;
        if (!(value instanceof Map<?,?> snapshot)) throw new IllegalStateException("invalid Core receipt snapshot");
        Map<UUID,Map<String,Long>> result=new LinkedHashMap<>();
        for (var row:snapshot.entrySet()) {
            if (!(row.getKey() instanceof UUID owner) || !(row.getValue() instanceof Map<?,?> entries) || entries.isEmpty())
                throw new IllegalStateException("invalid Core receipt owner");
            Map<String,Long> copy=new LinkedHashMap<>();
            for (var entry:entries.entrySet()) {
                if (!(entry.getKey() instanceof String key) || !canonicalKey(key)
                        || !(entry.getValue() instanceof Long amount) || amount<0 || copy.put(key,amount)!=null)
                    throw new IllegalStateException("invalid Core receipt");
            }
            if (result.put(owner,Map.copyOf(copy))!=null) throw new IllegalStateException("duplicate Core receipt owner");
        }
        // Reject results observed across a lost lease, mode change or service replacement.
        return ready(source,requested,BoxCoinDelivery.EPOCH)==service ? Map.copyOf(result) : null;
    }
    @Override public synchronized long credited(String source, UUID requested, String key, UUID owner) throws Exception {
        if (!canonicalKey(key) || owner==null) return -1;
        Object service=ready(source,requested,BoxCoinDelivery.EPOCH); if (service==null) return -1;
        long amount=(long) credited.invoke(service,source,lineage,key,owner);
        return amount<0 || ready(source,requested,BoxCoinDelivery.EPOCH)!=service ? -1 : amount;
    }
    @Override public synchronized boolean credit(String source, UUID requested, String key, UUID owner, long amountMinor) throws Exception {
        if (!canonicalKey(key) || owner==null || amountMinor<1 || amountMinor>MAX_CREDIT_MINOR) return false;
        Object service=ready(source,requested,BoxCoinDelivery.EPOCH); if (service==null) return false;
        // A false result or thrown exception can still mean the credit committed.
        boolean accepted=Boolean.TRUE.equals(credit.invoke(service,source,lineage,key,owner,amountMinor));
        return ready(source,requested,BoxCoinDelivery.EPOCH)==service && accepted;
    }
}
