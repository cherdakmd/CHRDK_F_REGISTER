package ru.cherdakmd.chrdkrandombox;

import java.util.Objects;
import java.util.UUID;

/** Experimental, unconnected coin-delivery protocol. NOT a Bukkit or Core adapter. */
public final class BoxCoinDelivery {
    public static final String SOURCE = "random-box-coins";
    public static final String EPOCH = "coins-v1";
    public enum Result { DELIVERED, WAIT, REVIEW, CONFLICT, NOT_COIN, MISSING }

    public interface Bank {
        /**
         * True ONLY when a coin-denominated bank, correct registered lineage and all
         * source receipts have been reconciled against the journal under exclusive
         * delivery ownership. An unavailable or unknown state MUST return false.
         * This draft cannot enforce those external preconditions by itself.
         */
        boolean verifiedCoinContext(String source, UUID lineage, String epoch) throws Exception;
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
    }
    /**
     * coin-v1:&lt;positive decimal hundredths&gt; is a frozen payload, not a command.
     * Returns REVIEW for uncertain execution; never automatically repeats it.
     */
    public Result deliver(UUID request) throws Exception {
        Objects.requireNonNull(request);
        BoxJournal.Opening opening=journal.opening(request);
        if (opening==null) return Result.MISSING;
        String payload=opening.reward().payload();
        if (!payload.startsWith(EPOCH + ":")) return Result.NOT_COIN;
        String numeric=payload.substring(EPOCH.length()+1);
        if (!numeric.matches("[1-9][0-9]{0,11}")) return Result.CONFLICT;
        long amount=Long.parseLong(numeric);
        // Current bank cap from source; a future upgraded coin bank must explicitly revise this limit.
        if (amount>100_000_000_000L) return Result.CONFLICT;
        if (opening.state()==BoxJournal.State.REVIEW || opening.state()==BoxJournal.State.EXECUTING) return Result.REVIEW;
        if (!bank.verifiedCoinContext(SOURCE,lineage,EPOCH)) return Result.WAIT;
        String key=request.toString(); // UUID is lowercase and accepted by the Core receipt-key contract.
        long before=bank.credited(SOURCE,lineage,key,opening.owner());
        if (before<0) return Result.WAIT;
        if (opening.state()==BoxJournal.State.DELIVERED) return before==amount ? Result.DELIVERED : Result.CONFLICT;
        if (before!=0 && before!=amount) return Result.CONFLICT;
        if (!journal.transition(request,BoxJournal.State.PENDING,BoxJournal.State.EXECUTING)) return Result.WAIT;
        try {
            if (before==0) bank.credit(SOURCE,lineage,key,opening.owner(),amount);
            // Never trust a boolean ACK as proof, including a false return after commit.
            long after=bank.credited(SOURCE,lineage,key,opening.owner());
            if (after==amount && journal.transition(request,BoxJournal.State.EXECUTING,BoxJournal.State.DELIVERED)) return Result.DELIVERED;
        } catch (Exception ignored) {
            // A throwing call can have committed; quarantine, do not credit again.
        }
        journal.transition(request,BoxJournal.State.EXECUTING,BoxJournal.State.REVIEW);
        return Result.REVIEW;
    }
}
