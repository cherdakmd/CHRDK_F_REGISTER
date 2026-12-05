package ru.cherdakmd.coinmigration;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import static ru.cherdakmd.coinmigration.MilestoneMoneyConversion.*;

public final class MilestoneMoneyConversionTest {
    private static void check(boolean value,String message) { if(!value) throw new AssertionError(message); }
    private static void denied(Runnable action) {
        try { action.run(); } catch(IllegalArgumentException | ArithmeticException | NullPointerException expected) { return; }
        throw new AssertionError("expected refusal");
    }
    private static Legacy input(UUID lineage,Map<UUID,Map<String,Award>> awards,Map<UUID,Long> receipts) {
        return new Legacy("achievements-money",lineage,true,true,lineage,true,awards,receipts);
    }
    public static void main(String[] args) {
        UUID lineage=UUID.randomUUID(), a=UUID.randomUUID(), b=UUID.randomUUID();
        var rows=new HashMap<String,Award>();
        rows.put("old",new Award(State.LEGACY_DONE,0)); rows.put("uncertain",new Award(State.LEGACY_UNCERTAIN,0));
        rows.put("new",new Award(State.MONEY,1234)); rows.put("new:2",new Award(State.MONEY,500));
        var awards=new HashMap<UUID,Map<String,Award>>(); awards.put(a,rows);
        var receipts=new HashMap<UUID,Long>(); receipts.put(a,1000L);
        var legacy=input(lineage,awards,receipts); rows.clear(); awards.clear(); receipts.clear();
        var p=preview(legacy);
        check(p.epoch().equals("coins-v1") && p.lineage().equals(lineage),"identity");
        check(p.awards().get(a).get("old").equals(new Award(State.LEGACY_DONE,0)),"done marker");
        check(p.awards().get(a).get("uncertain").equals(new Award(State.LEGACY_UNCERTAIN,0)),"uncertain marker");
        check(p.awards().get(a).get("new").minor()==123400 && p.receipts().get(a)==100000 && p.unpaid().get(a)==73400,"partial payment");
        var artifact=preview(new Legacy("artifact-money",lineage,true,true,lineage,true,Map.of(a,Map.of("x",new Award(State.MONEY,100))),Map.of(a,100L)));
        check(artifact.unpaid().get(a)==0,"full payment stays paid");
        var zero=preview(input(lineage,Map.of(a,Map.of("x",new Award(State.MONEY,0)),b,Map.of("x",new Award(State.LEGACY_DONE,0))),Map.of(a,0L)));
        check(zero.receipts().containsKey(a) && !zero.receipts().containsKey(b),"absent versus zero receipt");
        denied(() -> new Award(State.LEGACY_DONE,1));
        denied(() -> new Award(State.LEGACY_UNCERTAIN,1));
        denied(() -> new Award(State.MONEY,-1));
        denied(() -> preview(input(lineage,Map.of(a,Map.of("x",new Award(State.MONEY,1_000_000_001L))),Map.of())));
        check(preview(input(lineage,Map.of(a,Map.of("x",new Award(State.MONEY,1_000_000_000L))),Map.of())).awards().get(a).get("x").minor()==CURRENT_TARGET_AWARD_MAX_MINOR,"limit boundary");
        denied(() -> preview(new Legacy("quest-money",lineage,true,true,lineage,true,Map.of(),Map.of())));
        denied(() -> preview(new Legacy("artifact-money",lineage,false,true,lineage,true,Map.of(),Map.of())));
        denied(() -> preview(new Legacy("artifact-money",lineage,true,false,lineage,true,Map.of(),Map.of())));
        denied(() -> preview(new Legacy("artifact-money",lineage,true,true,lineage,false,Map.of(),Map.of())));
        denied(() -> preview(new Legacy("artifact-money",lineage,true,true,UUID.randomUUID(),true,Map.of(),Map.of())));
        denied(() -> preview(input(lineage,Map.of(a,Map.of("x",new Award(State.MONEY,10))),Map.of(a,11L))));
        denied(() -> preview(input(lineage,Map.of(a,Map.of("x",new Award(State.MONEY,10))),Map.of(b,0L))));
        denied(() -> preview(input(lineage,Map.of(a,Map.of("x",new Award(State.MONEY,10))),Map.of(a,-1L))));
        denied(() -> preview(input(lineage,Map.of(a,Map.of("Bad Key",new Award(State.MONEY,10))),Map.of())));
        denied(() -> preview(input(lineage,Map.of(a,Map.of()),Map.of())));
        try { p.awards().get(a).clear(); throw new AssertionError("mutable output"); } catch(UnsupportedOperationException expected) { }
        Random random=new Random(8492);
        for(int i=0;i<5000;i++) {
            long x=random.nextLong(1_000_001), y=random.nextLong(1_000_001), paid=random.nextLong(x+y+1);
            var result=preview(input(lineage,Map.of(a,Map.of("x",new Award(State.MONEY,x),"y",new Award(State.MONEY,y))),Map.of(a,paid)));
            check(result.unpaid().get(a)==(x+y-paid)*100,"preserve unpaid");
        }
        System.out.println("Milestone preview: markers, amounts, receipts, limits and 5000 cases OK");
    }
}
