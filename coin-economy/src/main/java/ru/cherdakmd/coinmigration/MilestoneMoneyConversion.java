package ru.cherdakmd.coinmigration;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** In-memory experiment for FixedMoneyMilestones; does not read or write real stores. */
public final class MilestoneMoneyConversion {
    public static final long OLD_AWARD_MAX_MINOR = 100_000_000_000L;
    // Current FixedMoneyMilestones limit, not approval to use the converted data with that code.
    public static final long CURRENT_TARGET_AWARD_MAX_MINOR = 100_000_000_000L;
    public enum State { LEGACY_DONE, LEGACY_UNCERTAIN, MONEY }
    public record Award(State state,long minor) {
        public Award {
            Objects.requireNonNull(state);
            if (minor<0 || minor>OLD_AWARD_MAX_MINOR || state!=State.MONEY && minor!=0)
                throw new IllegalArgumentException("invalid legacy award");
        }
    }
    /** Full independent snapshots required; this class cannot prove freshness or completeness. */
    public record Legacy(String source,UUID journalLineage,boolean imported,boolean journalRegistered,
                         UUID bankLineage,boolean bankRegistered,Map<UUID,Map<String,Award>> awards,
                         Map<UUID,Long> receipts) {
        public Legacy {
            Objects.requireNonNull(source); Objects.requireNonNull(journalLineage); Objects.requireNonNull(bankLineage);
            awards=copyAwards(awards); receipts=Map.copyOf(receipts);
        }
    }
    public record Preview(String source,String epoch,UUID lineage,Map<UUID,Map<String,Award>> awards,
                          Map<UUID,Long> receipts,Map<UUID,Long> unpaid) {
        public Preview { awards=copyAwards(awards); receipts=Map.copyOf(receipts); unpaid=Map.copyOf(unpaid); }
    }
    private static Map<UUID,Map<String,Award>> copyAwards(Map<UUID,Map<String,Award>> awards) {
        Map<UUID,Map<String,Award>> copy=new LinkedHashMap<>();
        Objects.requireNonNull(awards).forEach((owner,rows)->copy.put(Objects.requireNonNull(owner),Map.copyOf(rows)));
        return Map.copyOf(copy);
    }
    public static Preview preview(Legacy source) {
        Objects.requireNonNull(source);
        if (!source.source().equals("achievements-money") && !source.source().equals("artifact-money"))
            throw new IllegalArgumentException("unsupported milestone source");
        if (!source.imported() || !source.journalRegistered() || !source.bankRegistered()
                || !source.journalLineage().equals(source.bankLineage()))
            throw new IllegalArgumentException("unregistered or mismatched lineage");
        Map<UUID,Map<String,Award>> converted=new LinkedHashMap<>();
        Map<UUID,Long> oldTotals=new LinkedHashMap<>(), newTotals=new LinkedHashMap<>();
        for (var owner:source.awards().entrySet()) {
            if (owner.getValue().isEmpty()) throw new IllegalArgumentException("empty owner history");
            long oldTotal=0, newTotal=0; Map<String,Award> next=new LinkedHashMap<>();
            for (var row:owner.getValue().entrySet()) {
                if (!row.getKey().matches("[a-z0-9][a-z0-9:_-]{0,119}")) throw new IllegalArgumentException("invalid award key");
                Award award=row.getValue(); long newAmount=award.minor();
                if (award.state()==State.MONEY) {
                    oldTotal=Math.addExact(oldTotal,award.minor());
                    newAmount=Math.multiplyExact(award.minor(),100L);
                    if (newAmount>CURRENT_TARGET_AWARD_MAX_MINOR) throw new IllegalArgumentException("new award exceeds current limit");
                    newTotal=Math.addExact(newTotal,newAmount);
                }
                next.put(row.getKey(),new Award(award.state(),newAmount));
            }
            converted.put(owner.getKey(),next); oldTotals.put(owner.getKey(),oldTotal); newTotals.put(owner.getKey(),newTotal);
        }
        Map<UUID,Long> receipts=new LinkedHashMap<>(), unpaid=new LinkedHashMap<>();
        for (var row:source.receipts().entrySet()) {
            long paid=row.getValue(); Long total=oldTotals.get(row.getKey());
            if (paid<0 || total==null || paid>total) throw new IllegalArgumentException("receipt absent from or ahead of journal");
            receipts.put(row.getKey(),Math.multiplyExact(paid,100L));
        }
        for(var row:newTotals.entrySet()) unpaid.put(row.getKey(),Math.subtractExact(row.getValue(),receipts.getOrDefault(row.getKey(),0L)));
        return new Preview(source.source(),"coins-v1",source.journalLineage(),converted,receipts,unpaid);
    }
    private MilestoneMoneyConversion() { }
}
