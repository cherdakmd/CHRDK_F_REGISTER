package ru.cherdakmd.chrdkrandombox;

import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import ru.cherdakmd.chrdkregister.api.BankCurrencyEpochProvider;

/** Synthetic Core-shaped fixture, not an integration test against a real Core server. */
public final class CoreCoinBankTest {
    public interface CoreApiFixture {
        boolean personalBankAvailable();
        boolean incomeSourceAvailable(String source, UUID lineage);
        Map<UUID,Map<String,Long>> incomeSourceReceipts(String source, UUID lineage);
        long creditedEntitlement(String source, UUID lineage, String key, UUID owner);
        boolean creditEntitlementMinor(String source, UUID lineage, String key, UUID owner, long amount);
    }
    public static final class LegacyService implements CoreApiFixture {
        public boolean personalBankAvailable() { return true; }
        public boolean incomeSourceAvailable(String s,UUID l) { return true; }
        public Map<UUID,Map<String,Long>> incomeSourceReceipts(String s,UUID l) { return Map.of(); }
        public long creditedEntitlement(String s,UUID l,String k,UUID o) { return 0; }
        public boolean creditEntitlementMinor(String s,UUID l,String k,UUID o,long a) { throw new AssertionError("legacy credited"); }
    }
    public static final class CoinService implements CoreApiFixture, BankCurrencyEpochProvider {
        final UUID lineage; final AtomicBoolean lease; final Map<UUID,Map<String,Long>> amounts=new HashMap<>();
        String epoch=LEGACY_DIAMONDS; boolean ready=true, unavailableSnapshot=false, loseLeaseAfterCredit=false;
        int writes; Map<?,?> overrideSnapshot;
        CoinService(UUID lineage,AtomicBoolean lease) { this.lineage=lineage; this.lease=lease; }
        public String bankCurrencyEpoch() { return epoch; }
        public boolean personalBankAvailable() { return ready; }
        public boolean incomeSourceAvailable(String source,UUID l) { return BoxCoinDelivery.SOURCE.equals(source) && lineage.equals(l); }
        @SuppressWarnings({"unchecked","rawtypes"}) public Map<UUID,Map<String,Long>> incomeSourceReceipts(String s,UUID l) {
            if (unavailableSnapshot) return null;
            if (overrideSnapshot!=null) return (Map) overrideSnapshot;
            var copy=new HashMap<UUID,Map<String,Long>>(); amounts.forEach((owner,rows)->copy.put(owner,Map.copyOf(rows)));
            return Map.copyOf(copy);
        }
        public long creditedEntitlement(String s,UUID l,String key,UUID owner) { return amounts.getOrDefault(owner,Map.of()).getOrDefault(key,0L); }
        public boolean creditEntitlementMinor(String s,UUID l,String key,UUID owner,long amount) {
            writes++; amounts.computeIfAbsent(owner,ignored -> new HashMap<>()).put(key,amount);
            if (loseLeaseAfterCredit) lease.set(false);
            return true;
        }
    }
    private static void check(boolean condition,String message) { if (!condition) throw new AssertionError(message); }
    private static UUID opening(BoxJournal journal,UUID owner,String event) throws Exception {
        journal.grant("site",event,owner,1); var id=UUID.randomUUID();
        journal.open(id,owner,BoxOdds.DEFAULT_CURVE,n -> new BoxJournal.Reward("coin","coins-v1:250")); return id;
    }
    public static void main(String[] args) throws Exception {
        Class.forName("org.sqlite.JDBC"); var dir=Files.createTempDirectory("core-coin-bank-");
        UUID lineage=UUID.randomUUID(), owner=UUID.randomUUID(); var lease=new AtomicBoolean(true);
        var service=new CoinService(lineage,lease); var current=new AtomicReference<Object>(service);
        try {
            try (var journal=new BoxJournal(dir.resolve("box.db"),lineage,true)) {
                var adapter=new CoreCoinBank(CoreApiFixture.class,current::get,lineage,lease::get);
                var delivery=new BoxCoinDelivery(journal,lineage,adapter); UUID request=opening(journal,owner,"one");
                check(delivery.deliver(request)==BoxCoinDelivery.Result.WAIT && service.writes==0,"legacy diamond bank refuses coin");
                current.set(new LegacyService());
                check(delivery.deliver(request)==BoxCoinDelivery.Result.WAIT,"missing epoch capability refuses coin");
                current.set(service); service.epoch=null;
                check(delivery.deliver(request)==BoxCoinDelivery.Result.WAIT,"unknown epoch refuses coin");
                service.epoch="coins-v2";
                check(delivery.deliver(request)==BoxCoinDelivery.Result.WAIT,"unrecognized epoch refuses coin");
                service.epoch=BankCurrencyEpochProvider.COINS_V1;
                check(!adapter.verifiedCoinContext("wrong-source",lineage,"coins-v1"),"wrong source");
                check(!adapter.verifiedCoinContext(BoxCoinDelivery.SOURCE,UUID.randomUUID(),"coins-v1"),"wrong lineage");
                check(!adapter.verifiedCoinContext(BoxCoinDelivery.SOURCE,lineage,"diamonds-v0"),"wrong requested epoch");
                lease.set(false); check(delivery.deliver(request)==BoxCoinDelivery.Result.WAIT,"missing exclusive lease");
                lease.set(true); service.ready=false; check(delivery.deliver(request)==BoxCoinDelivery.Result.WAIT,"unavailable bank");
                service.ready=true; service.unavailableSnapshot=true;
                check(delivery.deliver(request)==BoxCoinDelivery.Result.WAIT && service.writes==0,"unavailable snapshot");
                service.unavailableSnapshot=false;
                service.overrideSnapshot=Map.of(owner,Map.of(request.toString(),Integer.valueOf(250)));
                try { delivery.deliver(request); throw new AssertionError("accepted malformed receipt type"); }
                catch (IllegalStateException expected) { }
                check(service.writes==0 && journal.opening(request).state()==BoxJournal.State.PENDING,"bad receipt cannot credit");
                service.overrideSnapshot=null;
                check(!adapter.credit(BoxCoinDelivery.SOURCE,lineage,"not-a-uuid",owner,1),"invalid key");
                check(!adapter.credit(BoxCoinDelivery.SOURCE,lineage,request.toString(),owner,100_000_000_001L),"invalid amount");
                check(delivery.deliver(request)==BoxCoinDelivery.Result.DELIVERED && service.writes==1,"coin bank credit and receipt");
                check(delivery.deliver(request)==BoxCoinDelivery.Result.DELIVERED && service.writes==1,"idempotent retry");
                var snapshot=adapter.receipts(BoxCoinDelivery.SOURCE,lineage);
                try { snapshot.get(owner).clear(); throw new AssertionError("mutable snapshot"); } catch (UnsupportedOperationException expected) { }
                UUID other=UUID.randomUUID(), uncertain=opening(journal,other,"two"); service.loseLeaseAfterCredit=true;
                check(delivery.deliver(uncertain)==BoxCoinDelivery.Result.REVIEW && service.writes==2,"lost lease after call quarantines");
                lease.set(true); service.loseLeaseAfterCredit=false;
                check(delivery.deliver(uncertain)==BoxCoinDelivery.Result.REVIEW && service.writes==2,"uncertain credit not retried");
                current.set(null); check(!adapter.verifiedCoinContext(BoxCoinDelivery.SOURCE,lineage,"coins-v1"),"missing service");
            }
            try { new CoreCoinBank(String.class,current::get,lineage,lease::get); throw new AssertionError("accepted missing API methods"); }
            catch (ReflectiveOperationException expected) { }
            System.out.println("Core-shaped adapter: capability, denomination, lease, snapshots and uncertain credit OK");
        } finally {
            try (var files=Files.list(dir)) { for (var file:files.toList()) Files.deleteIfExists(file); }
            Files.deleteIfExists(dir);
        }
    }
}
