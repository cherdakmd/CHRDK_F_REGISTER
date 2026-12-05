package ru.cherdakmd.chrdkrandombox;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Pure draft odds model. This class does not store keys or deliver rewards. */
public final class BoxOdds {
    public static final int BASIS_POINTS = 10_000;
    /** Proposed step and floor; the first-opening chance is 55%. */
    public static final CurseCurve DEFAULT_CURVE = new CurseCurve(5_500, 500, 50);
    public enum Category { PRIZE, CURSE }

    /** opened is the number of previously accepted openings, not a per-day streak. */
    public record CurseCurve(int initial, int floor, int decreasePerOpening) {
        public CurseCurve {
            if (initial < 0 || initial > BASIS_POINTS || floor < 0 || floor > initial || decreasePerOpening < 0)
                throw new IllegalArgumentException("invalid curse curve");
        }
        public int chance(long opened) {
            if (opened < 0) throw new IllegalArgumentException("negative openings");
            if (decreasePerOpening == 0) return initial;
            long distance = (long) initial - floor;
            // Avoid multiplication overflow for very large historical counters.
            if (opened >= (distance + decreasePerOpening - 1) / decreasePerOpening) return floor;
            return (int) (initial - opened * decreasePerOpening);
        }
    }

    /** Weights are conditional on the drawn category, not absolute percentages. */
    public record Entry(String id, Category category, int weight) {
        public Entry {
            if (id == null || !id.matches("[a-z0-9][a-z0-9_-]{0,63}") || category == null || weight <= 0)
                throw new IllegalArgumentException("invalid reward entry");
        }
    }
    public record Outcome(Entry entry, int curseChance, long categoryWeight) { }

    private final CurseCurve curve;
    private final List<Entry> entries;
    private final long prizeWeight;
    private final long curseWeight;

    public BoxOdds(CurseCurve curve, List<Entry> entries) {
        this.curve = Objects.requireNonNull(curve);
        this.entries = List.copyOf(entries);
        Set<String> ids = new HashSet<>();
        long prizes = 0, curses = 0;
        for (Entry entry : this.entries) {
            if (!ids.add(entry.id())) throw new IllegalArgumentException("duplicate reward id");
            if (entry.category() == Category.PRIZE) prizes = Math.addExact(prizes, entry.weight());
            else curses = Math.addExact(curses, entry.weight());
        }
        if (prizes == 0 || (curve.initial() > 0 && curses == 0))
            throw new IllegalArgumentException("missing reward category");
        this.prizeWeight = prizes;
        this.curseWeight = curses;
    }

    public int curseChance(long opened) { return curve.chance(opened); }
    public long weight(Category category) { return Objects.requireNonNull(category) == Category.PRIZE ? prizeWeight : curseWeight; }

    /** Independent uniformly drawn integers, in [0,10000) and [0,category weight). */
    public Outcome select(long opened, int categoryTicket, long entryTicket) {
        int chance = curve.chance(opened);
        if (categoryTicket < 0 || categoryTicket >= BASIS_POINTS) throw new IllegalArgumentException("category ticket");
        Category category = categoryTicket < chance ? Category.CURSE : Category.PRIZE;
        long total = weight(category);
        if (entryTicket < 0 || entryTicket >= total) throw new IllegalArgumentException("entry ticket");
        long remaining = entryTicket;
        for (Entry entry : entries) {
            if (entry.category() != category) continue;
            if (remaining < entry.weight()) return new Outcome(entry, chance, total);
            remaining -= entry.weight();
        }
        throw new IllegalStateException("invalid weights");
    }
}
