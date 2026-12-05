package ru.cherdakmd.coinmigration;

import java.util.Map;
import java.util.Random;
import java.util.UUID;
import static ru.cherdakmd.coinmigration.GeneratorOutstandingAudit.*;

public final class GeneratorOutstandingAuditTest {
    private static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    private static void denied(Runnable action){try{action.run();}catch(IllegalArgumentException|ArithmeticException|NullPointerException expected){return;}throw new AssertionError("expected refusal");}
    private static Snapshot snapshot(UUID owner,UUID line,Primary primary,Map<UUID,Container> containers,Map<String,Long> awards,BankReceipt receipt){
        return new Snapshot(owner,line,true,true,line,true,true,primary,containers,awards,receipt);
    }
    public static void main(String[] args){
        UUID owner=UUID.randomUUID(),line=UUID.randomUUID(),core=UUID.randomUUID();
        String p0="payout-v2:"+owner+":0",p1="payout-v2:"+owner+":1";
        String c1="container-sale:"+core+":1",c2="container-sale:"+core+":2";
        var p=new Primary(130,5,1,100,true);var c=new Container(false,2,40,20);
        var awards=Map.of(p0,10L,p1,100L,c1,10L,c2,40L);
        var r=audit(snapshot(owner,line,p,Map.of(core,c),awards,new BankReceipt(80,9200)));
        check(r.journalTotalBase()==160&&r.paidBase()==80&&r.journalUnpaidBase()==80,"bank base difference");
        check(r.unjournaledBase()==50,"already reserved amounts counted only once");
        check(r.historicalCreditedCoinMinor()==920000&&r.receiptPresent(),"actual paid minor conversion, not base revaluation");
        var absent=audit(snapshot(owner,line,p,Map.of(core,c),Map.of(p0,10L,c1,10L),null));
        check(absent.unjournaledBase()==190&&absent.journalUnpaidBase()==20&&!absent.receiptPresent(),"pending without reservation stays in source");
        var finished=audit(snapshot(owner,line,new Primary(30,5,2,0,true),Map.of(core,new Container(false,2,0,20)),awards,new BankReceipt(160,19000)));
        check(finished.journalUnpaidBase()==0&&finished.unjournaledBase()==50,"finished retry does not double count");
        var retired=audit(snapshot(owner,line,new Primary(0,5,0,0,true),Map.of(core,new Container(true,1,0,0)),Map.of(c1,10L),new BankReceipt(10,500)));
        check(retired.journalUnpaidBase()==0&&retired.historicalCreditedCoinMinor()==50000,"retired history");
        denied(()->audit(new Snapshot(owner,line,true,true,UUID.randomUUID(),true,true,p,Map.of(core,c),awards,null)));
        denied(()->audit(new Snapshot(owner,line,true,true,line,true,false,p,Map.of(core,c),awards,null)));
        denied(()->audit(snapshot(owner,line,new Primary(130,5,1,100,false),Map.of(core,c),awards,null)));
        denied(()->audit(snapshot(owner,line,p,Map.of(core,c),awards,new BankReceipt(161,1))));
        denied(()->audit(snapshot(owner,line,p,Map.of(core,c),awards,new BankReceipt(-1,1))));
        denied(()->audit(snapshot(owner,line,p,Map.of(core,c),awards,new BankReceipt(1,Long.MAX_VALUE/100+1))));
        denied(()->audit(snapshot(owner,line,p,Map.of(core,c),Map.of(p0,10L,p1,99L,c1,10L),null)));
        denied(()->audit(snapshot(owner,line,p,Map.of(core,c),Map.of(p1,100L,c1,10L),null)));
        denied(()->audit(snapshot(owner,line,p,Map.of(core,c),Map.of(p0,10L,c2,40L),null)));
        denied(()->audit(snapshot(owner,line,p,Map.of(core,c),Map.of(p0,10L,"auto-sell:"+owner+":0:123",20L,c1,10L),null)));
        denied(()->audit(snapshot(owner,line,new Primary(0,5,0,0,true),Map.of(core,new Container(true,1,0,1)),Map.of(c1,10L),null)));
        denied(()->audit(snapshot(owner,line,new Primary(0,5,0,0,true),Map.of(),Map.of("payout:"+owner+":6",10L),null)));
        Random random=new Random(92055);
        for(int i=0;i<5000;i++){
            long pending=random.nextLong(1,1_000_001),extra=random.nextLong(1_000_001),paid=random.nextLong(pending+1);
            boolean seen=random.nextBoolean();
            var result=audit(snapshot(owner,line,new Primary(pending+extra,0,0,pending,true),Map.of(),seen?Map.of(p0,pending):Map.of(),seen?new BankReceipt(paid,paid*75):null));
            check(result.unjournaledBase()==extra+(seen?0:pending),"primary dedup property");
            check(result.journalUnpaidBase()==(seen?pending-paid:0),"unpaid property");
        }
        System.out.println("Generator audit: base vs paid minor, sequence conflicts, dedup and 5000 cases OK");
    }
}
