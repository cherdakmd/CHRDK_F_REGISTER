package ru.cherdakmd.chrdkgenerator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.api.MilestoneStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class GeneratorPayoutCoordinatorTest {
    @TempDir Path dir;
    private final UUID owner = UUID.randomUUID();

    private GeneratorStore fresh() throws Exception {
        var store = new GeneratorStore(dir, Logger.getAnonymousLogger());
        store.load();
        store.markRegistered();
        store.install(owner, UUID.randomUUID(), "world", 0, 64, 0, 1, 1);
        store.flush();
        return store;
    }

    private GeneratorStore reload() {
        var store = new GeneratorStore(dir, Logger.getAnonymousLogger());
        store.load();
        assertTrue(store.healthy());
        return store;
    }

    private GeneratorPayoutCoordinator.Ledger ledger(MilestoneStore journal) {
        return new GeneratorPayoutCoordinator.Ledger() {
            public Map<String, Long> reservations(UUID id) {
                var result = new java.util.LinkedHashMap<String, Long>();
                for (String key : journal.claimed(id)) result.put(key, journal.amount(id, key));
                return result;
            }
            public boolean accept(String key, long amount) {
                try { return journal.reserve(owner, key, amount); }
                catch (java.io.IOException error) { throw new IllegalStateException(error); }
            }
        };
    }

    private MilestoneStore journal() throws Exception {
        var journal = new MilestoneStore(dir.resolve("awards"), "generator-payouts");
        journal.initialize(Map.of());
        return journal;
    }

    @Test void drainsLargeBalanceInIdempotentTechnicalBatches() throws Exception {
        var store = fresh();
        var journal = journal();
        store.addMoney(owner, 2_000_005);
        for (int i = 0; i < 3; i++) assertTrue(GeneratorPayoutCoordinator.run(store, owner, ledger(journal)));
        assertEquals(0, reload().payoutState(owner).money());
        assertEquals(2_000_005, journal.totals().get(owner));
        assertEquals(3, reload().payoutState(owner).sequence());
        assertTrue(GeneratorPayoutCoordinator.run(reload(), owner, ledger(journal)));
        assertEquals(2_000_005, journal.totals().get(owner));
    }

    @Test void restartAfterReservationUsesFrozenPendingAmount() throws Exception {
        var store = fresh();
        var journal = journal();
        store.addMoney(owner, 123);
        assertTrue(store.finishLegacyReconciliation(owner));
        assertTrue(store.preparePayout(owner, 123));
        assertTrue(journal.reserve(owner, GeneratorPayoutCoordinator.key(owner, 0), 123));
        store = reload();
        store.addMoney(owner, 77);
        assertTrue(GeneratorPayoutCoordinator.run(store, owner, ledger(journal)));
        assertEquals(77, reload().payoutState(owner).money());
        assertEquals(123, journal.totals().get(owner));
        assertTrue(GeneratorPayoutCoordinator.run(reload(), owner, ledger(journal)));
        assertEquals(200, journal.totals().get(owner));
        assertEquals(0, reload().payoutState(owner).money());
    }

    @Test void legacyAwardUsesJournalAmountNotCurrentBalance() throws Exception {
        var store = fresh();
        var journal = journal();
        store.addMoney(owner, 300);
        journal.reserve(owner, GeneratorPayouts.eventKey(owner, 20_000), 100);
        assertTrue(GeneratorPayoutCoordinator.run(store, owner, ledger(journal)));
        assertEquals(300, journal.totals().get(owner));
        assertEquals(200, journal.amount(owner, GeneratorPayoutCoordinator.key(owner, 0)));
        assertEquals(0, reload().payoutState(owner).money());
        assertEquals(20_000, reload().payoutState(owner).legacyDay());
    }

    @Test void uncertainLegacyStateStopsInsteadOfMinting() throws Exception {
        var store = fresh();
        var journal = journal();
        store.addMoney(owner, 20);
        journal.reserve(owner, GeneratorPayouts.eventKey(owner, 20_000), 100);
        assertFalse(GeneratorPayoutCoordinator.run(store, owner, ledger(journal)));
        assertEquals(20, reload().payoutState(owner).money());
        assertEquals(100, journal.totals().get(owner));
        assertFalse(reload().payoutState(owner).legacyReconciled());
    }

    @Test void wrongExistingV2AmountStopsWithoutDeducting() throws Exception {
        var store = fresh();
        var journal = journal();
        store.addMoney(owner, 100);
        assertTrue(store.finishLegacyReconciliation(owner));
        assertTrue(store.preparePayout(owner, 100));
        journal.reserve(owner, GeneratorPayoutCoordinator.key(owner, 0), 50);
        assertFalse(GeneratorPayoutCoordinator.run(reload(), owner, ledger(journal)));
        assertEquals(100, reload().payoutState(owner).money());
        assertEquals(100, reload().payoutState(owner).pending());
        assertEquals(50, journal.totals().get(owner));
    }

    @Test void olderOrLostGeneratorStateNeverReusesPaidSequence() throws Exception {
        var store = fresh();
        var journal = journal();
        store.addMoney(owner, 50);
        assertTrue(store.finishLegacyReconciliation(owner));
        journal.reserve(owner, GeneratorPayoutCoordinator.key(owner, 0), 50);
        // There is no matching pending intent in the restored generator snapshot.
        assertFalse(GeneratorPayoutCoordinator.run(store, owner, ledger(journal)));
        assertEquals(50, journal.totals().get(owner));
        assertEquals(50, reload().payoutState(owner).money());
        assertEquals(0, reload().payoutState(owner).pending());
    }

    @Test void lostGeneratorMigrationMarkerWithV2JournalFailsClosed() throws Exception {
        var store = fresh();
        var journal = journal();
        store.addMoney(owner, 50);
        journal.reserve(owner, GeneratorPayoutCoordinator.key(owner, 0), 50);
        assertFalse(GeneratorPayoutCoordinator.run(store, owner, ledger(journal)));
        assertFalse(reload().payoutState(owner).legacyReconciled());
        assertEquals(50, reload().payoutState(owner).money());
    }

    @Test void missingCompletedHistoryStopsBeforePreparingOrAcceptingAndCanRecover() throws Exception {
        var store = fresh(); var journal = journal(); var actual = ledger(journal);
        store.addMoney(owner, 10); assertTrue(GeneratorPayoutCoordinator.run(store, owner, actual));
        store.addMoney(owner, 20); assertTrue(GeneratorPayoutCoordinator.run(store, owner, actual));
        store.addMoney(owner, 30); store.flush();
        var before = Files.readString(dir.resolve("generator.json"));
        var accepts = new java.util.concurrent.atomic.AtomicInteger();
        var truncated = new GeneratorPayoutCoordinator.Ledger() {
            public Map<String, Long> reservations(UUID id) {
                var rows = new java.util.HashMap<>(actual.reservations(id));
                rows.remove(GeneratorPayoutCoordinator.key(owner, 0)); return rows;
            }
            public boolean accept(String key, long amount) { accepts.incrementAndGet(); return true; }
        };
        assertFalse(GeneratorPayoutCoordinator.run(reload(), owner, truncated));
        assertEquals(0, accepts.get()); assertEquals(before, Files.readString(dir.resolve("generator.json")));
        assertEquals(30, journal.totals().get(owner));
        assertTrue(GeneratorPayoutCoordinator.run(reload(), owner, actual));
        assertEquals(60, journal.totals().get(owner)); assertEquals(0, reload().payoutState(owner).money());
    }

    @Test void rolledBackJournalFileDoesNotConsumeCurrentGeneratorFunds() throws Exception {
        var store=fresh(); var journal=journal(); var actual=ledger(journal);
        store.addMoney(owner, 10); assertTrue(GeneratorPayoutCoordinator.run(store, owner, actual));
        Path file=dir.resolve("awards/milestone-awards.json"); String old=Files.readString(file);
        store.addMoney(owner, 20); assertTrue(GeneratorPayoutCoordinator.run(store, owner, actual));
        String full=Files.readString(file); store.addMoney(owner, 30); store.flush();
        String source=Files.readString(dir.resolve("generator.json"));
        Files.writeString(file, old);
        var restored=new MilestoneStore(dir.resolve("awards"), "generator-payouts");
        assertFalse(GeneratorPayoutCoordinator.run(reload(), owner, ledger(restored)));
        assertEquals(source, Files.readString(dir.resolve("generator.json"))); assertEquals(old, Files.readString(file));
        Files.writeString(file, full);
        var recovered=new MilestoneStore(dir.resolve("awards"), "generator-payouts");
        assertTrue(GeneratorPayoutCoordinator.run(reload(), owner, ledger(recovered)));
        assertEquals(60, recovered.totals().get(owner)); assertEquals(0, reload().payoutState(owner).money());
    }

    @Test void noncanonicalOrInvalidPayoutHistoryNeverPrepares() throws Exception {
        var store = fresh(); var journal = journal(); var actual = ledger(journal);
        store.addMoney(owner, 10); assertTrue(GeneratorPayoutCoordinator.run(store, owner, actual));
        store.addMoney(owner, 5); store.flush(); String before=Files.readString(dir.resolve("generator.json"));
        String prefix="payout-v2:"+owner+":";
        for (var bad : java.util.List.of(Map.of(prefix+"00",10L), Map.of(prefix+"-1",10L),
                Map.of(prefix+"+0",10L), Map.of(prefix+"1",10L), Map.of(prefix+"0",0L),
                Map.of(prefix+"0",1_000_001L), Map.of(prefix+"9223372036854775808",10L))) {
            var accepts = new java.util.concurrent.atomic.AtomicInteger();
            var broken = new GeneratorPayoutCoordinator.Ledger() {
                public Map<String, Long> reservations(UUID id) { return bad; }
                public boolean accept(String key, long amount) { accepts.incrementAndGet(); return true; }
            };
            assertFalse(GeneratorPayoutCoordinator.run(reload(), owner, broken), bad.toString());
            assertEquals(0, accepts.get()); assertEquals(before, Files.readString(dir.resolve("generator.json")));
        }
        var missing = new GeneratorPayoutCoordinator.Ledger() {
            public Map<String, Long> reservations(UUID id) { return null; }
            public boolean accept(String key, long amount) { fail("must not accept"); return false; }
        };
        assertFalse(GeneratorPayoutCoordinator.run(reload(), owner, missing));
        assertEquals(before, Files.readString(dir.resolve("generator.json")));
    }

    @Test void acceptedWithoutExactDurableReservationKeepsPendingUntilVerified() throws Exception {
        var store = fresh(); var journal = journal(); var actual = ledger(journal); store.addMoney(owner, 100);
        for (var mode : java.util.List.of("missing", "wrong", "unavailable")) {
            var fake = new GeneratorPayoutCoordinator.Ledger() {
                int reads;
                public Map<String, Long> reservations(UUID id) {
                    if (++reads == 1 || mode.equals("missing")) return Map.of();
                    if (mode.equals("unavailable")) return null;
                    return Map.of(GeneratorPayoutCoordinator.key(owner, 0), 99L);
                }
                public boolean accept(String key, long amount) { return true; }
            };
            assertFalse(GeneratorPayoutCoordinator.run(store, owner, fake), mode);
            var state=reload().payoutState(owner);
            assertEquals(100, state.money()); assertEquals(100, state.pending()); assertEquals(0, state.sequence());
            assertTrue(journal.totals().isEmpty());
        }
        assertTrue(GeneratorPayoutCoordinator.run(reload(), owner, actual));
        assertEquals(100, journal.totals().get(owner)); assertEquals(0, reload().payoutState(owner).money());
        assertTrue(GeneratorPayoutCoordinator.run(reload(), owner, actual)); assertEquals(100, journal.totals().get(owner));
    }

    @Test void lostHistoryDuringAcceptKeepsNewPayoutPending() throws Exception {
        var store = fresh(); var journal = journal(); var actual = ledger(journal);
        store.addMoney(owner, 10); assertTrue(GeneratorPayoutCoordinator.run(store, owner, actual));
        store.addMoney(owner, 20);
        var changed = new GeneratorPayoutCoordinator.Ledger() {
            int reads;
            public Map<String, Long> reservations(UUID id) {
                var rows = new java.util.HashMap<>(actual.reservations(id));
                if (++reads > 1) rows.remove(GeneratorPayoutCoordinator.key(owner, 0));
                return rows;
            }
            public boolean accept(String key, long amount) { return actual.accept(key, amount); }
        };
        assertFalse(GeneratorPayoutCoordinator.run(store, owner, changed));
        assertEquals(20, reload().payoutState(owner).money()); assertEquals(20, reload().payoutState(owner).pending());
        assertEquals(30, journal.totals().get(owner));
        assertTrue(GeneratorPayoutCoordinator.run(reload(), owner, actual));
        assertEquals(30, journal.totals().get(owner)); assertEquals(0, reload().payoutState(owner).money());
    }

    @Test void failedGeneratorCheckpointNeverReservesMoney() throws Exception {
        var store = fresh();
        var journal = journal();
        store.addMoney(owner, 50);
        Path tmp = dir.resolve("generator.json.tmp");
        Files.createDirectory(tmp);
        Files.writeString(tmp.resolve("block"), "x");
        assertFalse(GeneratorPayoutCoordinator.run(store, owner, ledger(journal)));
        assertTrue(journal.totals().isEmpty());
        assertEquals(0, reload().payoutState(owner).money());
        Files.delete(tmp.resolve("block"));
        Files.delete(tmp);
        assertTrue(GeneratorPayoutCoordinator.run(store, owner, ledger(journal)));
        assertEquals(50, journal.totals().get(owner));
        assertEquals(0, reload().payoutState(owner).money());
    }
}
