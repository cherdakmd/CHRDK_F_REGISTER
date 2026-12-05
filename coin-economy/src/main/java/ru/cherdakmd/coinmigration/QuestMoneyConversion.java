package ru.cherdakmd.coinmigration;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** In-memory arithmetic preview only; does not read, validate or write quest or bank files. */
public final class QuestMoneyConversion {
    public static final String SOURCE="quest-money";
    public static final long MAX_AWARD_MINOR=100_000_000_000L;
    /** Values are old /bal hundredths. A false ready flag causes the whole preview to refuse. */
    public record Award(long minor,boolean ready) {
        public Award {
            if(minor<0||minor>MAX_AWARD_MINOR)throw new IllegalArgumentException("invalid old quest amount");
        }
    }
    /** These are asserted snapshots, not proof of their completeness, provenance or currency. */
    public record Legacy(UUID journalLineage,boolean imported,boolean journalRegistered,
                         UUID bankLineage,boolean bankRegistered,
                         Map<UUID,Map<String,Award>> awards,Map<UUID,Long> receipts) {
        public Legacy {
            Objects.requireNonNull(journalLineage);Objects.requireNonNull(bankLineage);
            awards=copy(awards);receipts=Map.copyOf(receipts);
        }
    }
    /** All awards are READY; keys and zero completed markers remain unchanged. */
    public record Preview(String source,String epoch,UUID lineage,Map<UUID,Map<String,Award>> awards,
                          Map<UUID,Long> receipts,Map<UUID,Long> unpaid) {
        public Preview {awards=copy(awards);receipts=Map.copyOf(receipts);unpaid=Map.copyOf(unpaid);}
    }
    private static Map<UUID,Map<String,Award>> copy(Map<UUID,Map<String,Award>> input) {
        Map<UUID,Map<String,Award>> out=new LinkedHashMap<>();
        Objects.requireNonNull(input).forEach((id,rows)->out.put(Objects.requireNonNull(id),Map.copyOf(rows)));
        return Map.copyOf(out);
    }
    public static Preview preview(Legacy source) {
        Objects.requireNonNull(source);
        if(!source.imported()||!source.journalRegistered()||!source.bankRegistered()
                ||!source.journalLineage().equals(source.bankLineage()))
            throw new IllegalArgumentException("unregistered or mismatched lineage");
        Map<UUID,Map<String,Award>> awards=new LinkedHashMap<>();
        Map<UUID,Long> oldTotals=new LinkedHashMap<>(), newTotals=new LinkedHashMap<>();
        for(var owner:source.awards().entrySet()) {
            if(owner.getValue().isEmpty())throw new IllegalArgumentException("empty owner history");
            long oldTotal=0,newTotal=0;Map<String,Award> rows=new LinkedHashMap<>();
            for(var entry:owner.getValue().entrySet()) {
                if(!entry.getKey().matches("[a-z0-9][a-z0-9_-]{0,119}"))throw new IllegalArgumentException("invalid quest id");
                Award award=entry.getValue();
                // An unresolved inventory transfer needs independent recovery. Never guess its outcome.
                if(!award.ready())throw new IllegalArgumentException("unresolved inventory transfer");
                oldTotal=Math.addExact(oldTotal,award.minor());
                long amount=Math.multiplyExact(award.minor(),100L);
                if(amount>MAX_AWARD_MINOR)throw new IllegalArgumentException("new quest amount exceeds current limit");
                newTotal=Math.addExact(newTotal,amount);
                rows.put(entry.getKey(),new Award(amount,true));
            }
            awards.put(owner.getKey(),rows);oldTotals.put(owner.getKey(),oldTotal);newTotals.put(owner.getKey(),newTotal);
        }
        Map<UUID,Long> receipts=new LinkedHashMap<>(),unpaid=new LinkedHashMap<>();
        for(var entry:source.receipts().entrySet()) {
            Long total=oldTotals.get(entry.getKey());long paid=entry.getValue();
            if(paid<0||total==null||paid>total)throw new IllegalArgumentException("orphan or ahead receipt");
            receipts.put(entry.getKey(),Math.multiplyExact(paid,100L));
        }
        for(var entry:newTotals.entrySet())unpaid.put(entry.getKey(),Math.subtractExact(entry.getValue(),receipts.getOrDefault(entry.getKey(),0L)));
        return new Preview(SOURCE,"coins-v1",source.journalLineage(),awards,receipts,unpaid);
    }
    private QuestMoneyConversion() { }
}
