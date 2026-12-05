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
        final Map<String,Long> amounts=new HashMap<>(); final AtomicInteger attempts=new AtomicInteger();
        boolean ready=true, throwAfter=false, falseAfter=false, noWrite=false;
        @Override public synchronized boolean verifiedCoinContext(String source,UUID lineage,String epoch) {
            return ready && source.equals("random-box-coins") && epoch.equals("coins-v1");
        }
        @Override public synchronized long credited(String source,UUID lineage,String key,UUID owner) {
            return amounts.getOrDefault(key,0L);
        }
        @Override public synchronized boolean credit(String source,UUID lineage,String key,UUID owner,long amount) {
            attempts.incrementAndGet();
            if (!noWrite) amounts.put(key,amount);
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
                var delivery=new BoxCoinDelivery(journal,lineage,bank);
                UUID one=opening(journal,UUID.randomUUID(),"one","coins-v1:12345");
                bank.ready=false; check(delivery.deliver(one)==BoxCoinDelivery.Result.WAIT,"wrong epoch or unready bank waits");
                check(journal.opening(one).state()==BoxJournal.State.PENDING && bank.attempts.get()==0,"no mutation while unavailable");
                bank.ready=true; bank.falseAfter=true;
                check(delivery.deliver(one)==BoxCoinDelivery.Result.DELIVERED,"receipt confirms even false ack");
                check(bank.attempts.get()==1 && journal.opening(one).state()==BoxJournal.State.DELIVERED,"delivered receipt");
                check(delivery.deliver(one)==BoxCoinDelivery.Result.DELIVERED && bank.attempts.get()==1,"retry does not credit");
                bank.ready=false; check(delivery.deliver(one)==BoxCoinDelivery.Result.WAIT,"delivered still requires bank context");
                bank.ready=true; bank.amounts.remove(one.toString());
                check(delivery.deliver(one)==BoxCoinDelivery.Result.CONFLICT && bank.attempts.get()==1,"lost receipt never automatically paid again");
                bank.amounts.put(one.toString(),12345L);
                bank.falseAfter=false; bank.throwAfter=true;
                UUID uncertain=opening(journal,UUID.randomUUID(),"two","coins-v1:500");
                check(delivery.deliver(uncertain)==BoxCoinDelivery.Result.REVIEW,"unknown outcome quarantined");
                check(journal.opening(uncertain).state()==BoxJournal.State.REVIEW && bank.amounts.get(uncertain.toString())==500,"bank may have committed");
                int attempts=bank.attempts.get();
                check(delivery.deliver(uncertain)==BoxCoinDelivery.Result.REVIEW && attempts==bank.attempts.get(),"unknown outcome never retried");
                bank.throwAfter=false;
                UUID conflict=opening(journal,UUID.randomUUID(),"three","coins-v1:700");
                bank.amounts.put(conflict.toString(),701L);
                check(delivery.deliver(conflict)==BoxCoinDelivery.Result.CONFLICT && journal.opening(conflict).state()==BoxJournal.State.PENDING,"receipt conflict");
                UUID invalid=opening(journal,UUID.randomUUID(),"four","coins-v1:010");
                check(delivery.deliver(invalid)==BoxCoinDelivery.Result.CONFLICT,"malformed amount");
                UUID item=opening(journal,UUID.randomUUID(),"five","artifact:xyz");
                check(delivery.deliver(item)==BoxCoinDelivery.Result.NOT_COIN,"no item command execution");
                UUID maximum=opening(journal,UUID.randomUUID(),"six","coins-v1:100000000000");
                check(delivery.deliver(maximum)==BoxCoinDelivery.Result.DELIVERED,"maximum amount valid");
                UUID tooBig=opening(journal,UUID.randomUUID(),"seven","coins-v1:100000000001");
                check(delivery.deliver(tooBig)==BoxCoinDelivery.Result.CONFLICT,"overflow refused");
                UUID race=opening(journal,UUID.randomUUID(),"eight","coins-v1:900");
                int before=bank.attempts.get(); var pool=Executors.newFixedThreadPool(8); var start=new CountDownLatch(1);
                var tasks=new java.util.ArrayList<java.util.concurrent.Future<BoxCoinDelivery.Result>>();
                try {
                    for (int i=0;i<8;i++) tasks.add(pool.submit(() -> {start.await(); return delivery.deliver(race);}));
                    start.countDown(); for (var task:tasks) task.get(15,TimeUnit.SECONDS);
                    check(bank.attempts.get()==before+1 && journal.opening(race).state()==BoxJournal.State.DELIVERED,"one concurrent credit");
                } finally { pool.shutdownNow(); pool.awaitTermination(5,TimeUnit.SECONDS); }
            }
            System.out.println("Coin delivery draft: context gates, durable receipt, uncertainty quarantine and concurrent attempt OK");
        } finally {
            try (var files=Files.list(dir)) { for (var file:files.toList()) Files.deleteIfExists(file); }
            Files.deleteIfExists(dir);
        }
    }
}
