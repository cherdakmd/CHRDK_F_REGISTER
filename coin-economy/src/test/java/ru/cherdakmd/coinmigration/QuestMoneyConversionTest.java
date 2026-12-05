package ru.cherdakmd.coinmigration;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import static ru.cherdakmd.coinmigration.QuestMoneyConversion.*;

public final class QuestMoneyConversionTest {
    private static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    private static void denied(Runnable action){
        try{action.run();}catch(IllegalArgumentException|ArithmeticException|NullPointerException expected){return;}
        throw new AssertionError("expected refusal");
    }
    private static Legacy input(UUID lineage,Map<UUID,Map<String,Award>> awards,Map<UUID,Long> receipts){
        return new Legacy(lineage,true,true,lineage,true,awards,receipts);
    }
    public static void main(String[] args){
        UUID lineage=UUID.randomUUID(),a=UUID.randomUUID(),b=UUID.randomUUID();
        var rows=new HashMap<String,Award>(Map.of("legacy",new Award(0,true),"gather",new Award(1234,true),"kill",new Award(500,true)));
        var owners=new HashMap<UUID,Map<String,Award>>();owners.put(a,rows);owners.put(b,Map.of("admin",new Award(0,true)));
        var receipts=new HashMap<UUID,Long>();receipts.put(a,1000L);receipts.put(b,0L);
        var legacy=input(lineage,owners,receipts);rows.clear();owners.clear();receipts.clear();
        var result=preview(legacy);
        check(result.source().equals(SOURCE)&&result.epoch().equals("coins-v1")&&result.lineage().equals(lineage),"identity");
        check(result.awards().get(a).get("legacy").equals(new Award(0,true)),"zero marker");
        check(result.awards().get(a).get("gather").minor()==123400&&result.receipts().get(a)==100000&&result.unpaid().get(a)==73400,"partial payment");
        check(result.receipts().containsKey(b)&&result.receipts().get(b)==0,"explicit zero receipt");
        var paid=preview(input(lineage,Map.of(a,Map.of("x",new Award(42,true)),b,Map.of("x",new Award(0,true))),Map.of(a,42L)));
        check(paid.unpaid().get(a)==0&&!paid.receipts().containsKey(b),"paid and absent receipt");
        // Pending is refused even if zero, regardless of other READY awards or receipt state.
        denied(()->preview(input(lineage,Map.of(a,Map.of("x",new Award(0,false))),Map.of())));
        denied(()->preview(input(lineage,Map.of(a,Map.of("ready",new Award(100,true),"pending",new Award(10,false))),Map.of(a,100L))));
        denied(()->preview(new Legacy(lineage,false,true,lineage,true,Map.of(),Map.of())));
        denied(()->preview(new Legacy(lineage,true,false,lineage,true,Map.of(),Map.of())));
        denied(()->preview(new Legacy(lineage,true,true,lineage,false,Map.of(),Map.of())));
        denied(()->preview(new Legacy(lineage,true,true,UUID.randomUUID(),true,Map.of(),Map.of())));
        denied(()->preview(input(lineage,Map.of(a,Map.of("x",new Award(10,true))),Map.of(a,11L))));
        denied(()->preview(input(lineage,Map.of(a,Map.of("x",new Award(10,true))),Map.of(b,0L))));
        denied(()->preview(input(lineage,Map.of(a,Map.of("x",new Award(10,true))),Map.of(a,-1L))));
        denied(()->preview(input(lineage,Map.of(a,Map.of("not:quest",new Award(0,true))),Map.of())));
        denied(()->preview(input(lineage,Map.of(a,Map.of()),Map.of())));
        denied(()->new Award(-1,true));
        denied(()->preview(input(lineage,Map.of(a,Map.of("x",new Award(1_000_000_001L,true))),Map.of())));
        check(preview(input(lineage,Map.of(a,Map.of("x",new Award(1_000_000_000L,true))),Map.of())).awards().get(a).get("x").minor()==MAX_AWARD_MINOR,"amount boundary");
        try{result.awards().get(a).clear();throw new AssertionError("mutable output");}catch(UnsupportedOperationException expected){}
        Random rng=new Random(10877);
        for(int i=0;i<5000;i++){
            long x=rng.nextLong(1_000_001),y=rng.nextLong(1_000_001),amount=rng.nextLong(x+y+1);
            var p=preview(input(lineage,Map.of(a,Map.of("x",new Award(x,true),"y",new Award(y,true))),Map.of(a,amount)));
            check(p.unpaid().get(a)==(x+y-amount)*100,"unpaid property");
        }
        System.out.println("Quest preview: READY markers, pending refusal, lineage, receipts and 5000 cases OK");
    }
}
