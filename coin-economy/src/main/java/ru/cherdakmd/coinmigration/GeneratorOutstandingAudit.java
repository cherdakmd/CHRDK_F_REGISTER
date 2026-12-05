package ru.cherdakmd.coinmigration;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** One-owner, in-memory reconciliation experiment. Does not parse, write or migrate real stores. */
public final class GeneratorOutstandingAudit {
    private static final long LIMIT=1_000_000L, BANK_BASE_LIMIT=1_000_000_000L;
    public record Primary(long money,long legacyDay,long sequence,long pending,boolean legacyReconciled) { }
    /** A retired core has no pending sale or remaining debt, but its history still matters. */
    public record Container(boolean retired,long sequence,long pending,long moneyDebt) { }
    /** creditedMinor is actual historical /bal hundredths; base is whole base diamonds. */
    public record BankReceipt(long base,long creditedMinor) { }
    public record Snapshot(UUID owner,UUID journalLineage,boolean journalImported,boolean journalRegistered,
                           UUID bankLineage,boolean bankRegistered,boolean noOtherUnresolvedWork,
                           Primary primary,Map<UUID,Container> containers,Map<String,Long> awards,BankReceipt receipt) {
        public Snapshot {
            Objects.requireNonNull(owner);Objects.requireNonNull(journalLineage);Objects.requireNonNull(bankLineage);
            Objects.requireNonNull(primary);containers=Map.copyOf(containers);awards=Map.copyOf(awards);
        }
    }
    /** Base differences remain unpriced; historic paid value is converted from actual bank minor units. */
    public record Result(long journalTotalBase,long paidBase,long journalUnpaidBase,long unjournaledBase,
                         boolean receiptPresent,long historicalCreditedCoinMinor) { }
    private static long index(String value) {
        if(!value.matches("0|[1-9][0-9]{0,18}"))throw new IllegalArgumentException("noncanonical sequence");
        try{return Long.parseLong(value);}catch(NumberFormatException e){throw new IllegalArgumentException("sequence overflow",e);}
    }
    public static Result audit(Snapshot s) {
        Objects.requireNonNull(s);
        if(!s.noOtherUnresolvedWork()||!s.journalImported()||!s.journalRegistered()||!s.bankRegistered()
                ||!s.journalLineage().equals(s.bankLineage()))throw new IllegalArgumentException("unresolved or mismatched source");
        Primary p=s.primary();
        if(!p.legacyReconciled()||p.money()<0||p.legacyDay()<0||p.sequence()<0||p.pending()<0||p.pending()>LIMIT
                ||p.pending()>p.money()||p.pending()>0&&p.sequence()==Long.MAX_VALUE)throw new IllegalArgumentException("primary state");
        for(var row:s.containers().entrySet()) {
            Container c=row.getValue();
            if(c.sequence()<0||c.pending()<0||c.pending()>LIMIT||c.moneyDebt()<0||c.pending()>0&&c.sequence()==0
                    ||c.retired()&&(c.pending()!=0||c.moneyDebt()!=0))throw new IllegalArgumentException("container state");
        }
        long journalTotal=0,primaryCount=0;boolean primaryPendingSeen=false;
        Map<UUID,Long> counts=new LinkedHashMap<>();var pendingSeen=new java.util.HashSet<UUID>();
        String pfx="payout-v2:"+s.owner()+":";String legacy="payout:"+s.owner()+":";
        for(var award:s.awards().entrySet()) {
            String key=award.getKey();long amount=award.getValue();
            if(amount<0||amount>LIMIT)throw new IllegalArgumentException("invalid award amount");
            journalTotal=Math.addExact(journalTotal,amount);
            if(key.startsWith(pfx)) {
                long seq=index(key.substring(pfx.length()));
                if(amount==0||seq>p.sequence()||seq==p.sequence()&&(p.pending()==0||amount!=p.pending()))throw new IllegalArgumentException("payout history conflict");
                primaryCount=Math.addExact(primaryCount,1);
                if(seq==p.sequence())primaryPendingSeen=true;
            } else if(key.startsWith(legacy)) {
                long day=index(key.substring(legacy.length()));
                if(amount==0||day>p.legacyDay())throw new IllegalArgumentException("unreconciled legacy payout");
            } else if(key.startsWith("container-sale:")) {
                String[] parts=key.split(":",-1);
                if(parts.length!=3)throw new IllegalArgumentException("container key");
                UUID core=UUID.fromString(parts[1]);if(!core.toString().equals(parts[1]))throw new IllegalArgumentException("core id");
                Container c=s.containers().get(core);long seq=index(parts[2]);
                if(c==null||seq==0||seq>c.sequence()||amount==0
                        ||seq==c.sequence()&&c.pending()>0&&amount!=c.pending())throw new IllegalArgumentException("container history conflict");
                counts.merge(core,1L,Math::addExact);
                if(c.pending()>0&&seq==c.sequence())pendingSeen.add(core);
            } else {
                // Historical timestamp-based auto-sell and unknown events need independent reconciliation.
                throw new IllegalArgumentException("unsupported generator award event");
            }
        }
        if(journalTotal>BANK_BASE_LIMIT)throw new IllegalArgumentException("journal exceeds current bank base limit");
        if(primaryCount!=Math.addExact(p.sequence(),primaryPendingSeen?1:0))throw new IllegalArgumentException("missing payout history");
        long unjournaled=Math.subtractExact(p.money(),primaryPendingSeen?p.pending():0);
        for(var row:s.containers().entrySet()) {
            Container c=row.getValue();boolean seen=pendingSeen.contains(row.getKey());
            long completed=c.sequence()-(c.pending()>0?1:0);
            if(counts.getOrDefault(row.getKey(),0L)!=Math.addExact(completed,seen?1:0))throw new IllegalArgumentException("missing container history");
            unjournaled=Math.addExact(unjournaled,c.moneyDebt());
            if(c.pending()>0&&!seen)unjournaled=Math.addExact(unjournaled,c.pending());
        }
        var r=s.receipt();long paid=r==null?0:r.base(),credited=r==null?0:r.creditedMinor();
        if(paid<0||paid>journalTotal||credited<0)throw new IllegalArgumentException("bank receipt conflict");
        long actualCoins=Math.multiplyExact(credited,100L);
        return new Result(journalTotal,paid,Math.subtractExact(journalTotal,paid),unjournaled,r!=null,actualCoins);
    }
    private GeneratorOutstandingAudit() { }
}
