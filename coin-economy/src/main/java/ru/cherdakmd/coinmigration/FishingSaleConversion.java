package ru.cherdakmd.coinmigration;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Pure experiment for a complete, already-validated fishing sale snapshot; NOT a migrator. */
public final class FishingSaleConversion {
    // Both FishSaleJournal's sales.amount constraint and CoreSaleBank's accept limit.
    public static final long CURRENT_SALE_MAX_MINOR = 1_000_000L;
    public enum Phase { PREPARED, REMOVED, PAID }
    public record Sale(UUID owner, long amountMinor, Phase phase) {
        public Sale {
            Objects.requireNonNull(owner); Objects.requireNonNull(phase);
            if (amountMinor < 1 || amountMinor > CURRENT_SALE_MAX_MINOR)
                throw new IllegalArgumentException("invalid legacy sale amount");
        }
    }
    /** Receipts use Core's transaction UUID keys, not the adapter's fishing:sale: prefix. */
    public record Legacy(String source, UUID journalLineage, UUID bankLineage,
                         boolean bankRegistered, Map<UUID, Sale> sales,
                         Map<UUID, Map<UUID, Long>> receipts) {
        public Legacy {
            Objects.requireNonNull(source); Objects.requireNonNull(journalLineage); Objects.requireNonNull(bankLineage);
            sales = Map.copyOf(sales); receipts = copyReceipts(receipts);
        }
    }
    /** REMOVED without a receipt is unresolved; this number is not an authorized payout. */
    public record Preview(String source, String epoch, UUID lineage, Map<UUID, Sale> sales,
                          Map<UUID, Map<UUID, Long>> receipts, long unconfirmedMinor) {
        public Preview { sales = Map.copyOf(sales); receipts = copyReceipts(receipts); }
    }
    private static Map<UUID, Map<UUID, Long>> copyReceipts(Map<UUID, Map<UUID, Long>> input) {
        Map<UUID, Map<UUID, Long>> copy = new LinkedHashMap<>();
        Objects.requireNonNull(input).forEach((owner, entries) -> copy.put(Objects.requireNonNull(owner), Map.copyOf(entries)));
        return Map.copyOf(copy);
    }
    public static Preview preview(Legacy input) {
        Objects.requireNonNull(input);
        if (!input.source().equals("fishing-sale") && !input.source().equals("fishing-horizons-sale"))
            throw new IllegalArgumentException("unsupported sale source");
        if (!input.bankRegistered() || !input.journalLineage().equals(input.bankLineage()))
            throw new IllegalArgumentException("unregistered or mismatched lineage");
        Map<UUID, Sale> converted = new LinkedHashMap<>();
        Map<UUID, UUID> activeOwners = new HashMap<>();
        for (var row : input.sales().entrySet()) {
            Sale sale = row.getValue();
            // Do not decide whether inventory removal happened at the migration boundary.
            if (sale.phase() == Phase.PREPARED) throw new IllegalArgumentException("unresolved inventory removal");
            if (sale.phase() == Phase.REMOVED && activeOwners.putIfAbsent(sale.owner(), row.getKey()) != null)
                throw new IllegalArgumentException("multiple active sales for owner");
            long amount = Math.multiplyExact(sale.amountMinor(), 100L);
            if (amount > CURRENT_SALE_MAX_MINOR) throw new IllegalArgumentException("converted sale exceeds current limit");
            converted.put(row.getKey(), new Sale(sale.owner(), amount, sale.phase()));
        }
        Map<UUID, Map<UUID, Long>> convertedReceipts = new LinkedHashMap<>();
        for (var owner : input.receipts().entrySet()) {
            if (owner.getValue().isEmpty()) throw new IllegalArgumentException("empty receipt owner");
            Map<UUID, Long> rows = new LinkedHashMap<>();
            for (var receipt : owner.getValue().entrySet()) {
                Sale sale = input.sales().get(receipt.getKey());
                if (sale == null || !sale.owner().equals(owner.getKey()) || receipt.getValue() != sale.amountMinor())
                    throw new IllegalArgumentException("receipt does not match sale");
                rows.put(receipt.getKey(), Math.multiplyExact(receipt.getValue(), 100L));
            }
            convertedReceipts.put(owner.getKey(), rows);
        }
        long unconfirmed = 0;
        for (var row : input.sales().entrySet()) {
            Sale sale = row.getValue();
            boolean present = input.receipts().getOrDefault(sale.owner(), Map.of()).containsKey(row.getKey());
            if (sale.phase() == Phase.PAID && !present) throw new IllegalArgumentException("paid sale missing receipt");
            if (sale.phase() == Phase.REMOVED && !present)
                unconfirmed = Math.addExact(unconfirmed, converted.get(row.getKey()).amountMinor());
        }
        return new Preview(input.source(), "coins-v1", input.journalLineage(), converted, convertedReceipts, unconfirmed);
    }
    private FishingSaleConversion() { }
}
