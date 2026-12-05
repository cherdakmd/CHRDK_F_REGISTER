package ru.cherdakmd.coinmigration;

import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Experimental in-memory preview for ONE source: daily-rewards-money.
 * It does not read, write, validate, or synchronize BankStore/DailyStore files.
 */
public final class DailyMoneyConversion {
    public static final String SOURCE = "daily-rewards-money";
    public static final String NEW_EPOCH = "coins-v1";
    public static final long COINS_PER_DIAMOND = 100;

    /**
     * totals and receipts are old diamond hundredths, from complete and
     * independently validated snapshots. Absent receipt and explicit zero
     * remain distinct. This type is not proof of snapshot completeness.
     */
    public record Legacy(UUID journalLineage, boolean journalRegistered,
                         UUID bankLineage, boolean bankRegistered,
                         Map<UUID, Long> totals, Map<UUID, Long> receipts) {
        public Legacy {
            Objects.requireNonNull(journalLineage); Objects.requireNonNull(bankLineage);
            totals=Map.copyOf(totals); receipts=Map.copyOf(receipts);
        }
    }
    /** Values are coin hundredths; all keys and lineage remain unchanged. */
    public record Preview(String source, String epoch, UUID lineage,
                          Map<UUID, Long> totals, Map<UUID, Long> receipts,
                          Map<UUID, Long> unpaid) {
        public Preview {
            Objects.requireNonNull(source); Objects.requireNonNull(epoch); Objects.requireNonNull(lineage);
            totals=Map.copyOf(totals); receipts=Map.copyOf(receipts); unpaid=Map.copyOf(unpaid);
        }
    }
    public static Preview preview(Legacy source) {
        Objects.requireNonNull(source);
        if (!source.journalRegistered() || !source.bankRegistered() || !source.journalLineage().equals(source.bankLineage()))
            throw new IllegalArgumentException("unregistered or mismatched lineage");
        Map<UUID,Long> totals=new TreeMap<>(), receipts=new TreeMap<>(), unpaid=new TreeMap<>();
        for (var entry:source.totals().entrySet()) {
            long value=nonnegative(entry.getValue());
            totals.put(entry.getKey(),Math.multiplyExact(value,COINS_PER_DIAMOND));
        }
        for (var entry:source.receipts().entrySet()) {
            long paid=nonnegative(entry.getValue());
            Long total=source.totals().get(entry.getKey());
            if (total==null || paid>total) throw new IllegalArgumentException("receipt absent from or ahead of journal");
            receipts.put(entry.getKey(),Math.multiplyExact(paid,COINS_PER_DIAMOND));
        }
        for (var entry:totals.entrySet()) unpaid.put(entry.getKey(),Math.subtractExact(entry.getValue(),receipts.getOrDefault(entry.getKey(),0L)));
        return new Preview(SOURCE,NEW_EPOCH,source.journalLineage(),totals,receipts,unpaid);
    }
    private static long nonnegative(Long value) {
        Objects.requireNonNull(value);
        if (value<0) throw new IllegalArgumentException("negative total or receipt");
        return value;
    }
    private DailyMoneyConversion() { }
}
