package ru.cherdakmd.coinmigration;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import static ru.cherdakmd.coinmigration.FishingSaleConversion.*;

public final class FishingSaleConversionTest {
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private static void denied(Runnable action) {
        try { action.run(); } catch (IllegalArgumentException | ArithmeticException | NullPointerException expected) { return; }
        throw new AssertionError("expected refusal");
    }
    private static Legacy input(UUID lineage, Map<UUID, Sale> sales, Map<UUID, Map<UUID, Long>> receipts) {
        return new Legacy("fishing-sale", lineage, lineage, true, sales, receipts);
    }
    public static void main(String[] args) {
        UUID line = UUID.randomUUID(), a = UUID.randomUUID(), b = UUID.randomUUID();
        UUID paid = UUID.randomUUID(), ackLost = UUID.randomUUID(), pending = UUID.randomUUID();
        var sales = new HashMap<UUID, Sale>();
        sales.put(paid, new Sale(a, 123, Phase.PAID));
        sales.put(ackLost, new Sale(a, 230, Phase.REMOVED));
        sales.put(pending, new Sale(b, 10_000, Phase.REMOVED));
        var receipts = new HashMap<UUID, Map<UUID, Long>>(); var aReceipts = new HashMap<UUID, Long>();
        aReceipts.put(paid, 123L); aReceipts.put(ackLost, 230L); receipts.put(a, aReceipts);
        var old = input(line, sales, receipts); sales.clear(); receipts.clear(); aReceipts.clear();
        var result = preview(old);
        check(result.source().equals("fishing-sale") && result.epoch().equals("coins-v1") && result.lineage().equals(line), "identity");
        check(result.sales().get(paid).amountMinor() == 12_300 && result.receipts().get(a).get(paid) == 12_300, "paid preserved");
        check(result.sales().get(ackLost).phase() == Phase.REMOVED && result.receipts().get(a).get(ackLost) == 23_000, "lost acknowledgement preserved");
        check(result.unconfirmedMinor() == 1_000_000 && !result.receipts().containsKey(b), "unconfirmed and limit boundary");
        check(preview(new Legacy("fishing-horizons-sale", line, line, true, Map.of(), Map.of())).sales().isEmpty(), "horizons source");
        denied(() -> preview(new Legacy("other", line, line, true, Map.of(), Map.of())));
        denied(() -> preview(new Legacy("fishing-sale", line, UUID.randomUUID(), true, Map.of(), Map.of())));
        denied(() -> preview(new Legacy("fishing-sale", line, line, false, Map.of(), Map.of())));
        denied(() -> preview(input(line, Map.of(paid, new Sale(a, 1, Phase.PREPARED)), Map.of())));
        denied(() -> preview(input(line, Map.of(paid, new Sale(a, 10_001, Phase.PAID)), Map.of(a, Map.of(paid, 10_001L)))));
        denied(() -> preview(input(line, Map.of(paid, new Sale(a, 3, Phase.PAID)), Map.of())));
        denied(() -> preview(input(line, Map.of(paid, new Sale(a, 3, Phase.PAID)), Map.of(a, Map.of(paid, 2L)))));
        denied(() -> preview(input(line, Map.of(paid, new Sale(a, 3, Phase.REMOVED)), Map.of(b, Map.of(paid, 3L)))));
        denied(() -> preview(input(line, Map.of(), Map.of(a, Map.of(paid, 3L)))));
        denied(() -> preview(input(line, Map.of(), Map.of(a, Map.of()))));
        denied(() -> preview(input(line, Map.of(paid, new Sale(a, 1, Phase.REMOVED), pending, new Sale(a, 2, Phase.REMOVED)), Map.of())));
        try { result.receipts().get(a).clear(); throw new AssertionError("mutable output"); } catch (UnsupportedOperationException expected) { }
        Random random = new Random(7645);
        for (int i = 0; i < 5000; i++) {
            long amount = random.nextLong(1, 10_001); boolean bankHasReceipt = random.nextBoolean();
            var p = preview(input(line, Map.of(pending, new Sale(b, amount, Phase.REMOVED)),
                    bankHasReceipt ? Map.of(b, Map.of(pending, amount)) : Map.of()));
            check(p.unconfirmedMinor() == (bankHasReceipt ? 0 : amount * 100), "unconfirmed invariant");
            check(p.sales().get(pending).amountMinor() == amount * 100, "exact conversion");
        }
        System.out.println("Fishing sale preview: identity, receipts, phases, limits and 5000 cases OK");
    }
}
