package ru.cherdakmd.coinmigration;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Pure arithmetic experiment for settled fishing-album rewards, NOT a migrator.
 * Inputs must be complete, current, mutually consistent snapshots, acquired
 * under exclusive ownership; none of those assumptions is proven here.
 */
public final class FishingAlbumConversion {
    private static final long[] LEGACY_TOTALS = {0, 50, 150, 350, 850};
    // AlbumRewardJournal.validate currently caps its stored target here.
    public static final long CURRENT_TARGET_MAX_MINOR = 1_000_000L;

    /** Legacy hundredths of diamonds; intentionally rejects unsettled payouts. */
    public record Progress(int paidStage, int targetStage, long confirmed, long target) { }
    /**
     * bankReceipts mirrors Core's raw source map, not CoreAlbumBank's flattened
     * projection; every owner's only accepted key is that owner's canonical UUID.
     * unitsIndependentlyEstablished is an external assertion, NOT evidence: Core
     * schema 10 does not itself distinguish legacy whole/minor receipt units.
     */
    public record Legacy(String source, UUID journalLineage, UUID bankLineage,
                         boolean bankRegistered, boolean unitsIndependentlyEstablished,
                         Map<UUID, Progress> progress, Map<UUID, Map<String, Long>> bankReceipts) {
        public Legacy {
            Objects.requireNonNull(source); Objects.requireNonNull(journalLineage); Objects.requireNonNull(bankLineage);
            progress = Map.copyOf(progress); bankReceipts = copyReceipts(bankReceipts);
        }
    }
    /** A preview cannot be applied to the current diamond-denominated journal or bank. */
    public record Preview(String source, String epoch, UUID lineage, Map<UUID, Progress> progress,
                          Map<UUID, Map<String, Long>> bankReceipts, Map<Integer, Long> scheduleMinor) {
        public Preview {
            progress = Map.copyOf(progress); bankReceipts = copyReceipts(bankReceipts);
            scheduleMinor = Map.copyOf(scheduleMinor);
        }
    }
    private static Map<UUID, Map<String, Long>> copyReceipts(Map<UUID, Map<String, Long>> raw) {
        Map<UUID, Map<String, Long>> copy = new LinkedHashMap<>();
        Objects.requireNonNull(raw).forEach((owner, entries) -> copy.put(Objects.requireNonNull(owner), Map.copyOf(entries)));
        return Map.copyOf(copy);
    }
    public static Preview preview(Legacy input) {
        Objects.requireNonNull(input);
        if (!input.source().equals("fishing-album") || !input.bankRegistered()
                || !input.journalLineage().equals(input.bankLineage()) || !input.unitsIndependentlyEstablished())
            throw new IllegalArgumentException("source, lineage or receipt units unknown");
        Map<Integer, Long> schedule = new LinkedHashMap<>();
        for (int stage = 0; stage < LEGACY_TOTALS.length; stage++) {
            long value = Math.multiplyExact(LEGACY_TOTALS[stage], 100L);
            if (value > CURRENT_TARGET_MAX_MINOR) throw new IllegalArgumentException("target exceeds current limit");
            schedule.put(stage, value);
        }
        Map<UUID, Progress> converted = new LinkedHashMap<>();
        for (var row : input.progress().entrySet()) {
            Progress p = row.getValue(); int stage = p.paidStage();
            if (stage < 0 || stage >= LEGACY_TOTALS.length || p.targetStage() != stage
                    || p.confirmed() != LEGACY_TOTALS[stage] || p.target() != p.confirmed()) {
                // Even if a receipt is within the old journal's permissible range,
                // do not infer what an unfinished or nonstandard claim means.
                throw new IllegalArgumentException("unfinished or nonstandard album progress");
            }
            long next = schedule.get(stage);
            converted.put(row.getKey(), new Progress(stage, stage, next, next));
        }
        Map<UUID, Map<String, Long>> receipts = new LinkedHashMap<>();
        for (var row : input.bankReceipts().entrySet()) {
            UUID owner = row.getKey(); var entries = row.getValue(); Progress progress = input.progress().get(owner);
            if (progress == null || progress.confirmed() == 0 || entries.size() != 1
                    || !entries.containsKey(owner.toString()) || entries.get(owner.toString()) != progress.confirmed()) {
                throw new IllegalArgumentException("album bank receipt mismatch");
            }
            receipts.put(owner, Map.of(owner.toString(), Math.multiplyExact(progress.confirmed(), 100L)));
        }
        for (var row : input.progress().entrySet()) {
            if (row.getValue().confirmed() > 0 && !input.bankReceipts().containsKey(row.getKey()))
                throw new IllegalArgumentException("settled album progress missing receipt");
        }
        return new Preview(input.source(), "coins-v1", input.journalLineage(), converted, receipts, schedule);
    }
    private FishingAlbumConversion() { }
}
