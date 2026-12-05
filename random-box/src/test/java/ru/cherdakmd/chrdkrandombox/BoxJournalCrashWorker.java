package ru.cherdakmd.chrdkrandombox;

import java.sql.DriverManager;

/** Disposable test DB only: halt between BEGIN and COMMIT to exercise SQLite recovery. */
public final class BoxJournalCrashWorker {
    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("expected db, owner, request");
        Class.forName("org.sqlite.JDBC");
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + args[0]); var s = db.createStatement()) {
            s.execute("PRAGMA synchronous=FULL");
            s.execute("BEGIN IMMEDIATE");
            try (var grant=db.prepareStatement("INSERT INTO grants VALUES('test','uncommitted',?,1)")) {
                grant.setString(1,args[1]); grant.executeUpdate();
            }
            try (var open=db.prepareStatement("INSERT INTO openings VALUES(?,?,1,5500,'prize','payload','PENDING')")) {
                open.setString(1,args[2]); open.setString(2,args[1]); open.executeUpdate();
            }
            Runtime.getRuntime().halt(77);
        }
    }
}
