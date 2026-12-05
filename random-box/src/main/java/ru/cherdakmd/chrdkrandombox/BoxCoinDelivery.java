package ru.cherdakmd.chrdkrandombox;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Experimental, unconnected coin-delivery protocol. NOT a Bukkit or Core adapter. */
public final class BoxCoinDelivery {
    public static final String SOURCE = "random-box-coins";
    public static final String EPOCH = "coins-v1";
    public enum Result { DELIVERED, WAIT, REVIEW, CONFLICT, NOT_COIN, MISSING }

    public interface Bank {
        /**
         * True ONLY with a coin-denominated bank, correct registered lineage, and
         * exclusive ownership of this entire source AND journal against changes or
         * restore across snapshot and delivery. Unavailable/unknown MUST return false.
         * This draft cannot enforce these preconditions.
         */
        boolean verifiedCoinContext(String source, UUID lineage, String epoch) throws Exception;
        /** Complete immutable source snapshot: owner -> canonical transaction UUID -> cumulative minor credit.
         * Null means unavailable, never an empty snapshot. Must include every retained receipt. */
        Map<UUID, Map<String, Long>> receipts(String source, UUID lineage) throws Exception;
        /** -1 means unavailable or owner/source conflict; 0 is an authoritative absent receipt. */
        long credited(String source, UUID lineage, String key, UUID owner) throws Exception;
        /** Cumulative and idempotent credit. A false return or exception may still have committed. */
        boolean credit(String source, UUID lineage, String key, UUID owner, long amountMinor) throws Exception;
    }
    private final BoxJournal journal;
    private final UUID lineage;
    private final Bank bank;
    public BoxCoinDelivery(BoxJournal journal, UUID lineage, Bank bank) {
        this.journal=Objects.requireNonNull(journal); this.lineage=Objects.requireNonNull(lineage); this.bank=Objects.requireNonNull(bank);
        if (!lineage.equals(journal.lineage())) throw new IllegalArgumentException("journal lineage mismatch");
    }
    /** Positive hundredths, or -1 for a malformed/out-of-limit coin payload. */
    static long amount(String payload) {
        if (payload == null || !payload.startsWith(EPOCH + ":")) return -1;
        String numeric = payload.substring(EPOCH.length() + 1);
        if (!numeric.matches("[1-9][0-9]{0,11}")) return -1;
        long value = Long.parseLong(numeric);
        // Current bank cap from source; a future upgraded coin bank must explicitly revise it.
        return value <= 100_000_000_000L ? value : -1;
    }
    /**
     * coins-v1:&lt;positive decimal hundredths&gt; is a frozen payload, not a command.
     * An uncertain execution is never automatically retried. Synchronization covers
     * this instance only; source exclusivity across instances/processes is external.
     */
    public synchronized Result deliver(UUID request) throws Exception {
        Objects.requireNonNull(request);
        BoxJournal.Opening opening=journal.opening(request);
        if (opening==null) return Result.MISSING;
        String payload=opening.reward().payload();
        if (!payload.startsWith(EPOCH + ":")) return Result.NOT_COIN;
        long amount=amount(payload);
        if (amount<1) return Result.CONFLICT;
        if (opening.state()==BoxJournal.State.REVIEW || opening.state()==BoxJournal.State.EXECUTING) return Result.REVIEW;
        if (!bank.verifiedCoinContext(SOURCE,lineage,EPOCH)) return Result.WAIT;
        var snapshot = bank.receipts(SOURCE,lineage);
        if (snapshot == null) return Result.WAIT;
        if (!journal.coinHistoryMatches(snapshot)) return Result.CONFLICT;
        String key=request.toString(); // UUID is lowercase and accepted by the Core receipt-key contract.
        long before=bank.credited(SOURCE,lineage,key,opening.owner());
        if (before<0) return Result.WAIT;
        if (opening.state()==BoxJournal.State.DELIVERED) return before==amount ? Result.DELIVERED : Result.CONFLICT;
        // A pending opening cannot have a receipt: EXECUTING must be saved first.
        if (before!=0) return Result.CONFLICT;
        if (!journal.transition(request,BoxJournal.State.PENDING,BoxJournal.State.EXECUTING)) return Result.WAIT;
        try {
            bank.credit(SOURCE,lineage,key,opening.owner(),amount);
            // Never trust a boolean ACK as proof, including a false return after commit.
            long after=bank.credited(SOURCE,lineage,key,opening.owner());
            var afterSnapshot=bank.receipts(SOURCE,lineage);
            if (after==amount && afterSnapshot!=null && journal.coinHistoryMatches(afterSnapshot)
                    && Long.valueOf(amount).equals(afterSnapshot.getOrDefault(opening.owner(),Map.of()).get(key))
                    && journal.transition(request,BoxJournal.State.EXECUTING,BoxJournal.State.DELIVERED)) return Result.DELIVERED;
        } catch (Exception ignored) {
            // A throwing call can have committed; quarantine, do not credit again.
        }
        journal.transition(request,BoxJournal.State.EXECUTING,BoxJournal.State.REVIEW);
        return Result.REVIEW;
    }
}
