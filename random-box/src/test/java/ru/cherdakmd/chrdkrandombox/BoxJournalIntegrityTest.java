package ru.cherdakmd.chrdkrandombox;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

/** Corrupt only disposable synthetic databases; no production files are read. */
public final class BoxJournalIntegrityTest {
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    private static void sql(Path path, String... statements) throws Exception {
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath()); var s = db.createStatement()) {
            for (String statement : statements) s.execute(statement);
        }
    }
    private static void refused(Path path, UUID lineage, String label) throws Exception {
        try (var ignored = new BoxJournal(path, lineage, false)) { throw new AssertionError("accepted " + label); }
        catch (SQLException expected) { }
    }
    private static void fixture(Path path, UUID lineage, UUID owner, UUID first, UUID second) throws Exception {
        try (var journal = new BoxJournal(path, lineage, true)) {
            journal.grant("site", "synthetic-1", owner, 3);
            journal.open(first, owner, BoxOdds.DEFAULT_CURVE, n -> new BoxJournal.Reward("coin", "coins-v1:100"));
            check(journal.transition(first, BoxJournal.State.PENDING, BoxJournal.State.EXECUTING), "begin");
            check(journal.transition(first, BoxJournal.State.EXECUTING, BoxJournal.State.DELIVERED), "end");
            journal.open(second, owner, BoxOdds.DEFAULT_CURVE, n -> new BoxJournal.Reward("item", "item=book"));
        }
        try (var journal = new BoxJournal(path, lineage, false)) {
            check(journal.balance(owner).keys() == 1 && journal.opening(second).state() == BoxJournal.State.PENDING, "valid history survives restart");
        }
    }
    public static void main(String[] args) throws Exception {
        Class.forName("org.sqlite.JDBC"); Path dir = Files.createTempDirectory("box-integrity-");
        UUID lineage = UUID.randomUUID(), owner = UUID.randomUUID(), first = UUID.randomUUID(), second = UUID.randomUUID();
        String[][] cases = {
            {"sequence gap", "DELETE FROM openings WHERE request='" + first + "'"},
            {"insufficient grants", "DELETE FROM grants"},
            {"bad grant source", "UPDATE grants SET source='bad source'"},
            {"bad owner UUID", "UPDATE grants SET owner='1-1-1-1-1'"},
            {"bad request UUID", "UPDATE openings SET request='1-1-1-1-1' WHERE request='" + first + "'"},
            {"bad reward", "UPDATE openings SET reward_id='INVALID' WHERE request='" + first + "'"},
            {"later opening after unresolved", "UPDATE openings SET state='DELIVERED' WHERE request='" + second + "'", "UPDATE openings SET state='REVIEW' WHERE request='" + first + "'"},
            {"weakened index", "DROP INDEX one_unresolved_opening", "CREATE INDEX one_unresolved_opening ON openings(owner) WHERE state <> 'DELIVERED'"},
            {"bad chance", "PRAGMA ignore_check_constraints=ON", "UPDATE openings SET chance=10001 WHERE request='" + first + "'"},
        };
        try {
            for (int i = 0; i < cases.length; i++) {
                Path path = dir.resolve("case-" + i + ".db"); fixture(path, lineage, owner, first, second);
                String[] commands = java.util.Arrays.copyOfRange(cases[i], 1, cases[i].length);
                sql(path, commands); refused(path, lineage, cases[i][0]);
                try (var db = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath()); var s = db.createStatement();
                     var r = s.executeQuery("SELECT COUNT(*) FROM openings")) {
                    check(r.next() && r.getInt(1) >= 1, "refusal must not erase history");
                }
            }
            System.out.println("Box journal: intact restart and nine inconsistent histories fail closed OK");
        } finally {
            try (var files = Files.list(dir)) { for (var file : files.toList()) Files.deleteIfExists(file); }
            Files.deleteIfExists(dir);
        }
    }
}
