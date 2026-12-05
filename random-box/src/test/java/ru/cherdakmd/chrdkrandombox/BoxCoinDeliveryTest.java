package ru.cherdakmd.chrdkrandombox;

import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class BoxCoinDeliveryTest {
    private static void check(boolean value,String message) { if (!value) throw new AssertionError(message); }
    private static final class FakeBank implements BoxCoinDelivery.Bank {
        final Map<UUID,Map<String,Long>> amounts=new HashMap<>(); final AtomicInteger attempts=new AtomicInteger();
        boolean ready=true, snapshots=true, loseSnapshotAfter=false, throwAfter=false, falseAfter=false, noWrite=false;
        synchronized void put(UUID owner, UUID key, long amount) { amounts.computeIfAbsent(owner, ignored -> new HashMap<>()).put(key.toString(),amount); }
        synchronized void remove(UUID owner, UUID key) {
            var rows=amounts.get(owner); if (rows!=null) { rows.remove(key.toString()); if (rows.isEmpty()) amounts.remove(owner); }
        }
        @Override public synchronized boolean verifiedCoinContext(String source,UUID lineage,String epoch) {
            return ready && source.equals("random-box-coins") && epoch.equals("coins-v1");
        }
        @Override public synchronized Map<UUID,Map<String,Long>> receipts(String source,UUID lineage) {
            if (!snapshots) return null;
            Map<UUID,Map<String,Long>> copy=new HashMap<>();
            amounts.forEach((owner,rows)->copy.put(owner,Map.copyOf(rows))); return Map.copyOf(copy);
        }
        @Override public synchronized long credited(String source,UUID lineage,String key,UUID owner) {
            return amounts.getOrDefault(owner,Map.of()).getOrDefault(key,0L);
        }
        @Override public synchronized boolean credit(String source,UUID lineage,String key,UUID owner,long amount) {
            attempts.incrementAndGet();
            if (!noWrite) amounts.computeIfAbsent(owner,ignored -> new HashMap<>()).put(key,amount);
            if (loseSnapshotAfter) snapshots=false;
            if (throwAfter) throw new IllegalStateException("lost acknowledgement");
            return !falseAfter;
        }
    }
    private static UUID opening(BoxJournal j,UUID owner,String grantId,String payload) throws Exception {
        j.grant("site",grantId,owner,1); UUID id=UUID.randomUUID();
        j.open(id,owner,BoxOdds.DEFAULT_CURVE,n -> new BoxJournal.Reward("reward",payload)); return id;
    }
    public static void main(String[] args) throws Exception {
        Class.forName("org.sqlite.JDBC"); var dir=Files.createTempDirectory("box-coin-delivery-"); var path=dir.resolve("box.db");
        UUID lineage=UUID.randomUUID(); var bank=new FakeBank();
        try {
            try (var journal=new BoxJournal(path,lineage,true)) {
                try { new BoxCoinDelivery(journal,UUID.randomUUID(),bank); throw new AssertionError("wrong lineage accepted"); }
                catch (IllegalArgumentException expected) { }
                var delivery=new BoxCoinDelivery(journal,lineage,bank);
                UUID a=UUID.randomUUID(), one=opening(journal,a,"one","coins-v1:12345");
                bank.ready=false; check(delivery.deliver(one)==BoxCoinDelivery.Result.WAIT,"wrong epoch or unready bank waits");
                bank.ready=true; bank.snapshots=false;
                check(delivery.deliver(one)==BoxCoinDelivery.Result.WAIT && bank.attempts.get()==0,"missing snapshot never treated as empty");
                bank.snapshots=true; bank.falseAfter=true;
                check(delivery.deliver(one)==BoxCoinDelivery.Result.DELIVERED,"receipt confirms even false ack");
                check(bank.attempts.get()==1 && journal.opening(one).state()==BoxJournal.State.DELIVERED,"delivered receipt");
                check(delivery.deliver(one)==BoxCoinDelivery.Result.DELIVERED && bank.attempts.get()==1,"retry does not credit");
                bank.ready=false; check(delivery.deliver(one)==BoxCoinDelivery.Result.WAIT,"delivered still requires bank context");
                bank.ready=true; bank.remove(a,one);
                check(delivery.deliver(one)==BoxCoinDelivery.Result.CONFLICT && bank.attempts.get()==1,"lost receipt never automatically paid again");
                UUID b=UUID.randomUUID(), next=opening(journal,b,"next","coins-v1:200");
                check(delivery.deliver(next)==BoxCoinDelivery.Result.CONFLICT && bank.attempts.get()==1,"other owner's missing receipt blocks delivery");
                bank.put(a,one,12345);
                UUID foreign=UUID.randomUUID(); bank.put(a,foreign,1);
                check(delivery.deliver(next)==BoxCoinDelivery.Result.CONFLICT && bank.attempts.get()==1,"unknown receipt blocks delivery");
                bank.remove(a,foreign); bank.amounts.get(a).put("not-a-uuid",1L);
                check(delivery.deliver(next)==BoxCoinDelivery.Result.CONFLICT && bank.attempts.get()==1,"malformed receipt key blocks delivery");
                bank.amounts.get(a).remove("not-a-uuid"); bank.put(a,one,12344);
                check(delivery.deliver(next)==BoxCoinDelivery.Result.CONFLICT && bank.attempts.get()==1,"wrong historic amount blocks delivery");
                bank.remove(a,one); bank.put(b,one,12345);
                check(delivery.deliver(next)==BoxCoinDelivery.Result.CONFLICT && bank.attempts.get()==1,"wrong owner blocks delivery");
                bank.remove(b,one); bank.put(a,one,12345); bank.put(b,next,200);
                check(delivery.deliver(next)==BoxCoinDelivery.Result.CONFLICT && bank.attempts.get()==1,"pending receipt signals inconsistent snapshot");
                bank.remove(b,next); bank.falseAfter=false;
                check(delivery.deliver(next)==BoxCoinDelivery.Result.DELIVERED,"delivery after matching snapshot");
                bank.throwAfter=true;
                UUID c=UUID.randomUUID(), uncertain=opening(journal,c,"two","coins-v1:500");
                check(delivery.deliver(uncertain)==BoxCoinDelivery.Result.REVIEW,"unknown outcome quarantined");
                check(journal.opening(uncertain).state()==BoxJournal.State.REVIEW && bank.credited("",lineage,uncertain.toString(),c)==500,"bank may have committed");
                int attempts=bank.attempts.get();
                check(delivery.deliver(uncertain)==BoxCoinDelivery.Result.REVIEW && attempts==bank.attempts.get(),"unknown outcome never retried");
                bank.throwAfter=false; bank.loseSnapshotAfter=true;
                UUID d=UUID.randomUUID(), lostSnapshot=opening(journal,d,"lost-snapshot","coins-v1:750");
                check(delivery.deliver(lostSnapshot)==BoxCoinDelivery.Result.REVIEW,"missing post-credit snapshot quarantines");
                bank.loseSnapshotAfter=false; bank.snapshots=true;
                check(journal.opening(lostSnapshot).state()==BoxJournal.State.REVIEW && bank.credited("",lineage,lostSnapshot.toString(),d)==750,"credit may have committed");
                bank.noWrite=true;
                UUID notWritten=opening(journal,UUID.randomUUID(),"not-written","coins-v1:88");
                check(delivery.deliver(notWritten)==BoxCoinDelivery.Result.REVIEW,"unconfirmed write requires review");
                bank.noWrite=false; attempts=bank.attempts.get();
                check(delivery.deliver(notWritten)==BoxCoinDelivery.Result.REVIEW && bank.attempts.get()==attempts,"no automatic retry even without visible receipt");
                UUID item=opening(journal,UUID.randomUUID(),"item","artifact:xyz");
                check(delivery.deliver(item)==BoxCoinDelivery.Result.NOT_COIN,"no item command execution");
                UUID maximum=opening(journal,UUID.randomUUID(),"maximum","coins-v1:100000000000");
                check(delivery.deliver(maximum)==BoxCoinDelivery.Result.DELIVERED,"maximum amount valid");
                UUID race=opening(journal,UUID.randomUUID(),"race","coins-v1:900");
                int before=bank.attempts.get(); var pool=Executors.newFixedThreadPool(8); var start=new CountDownLatch(1);
                var tasks=new java.util.ArrayList<java.util.concurrent.Future<BoxCoinDelivery.Result>>();
                try {
                    for (int i=0;i<8;i++) tasks.add(pool.submit(() -> {start.await(); return delivery.deliver(race);}));
                    start.countDown(); for (var task:tasks) task.get(15,TimeUnit.SECONDS);
                    check(bank.attempts.get()==before+1 && journal.opening(race).state()==BoxJournal.State.DELIVERED,"one concurrent credit");
                } finally { pool.shutdownNow(); pool.awaitTermination(5,TimeUnit.SECONDS); }
                UUID tooBig=opening(journal,UUID.randomUUID(),"too-big","coins-v1:100000000001");
                check(delivery.deliver(tooBig)==BoxCoinDelivery.Result.CONFLICT,"overflow refused");
                UUID invalid=opening(journal,UUID.randomUUID(),"invalid","coins-v1:010");
                check(delivery.deliver(invalid)==BoxCoinDelivery.Result.CONFLICT,"malformed amount");
                UUID blocked=opening(journal,UUID.randomUUID(),"blocked","coins-v1:3");
                before=bank.attempts.get();
                check(delivery.deliver(blocked)==BoxCoinDelivery.Result.CONFLICT && before==bank.attempts.get(),"malformed historical coin blocks source");
            }
            System.out.println("Coin delivery draft: full receipt reconciliation, uncertainty quarantine and concurrent attempt OK");
        } finally {
            try (var files=Files.list(dir)) { for (var file:files.toList()) Files.deleteIfExists(file); }
            Files.deleteIfExists(dir);
        }
    }
}
