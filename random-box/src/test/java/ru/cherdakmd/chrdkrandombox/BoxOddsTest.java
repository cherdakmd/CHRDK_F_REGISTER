package ru.cherdakmd.chrdkrandombox;

import java.util.List;
import static ru.cherdakmd.chrdkrandombox.BoxOdds.*;

/** Dependency-free executable checks for the experimental pure model. */
public final class BoxOddsTest {
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private static void invalid(Runnable operation) {
        try { operation.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("expected IllegalArgumentException");
    }
    public static void main(String[] args) {
        var curve = new CurseCurve(2000, 500, 50);
        check(curve.chance(0) == 2000 && curve.chance(1) == 1950, "initial slope");
        check(curve.chance(29) == 550 && curve.chance(30) == 500, "floor boundary");
        check(curve.chance(Long.MAX_VALUE) == 500, "huge history");
        check(new CurseCurve(2000, 500, 0).chance(Long.MAX_VALUE) == 2000, "constant curve");
        int previous = 10001;
        for (int i = 0; i < 10_000; i++) {
            int next = curve.chance(i); check(next <= previous && next >= 500, "monotonic floor"); previous = next;
        }
        invalid(() -> curve.chance(-1));
        invalid(() -> new CurseCurve(2000, 2001, 1));
        invalid(() -> new CurseCurve(10001, 0, 1));
        invalid(() -> new CurseCurve(2000, 0, -1));
        var prize1 = new Entry("diamonds", Category.PRIZE, 2);
        var prize2 = new Entry("artifact", Category.PRIZE, 3);
        var curse = new Entry("slowness", Category.CURSE, 1);
        var box = new BoxOdds(curve, List.of(prize1, prize2, curse));
        int curseResults = 0;
        for (int i = 0; i < BASIS_POINTS; i++)
            if (box.select(0, i, 0).entry().category() == Category.CURSE) curseResults++;
        check(curseResults == 2000, "exact category threshold");
        check(box.select(0, 2000, 1).entry().id().equals("diamonds"), "first weight end");
        check(box.select(0, 2000, 2).entry().id().equals("artifact"), "second weight start");
        check(box.select(0, 2000, 4).categoryWeight() == 5, "conditional weight");
        invalid(() -> box.select(0, 10000, 0));
        invalid(() -> box.select(0, 2000, 5));
        invalid(() -> box.select(0, 0, -1));
        invalid(() -> new BoxOdds(curve, List.of(prize1, prize1, curse)));
        invalid(() -> new BoxOdds(curve, List.of(prize1)));
        invalid(() -> new BoxOdds(curve, List.of(curse)));
        invalid(() -> new Entry("../unsafe", Category.PRIZE, 1));
        invalid(() -> new Entry("zero", Category.PRIZE, 0));
        var noCurse = new BoxOdds(new CurseCurve(0, 0, 0), List.of(prize1));
        check(noCurse.select(0, 0, 0).entry() == prize1, "zero chance needs no curse entries");
        System.out.println("Random box odds model: boundaries, monotonicity, weights and invalid input OK");
    }
}
