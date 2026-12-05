package ru.cherdakmd.chrdkrandombox;

import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Unconnected draft adapter: draw inside the journal transaction and freeze its payload. */
public final class BoxEngine {
    public interface Tickets {
        int nextCategory();
        long nextEntry(long bound);
    }
    /** Production callers must use a server-side secure source, not client supplied numbers. */
    public static Tickets secureTickets() {
        SecureRandom random = new SecureRandom();
        return new Tickets() {
            public int nextCategory() { return random.nextInt(BoxOdds.BASIS_POINTS); }
            public long nextEntry(long bound) { return random.nextLong(bound); }
        };
    }
    private final BoxJournal journal;
    private final BoxOdds.CurseCurve curve;
    private final BoxOdds odds;
    private final Map<String, String> payloads;
    private final Tickets tickets;

    public BoxEngine(BoxJournal journal, BoxOdds.CurseCurve curve, List<BoxOdds.Entry> entries,
                     Map<String, String> payloads, Tickets tickets) {
        this.journal = Objects.requireNonNull(journal);
        this.curve = Objects.requireNonNull(curve);
        this.odds = new BoxOdds(curve, entries);
        this.payloads = Map.copyOf(payloads);
        this.tickets = Objects.requireNonNull(tickets);
        if (entries.size() != this.payloads.size()) throw new IllegalArgumentException("catalogue payload mismatch");
        for (var entry : entries) new BoxJournal.Reward(entry.id(), this.payloads.get(entry.id()));
    }
    /** Authentication, key grant authorization, config eligibility and delivery remain external and unimplemented. */
    public BoxJournal.Opening open(UUID request, UUID owner) throws Exception {
        return journal.open(request, owner, curve, previous -> {
            int categoryTicket = tickets.nextCategory();
            if (categoryTicket < 0 || categoryTicket >= BoxOdds.BASIS_POINTS) throw new IllegalArgumentException("category ticket");
            var category = categoryTicket < curve.chance(previous) ? BoxOdds.Category.CURSE : BoxOdds.Category.PRIZE;
            long weight = odds.weight(category);
            long entryTicket = tickets.nextEntry(weight);
            var result = odds.select(previous, categoryTicket, entryTicket);
            return new BoxJournal.Reward(result.entry().id(), payloads.get(result.entry().id()));
        });
    }
}
