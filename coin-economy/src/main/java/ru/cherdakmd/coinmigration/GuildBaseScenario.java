package ru.cherdakmd.coinmigration;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Hypothetical 100:1 base-unit arithmetic. Not a guild/bank parser or a migration. */
public final class GuildBaseScenario {
    public static final long OLD_CAP=1_000_000L, NEW_CAP=100_000_000L;
    public enum Status { PENDING, ACTIVE }
    /** Old whole base-diamond units; not frozen /bal minor units. */
    public record Guild(long treasury,long warReturns,long duesReserve,long duesRate,Map<UUID,Long> nextDues) {
        public Guild { nextDues=Map.copyOf(nextDues); }
    }
    public record War(String challenger,String target,Status status,long wager) {
        public War {Objects.requireNonNull(challenger);Objects.requireNonNull(target);Objects.requireNonNull(status);}
    }
    /** The caller's flag is an assertion, not a check of the paid-action WAL or files. */
    public record Legacy(boolean noUnresolvedOperations,Map<String,Guild> guilds,
                         Map<UUID,Long> personalDebts,Map<String,War> wars) {
        public Legacy {guilds=Map.copyOf(guilds);personalDebts=Map.copyOf(personalDebts);wars=Map.copyOf(wars);}
    }
    /** All amounts are hypothetical whole base coins, not an executable format. */
    public record Preview(Map<String,Guild> guilds,Map<UUID,Long> personalDebts,Map<String,War> wars,
                          Map<String,Long> escrow,long collectiveFunds) {
        public Preview {guilds=Map.copyOf(guilds);personalDebts=Map.copyOf(personalDebts);wars=Map.copyOf(wars);escrow=Map.copyOf(escrow);}
    }
    private static long nonnegative(long n){if(n<0)throw new IllegalArgumentException("negative amount");return n;}
    private static long convert(long n){return Math.multiplyExact(nonnegative(n),100L);}
    private static void identifier(String s){if(s.isBlank())throw new IllegalArgumentException("blank identifier");}
    public static Preview preview(Legacy input) {
        Objects.requireNonNull(input);
        if(!input.noUnresolvedOperations())throw new IllegalArgumentException("unresolved financial operations");
        Map<String,Guild> guilds=new LinkedHashMap<>();Map<UUID,Long> debts=new LinkedHashMap<>();
        Map<String,War> wars=new LinkedHashMap<>();Map<String,Long> escrow=new LinkedHashMap<>();
        long collective=0;
        for(var entry:input.guilds().entrySet()) {
            identifier(entry.getKey());var g=entry.getValue();
            if(g.treasury()<0||g.treasury()>OLD_CAP||g.duesRate()<10||g.duesRate()>OLD_CAP
                    ||g.warReturns()<0||g.duesReserve()<0
                    ||(g.warReturns()>0||g.duesReserve()>0)&&g.treasury()!=OLD_CAP)
                throw new IllegalArgumentException("invalid guild amounts");
            Math.addExact(Math.addExact(g.treasury(),g.warReturns()),g.duesReserve());
            Map<UUID,Long> dues=new LinkedHashMap<>();
            for(var due:g.nextDues().entrySet()){
                if(due.getValue()<10||due.getValue()>OLD_CAP)throw new IllegalArgumentException("invalid frozen dues");
                dues.put(due.getKey(),convert(due.getValue()));
            }
            var next=new Guild(convert(g.treasury()),convert(g.warReturns()),convert(g.duesReserve()),convert(g.duesRate()),dues);
            collective=Math.addExact(collective,Math.addExact(Math.addExact(next.treasury(),next.warReturns()),next.duesReserve()));
            guilds.put(entry.getKey(),next);
        }
        for(var debt:input.personalDebts().entrySet())debts.put(debt.getKey(),convert(debt.getValue()));
        var reserved=new HashSet<String>();
        for(var entry:input.wars().entrySet()) {
            identifier(entry.getKey());var w=entry.getValue();
            if(!guilds.containsKey(w.challenger())||!guilds.containsKey(w.target())||w.challenger().equals(w.target())
                    ||!reserved.add(w.challenger())||!reserved.add(w.target())||w.wager()<0||w.wager()>OLD_CAP)
                throw new IllegalArgumentException("invalid war");
            long amount=convert(w.wager());
            long held=Math.multiplyExact(amount,w.status()==Status.PENDING?1L:2L);
            wars.put(entry.getKey(),new War(w.challenger(),w.target(),w.status(),amount));escrow.put(entry.getKey(),held);
            collective=Math.addExact(collective,held);
        }
        return new Preview(guilds,debts,wars,escrow,collective);
    }
    private GuildBaseScenario() { }
}
