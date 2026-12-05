package ru.cherdakmd.coinmigration;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import static ru.cherdakmd.coinmigration.GuildBaseScenario.*;

public final class GuildBaseScenarioTest {
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    private static void denied(Runnable action){
        try{action.run();}catch(IllegalArgumentException|ArithmeticException|NullPointerException expected){return;}
        throw new AssertionError("expected refusal");
    }
    private static Guild guild(long balance){return new Guild(balance,0,0,10,Map.of());}
    public static void main(String[] args){
        UUID a=UUID.randomUUID();var dues=new HashMap<UUID,Long>(Map.of(a,17L));
        var guild=new Guild(OLD_CAP,31,45,20,dues);dues.put(a,77L);
        var input=new Legacy(true,Map.of("a",guild,"b",guild(100)),Map.of(a,123L),
                Map.of("war",new War("a","b",Status.PENDING,50)));
        var result=preview(input);
        check(result.guilds().get("a").treasury()==NEW_CAP&&result.guilds().get("a").warReturns()==3100&&result.guilds().get("a").duesReserve()==4500,"treasury reserves");
        check(result.guilds().get("a").duesRate()==2000&&result.guilds().get("a").nextDues().get(a)==1700,"frozen dues separate from current rate");
        check(result.personalDebts().get(a)==12300&&result.escrow().get("war")==5000,"debt and pending escrow");
        check(result.collectiveFunds()==(OLD_CAP+31+45+100+50)*100,"pending conservation");
        var active=preview(new Legacy(true,input.guilds(),input.personalDebts(),Map.of("war",new War("a","b",Status.ACTIVE,50))));
        check(active.escrow().get("war")==10000 && active.collectiveFunds()==result.collectiveFunds()+5000,"active second stake");
        denied(()->preview(new Legacy(false,input.guilds(),Map.of(),Map.of())));
        denied(()->preview(new Legacy(true,Map.of("a",new Guild(1,1,0,10,Map.of())),Map.of(),Map.of())));
        denied(()->preview(new Legacy(true,Map.of("a",new Guild(1,0,1,10,Map.of())),Map.of(),Map.of())));
        denied(()->preview(new Legacy(true,Map.of("a",guild(OLD_CAP+1)),Map.of(),Map.of())));
        denied(()->preview(new Legacy(true,Map.of("a",new Guild(0,0,0,9,Map.of())),Map.of(),Map.of())));
        denied(()->preview(new Legacy(true,Map.of("a",new Guild(0,0,0,10,Map.of(a,9L))),Map.of(),Map.of())));
        denied(()->preview(new Legacy(true,Map.of(),Map.of(a,-1L),Map.of())));
        denied(()->preview(new Legacy(true,Map.of(),Map.of(a,Long.MAX_VALUE/100+1),Map.of())));
        denied(()->preview(new Legacy(true,Map.of("a",new Guild(OLD_CAP,Long.MAX_VALUE,0,10,Map.of())),Map.of(),Map.of())));
        denied(()->preview(new Legacy(true,Map.of("a",new Guild(OLD_CAP,Long.MAX_VALUE/100,0,10,Map.of())),Map.of(),Map.of())));
        denied(()->preview(new Legacy(true,input.guilds(),Map.of(),Map.of("x",new War("a","missing",Status.ACTIVE,1)))));
        denied(()->preview(new Legacy(true,input.guilds(),Map.of(),Map.of("x",new War("a","a",Status.ACTIVE,1)))));
        denied(()->preview(new Legacy(true,Map.of("a",guild(1),"b",guild(1),"c",guild(1)),Map.of(),Map.of("x",new War("a","b",Status.ACTIVE,1),"y",new War("a","c",Status.PENDING,1)))));
        try{result.guilds().get("a").nextDues().clear();throw new AssertionError("mutable result");}catch(UnsupportedOperationException expected){}
        Random rng=new Random(44933);
        for(int i=0;i<5000;i++) {
            long one=rng.nextLong(OLD_CAP+1),two=rng.nextLong(OLD_CAP+1),wager=rng.nextLong(OLD_CAP+1);
            Status status=rng.nextBoolean()?Status.PENDING:Status.ACTIVE;
            var p=preview(new Legacy(true,Map.of("a",guild(one),"b",guild(two)),Map.of(),Map.of("w",new War("a","b",status,wager))));
            check(p.collectiveFunds()==(one+two+wager*(status==Status.ACTIVE?2:1))*100,"funds property");
        }
        System.out.println("Guild base scenario: reserves, debt, dues, escrow and 5000 cases OK");
    }
}
