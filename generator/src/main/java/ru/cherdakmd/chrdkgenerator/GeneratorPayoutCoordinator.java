package ru.cherdakmd.chrdkgenerator;

import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** Долговечный переход от копилки к идемпотентному денежному обязательству. */
final class GeneratorPayoutCoordinator {
    static final long MAX_OBLIGATION = 1_000_000L;

    interface Ledger {
        Map<String, Long> reservations(UUID owner);
        boolean accept(String key, long amount);
    }

    private GeneratorPayoutCoordinator() { }

    static String key(UUID owner, long sequence) {
        return "payout-v2:" + owner + ":" + sequence;
    }

    /** Один технический пакет за вызов; незавершённый пакет восстанавливается первым. */
    static boolean run(GeneratorStore store, UUID owner, Ledger ledger) {
        if (store == null || owner == null || ledger == null || !store.payoutCheckpoint()) return false;
        var state = store.payoutState(owner);
        if (state == null) return false;
        Map<String, Long> reservations = ledger.reservations(owner);
        if (!matchesHistory(owner, state, reservations)) return false;
        if (!state.legacyReconciled()) {
            // Ранее событие payout:<owner>:<UTC day> резервировалось до списания
            // копилки. Если day ещё не записан, списываем именно замороженную
            // сумму, а не пересчитываем её из нынешнего конфига или копилки.
            String prefix = "payout:" + owner + ":";
            var legacy = new TreeMap<Long, Long>();
            for (var entry : reservations.entrySet()) {
                if (!entry.getKey().startsWith(prefix)) continue;
                String suffix = entry.getKey().substring(prefix.length());
                if (!suffix.matches("[0-9]{1,18}")) return false;
                long day;
                try { day = Long.parseLong(suffix); }
                catch (NumberFormatException error) { return false; }
                if (entry.getValue() == null || entry.getValue() <= 0) return false;
                if (day > state.legacyDay()) legacy.put(day, entry.getValue());
            }
            for (var entry : legacy.entrySet()) {
                if (!store.reconcileLegacyPayout(owner, entry.getValue(), entry.getKey())) return false;
            }
            if (!store.finishLegacyReconciliation(owner)) return false;
            state = store.payoutState(owner);
        }
        if (state.pending() == 0) {
            if (state.money() <= 0) return true;
            if (!store.preparePayout(owner, Math.min(state.money(), MAX_OBLIGATION))) return false;
            state = store.payoutState(owner);
        }
        String event = key(owner, state.sequence());
        Long frozen = reservations.get(event);
        if (frozen != null && frozen.longValue() != state.pending()) return false;
        if (!ledger.accept(event, state.pending())) return false;
        // accept confirms a durable reservation, not a bank credit. Never
        // consume the source amount unless the fresh journal snapshot proves
        // both that reservation's exact amount and all preceding sequences.
        Map<String, Long> confirmed = ledger.reservations(owner);
        if (!matchesHistory(owner, state, confirmed)
                || !Long.valueOf(state.pending()).equals(confirmed.get(event))) return false;
        return store.finishPayout(owner, state.sequence(), state.pending());
    }

    private static boolean matchesHistory(UUID owner, GeneratorStore.PayoutState state, Map<String, Long> receipts) {
        if (receipts == null) return false;
        String prefix = "payout-v2:" + owner + ":";
        long completed = 0;
        for (var entry : receipts.entrySet()) {
            String key = entry.getKey();
            if (key == null) return false;
            if (!key.startsWith(prefix)) continue;
            String suffix = key.substring(prefix.length());
            long sequence;
            try { sequence = Long.parseLong(suffix); }
            catch (NumberFormatException error) { return false; }
            Long amount = entry.getValue();
            if (!state.legacyReconciled() || sequence < 0 || !Long.toString(sequence).equals(suffix)
                    || sequence > state.sequence() || amount == null || amount <= 0 || amount > MAX_OBLIGATION)
                return false;
            if (sequence == state.sequence()) {
                if (state.pending() == 0 || amount.longValue() != state.pending()) return false;
            } else completed++;
        }
        // Keys are unique, canonical, and bounded to [0, sequence): count
        // equality therefore proves every completed reservation is present.
        return completed == state.sequence();
    }
}
