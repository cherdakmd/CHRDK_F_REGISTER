package ru.cherdakmd.coinmigration;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import static ru.cherdakmd.coinmigration.DailyMoneyConversion.*;

public final class DailyMoneyConversionTest {
    private static void check(boolean v,String message) { if (!v) throw new AssertionError(message); }
    private static void denied(Runnable f) {
        try { f.run(); } catch (IllegalArgumentException | ArithmeticException | NullPointerException expected) { return; }
        throw new AssertionError("expected refusal");
    }
    public static void main(String[] args) {
        UUID lineage=UUID.randomUUID(), a=UUID.randomUUID(), b=UUID.randomUUID(), c=UUID.randomUUID();
        Map<UUID,Long> source=new HashMap<>(Map.of(a,1234L,b,500L,c,0L));
        Map<UUID,Long> bank=new HashMap<>(Map.of(a,1000L,c,0L));
        var input=new Legacy(lineage,true,lineage,true,source,bank);
        source.put(a,999999L); bank.put(a,999999L); // Input snapshots are immutable.
        var result=preview(input);
        check(result.lineage().equals(lineage) && result.epoch().equals("coins-v1") && result.source().equals("daily-rewards-money"),"identity");
        check(result.totals().get(a)==123400 && result.receipts().get(a)==100000 && result.unpaid().get(a)==23400,"partly paid conversion");
        check(result.totals().get(b)==50000 && !result.receipts().containsKey(b) && result.unpaid().get(b)==50000,"absent receipt remains absent");
        check(result.receipts().containsKey(c) && result.receipts().get(c)==0 && result.unpaid().get(c)==0,"explicit zero remains present");
        check(preview(new Legacy(lineage,true,lineage,true,Map.of(a,1234L),Map.of(a,1234L))).unpaid().get(a)==0,"fully paid never becomes payable again");
        denied(() -> preview(new Legacy(lineage,false,lineage,true,Map.of(),Map.of())));
        denied(() -> preview(new Legacy(lineage,true,lineage,false,Map.of(),Map.of())));
        denied(() -> preview(new Legacy(lineage,true,UUID.randomUUID(),true,Map.of(),Map.of())));
        denied(() -> preview(new Legacy(lineage,true,lineage,true,Map.of(a,1L),Map.of(a,2L))));
        denied(() -> preview(new Legacy(lineage,true,lineage,true,Map.of(a,1L),Map.of(b,0L))));
        denied(() -> preview(new Legacy(lineage,true,lineage,true,Map.of(a,-1L),Map.of())));
        denied(() -> preview(new Legacy(lineage,true,lineage,true,Map.of(a,1L),Map.of(a,-1L))));
        denied(() -> preview(new Legacy(lineage,true,lineage,true,Map.of(a,Long.MAX_VALUE/100+1),Map.of())));
        long max=Long.MAX_VALUE/100;
        check(preview(new Legacy(lineage,true,lineage,true,Map.of(a,max),Map.of(a,max))).totals().get(a)==max*100,"overflow boundary");
        Random rng=new Random(8675309);
        for (int i=0;i<5000;i++) {
            long total=rng.nextLong(1_000_000_001L), paid=rng.nextLong(total+1);
            var p=preview(new Legacy(lineage,true,lineage,true,Map.of(a,total),Map.of(a,paid)));
            check(p.unpaid().get(a)==(total-paid)*100 && p.receipts().get(a)==paid*100,"property: preserve unpaid debt");
        }
        try { result.unpaid().put(a,0L); throw new AssertionError("mutable preview"); }
        catch (UnsupportedOperationException expected) { }
        System.out.println("Daily money conversion preview: lineage, receipts, unpaid delta, overflow and replay invariants OK");
    }
}
