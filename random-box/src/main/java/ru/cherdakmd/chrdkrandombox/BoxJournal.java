package ru.cherdakmd.chrdkrandombox;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Experimental SQLite journal, not connected to a plugin, payment system or reward delivery. */
public final class BoxJournal implements AutoCloseable {
    private static final int APPLICATION_ID = 1128813138;
    private static final int MAX_GRANT = 10_000;
    private static final String UNRESOLVED_INDEX = "CREATE UNIQUE INDEX one_unresolved_opening ON openings(owner) WHERE state <> 'DELIVERED'";
    private final Connection db;
    private final UUID lineage;
    public enum State { PENDING, EXECUTING, REVIEW, DELIVERED }
    public record Reward(String id, String payload) {
        public Reward {
            if (id == null || !id.matches("[a-z0-9][a-z0-9_-]{0,63}") || payload == null || payload.isBlank() || payload.length() > 8192)
                throw new IllegalArgumentException("invalid frozen reward");
        }
    }
    public record Opening(UUID request, UUID owner, long sequence, int curseChance, Reward reward, State state) { }
    public record Balance(long keys, long openings) { }
    @FunctionalInterface public interface Selector { Reward choose(long previousOpenings) throws Exception; }
    @FunctionalInterface private interface Work<T> { T run() throws Exception; }

    /** Explicit creation only; missing journal is an error unless allowCreate is true. */
    public BoxJournal(Path path, UUID lineage, boolean allowCreate) throws SQLException {
        Objects.requireNonNull(path); this.lineage = Objects.requireNonNull(lineage);
        boolean fresh = false;
        try {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                if (!allowCreate) throw new SQLException("missing box journal; recovery required");
                Files.createFile(path); fresh = true;
            } else if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new SQLException("invalid journal file");
        } catch (IOException e) { throw new SQLException("journal creation failed", e); }
        db = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
        try (var s = db.createStatement()) {
            s.execute("PRAGMA busy_timeout=5000");
            s.execute("PRAGMA journal_mode=DELETE");
            s.execute("PRAGMA synchronous=FULL");
            if (fresh) {
                s.execute("BEGIN IMMEDIATE");
                try {
                    s.execute("CREATE TABLE meta (id INTEGER PRIMARY KEY CHECK(id=1), lineage TEXT NOT NULL) STRICT");
                    s.execute("CREATE TABLE grants (source TEXT NOT NULL, event_id TEXT NOT NULL, owner TEXT NOT NULL, amount INTEGER NOT NULL CHECK(amount BETWEEN 1 AND 10000), PRIMARY KEY(source,event_id)) STRICT");
                    s.execute("CREATE INDEX grants_by_owner ON grants(owner)");
                    s.execute("CREATE TABLE openings (request TEXT PRIMARY KEY NOT NULL, owner TEXT NOT NULL, sequence INTEGER NOT NULL CHECK(sequence>0), chance INTEGER NOT NULL CHECK(chance BETWEEN 0 AND 10000), reward_id TEXT NOT NULL, payload TEXT NOT NULL, state TEXT NOT NULL CHECK(state IN ('PENDING','EXECUTING','REVIEW','DELIVERED')), UNIQUE(owner,sequence)) STRICT");
                    s.execute(UNRESOLVED_INDEX);
                    try (var insert = db.prepareStatement("INSERT INTO meta VALUES(1,?)")) { insert.setString(1,lineage.toString()); insert.executeUpdate(); }
                    s.execute("PRAGMA application_id=" + APPLICATION_ID); s.execute("PRAGMA user_version=1"); s.execute("COMMIT");
                } catch (SQLException e) { try { s.execute("ROLLBACK"); } catch (SQLException rollback) { e.addSuppressed(rollback); } throw e; }
            } else {
                try (var rs = s.executeQuery("PRAGMA application_id")) { if (!rs.next() || rs.getInt(1) != APPLICATION_ID) throw new SQLException("wrong journal identity"); }
                try (var rs = s.executeQuery("PRAGMA user_version")) { if (!rs.next() || rs.getInt(1) != 1) throw new SQLException("unsupported journal schema"); }
                try (var rs = s.executeQuery("PRAGMA quick_check")) { if (!rs.next() || !"ok".equals(rs.getString(1)) || rs.next()) throw new SQLException("corrupt box journal"); }
                try (var rs = s.executeQuery("SELECT lineage FROM meta WHERE id=1")) {
                    if (!rs.next() || !lineage.toString().equals(rs.getString(1)) || rs.next()) throw new SQLException("journal lineage mismatch");
                }
                s.executeQuery("SELECT source,event_id,owner,amount FROM grants LIMIT 0").close();
                s.executeQuery("SELECT request,owner,sequence,chance,reward_id,payload,state FROM openings LIMIT 0").close();
                // Read the entire ledger under one SQLite write lock: no new grant or
                // opening can appear between the independent balance/history scans.
                s.execute("BEGIN IMMEDIATE");
                try {
                    try (var rs = s.executeQuery("SELECT sql FROM sqlite_master WHERE type='index' AND name='one_unresolved_opening'")) {
                        if (!rs.next() || !UNRESOLVED_INDEX.equals(rs.getString(1))) throw new SQLException("invalid unresolved index");
                    }
                    validateHistory(); s.execute("COMMIT");
                }
                catch (SQLException | RuntimeException e) {
                    try { s.execute("ROLLBACK"); } catch (SQLException rollback) { e.addSuppressed(rollback); }
                    throw e;
                }
            }
        } catch (SQLException | RuntimeException e) { try { db.close(); } catch (SQLException close) { e.addSuppressed(close); } throw e; }
    }

    private static UUID canonicalUuid(String value) {
        UUID parsed = UUID.fromString(value);
        if (!parsed.toString().equals(value)) throw new IllegalArgumentException("noncanonical UUID");
        return parsed;
    }

    /** Checks internal consistency only, not source authorization, delivery, or backup freshness. */
    private void validateHistory() throws SQLException {
        try {
            Map<UUID, Long> granted = new HashMap<>();
            try (var s = db.createStatement(); var rows = s.executeQuery("SELECT source,event_id,owner,amount FROM grants")) {
                while (rows.next()) {
                    sourceId(rows.getString(1)); sourceId(rows.getString(2));
                    UUID owner = canonicalUuid(rows.getString(3));
                    long amount = rows.getLong(4);
                    if (rows.wasNull() || amount < 1 || amount > MAX_GRANT) throw new IllegalArgumentException("invalid grant");
                    granted.put(owner, Math.addExact(granted.getOrDefault(owner, 0L), amount));
                }
            }
            UUID owner = null; long sequence = 0; boolean unresolved = false;
            try (var s = db.createStatement(); var rows = s.executeQuery("SELECT request,owner,sequence,chance,reward_id,payload,state FROM openings ORDER BY owner,sequence")) {
                while (rows.next()) {
                    canonicalUuid(rows.getString(1)); UUID nextOwner = canonicalUuid(rows.getString(2));
                    if (!nextOwner.equals(owner)) { owner = nextOwner; sequence = 0; unresolved = false; }
                    if (unresolved) throw new IllegalArgumentException("opening follows unresolved outcome");
                    long actual = rows.getLong(3);
                    if (rows.wasNull() || actual != Math.addExact(sequence, 1L)) throw new IllegalArgumentException("opening sequence gap");
                    sequence = actual;
                    if (sequence > granted.getOrDefault(owner, 0L)) throw new IllegalArgumentException("openings exceed grants");
                    long chance = rows.getLong(4);
                    if (rows.wasNull() || chance < 0 || chance > BoxOdds.BASIS_POINTS) throw new IllegalArgumentException("invalid chance");
                    new Reward(rows.getString(5), rows.getString(6));
                    State state = State.valueOf(rows.getString(7));
                    unresolved = state != State.DELIVERED;
                }
            }
        } catch (IllegalArgumentException | ArithmeticException | NullPointerException invalid) {
            throw new SQLException("box history inconsistent; recovery required", invalid);
        }
    }

    private synchronized <T> T transaction(Work<T> action) throws Exception {
        try (var s = db.createStatement()) { s.execute("BEGIN IMMEDIATE"); }
        try {
            T value = action.run();
            try (var s = db.createStatement()) { s.execute("COMMIT"); }
            return value;
        } catch (Exception | Error e) {
            try (var s = db.createStatement()) { s.execute("ROLLBACK"); } catch (SQLException rollback) { e.addSuppressed(rollback); }
            throw e;
        }
    }
    private static void sourceId(String value) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}")) throw new IllegalArgumentException("invalid source id");
    }
    /** false means an identical event was already recorded; conflicting reuse throws. */
    public boolean grant(String source, String eventId, UUID owner, int amount) throws Exception {
        sourceId(source); sourceId(eventId); Objects.requireNonNull(owner);
        if (amount < 1 || amount > MAX_GRANT) throw new IllegalArgumentException("invalid grant amount");
        return transaction(() -> {
            try (var q = db.prepareStatement("SELECT owner,amount FROM grants WHERE source=? AND event_id=?")) {
                q.setString(1,source); q.setString(2,eventId);
                try (var rs = q.executeQuery()) {
                    if (rs.next()) {
                        if (!owner.toString().equals(rs.getString(1)) || amount != rs.getInt(2)) throw new SQLException("grant id conflict");
                        return false;
                    }
                }
            }
            try (var q = db.prepareStatement("INSERT INTO grants VALUES(?,?,?,?)")) {
                q.setString(1,source); q.setString(2,eventId); q.setString(3,owner.toString()); q.setInt(4,amount); q.executeUpdate();
            }
            return true;
        });
    }
    private Balance balanceInTransaction(UUID owner) throws SQLException {
        long grants, openings;
        try (var q = db.prepareStatement("SELECT COALESCE(SUM(amount),0) FROM grants WHERE owner=?")) {
            q.setString(1,owner.toString()); try (var rs = q.executeQuery()) { if (!rs.next()) throw new SQLException("missing balance"); grants=rs.getLong(1); }
        }
        try (var q = db.prepareStatement("SELECT COUNT(*) FROM openings WHERE owner=?")) {
            q.setString(1,owner.toString()); try (var rs = q.executeQuery()) { if (!rs.next()) throw new SQLException("missing count"); openings=rs.getLong(1); }
        }
        if (grants < 0 || openings < 0 || openings > grants) throw new SQLException("invalid key balance");
        return new Balance(grants - openings, openings);
    }
    public Balance balance(UUID owner) throws Exception { Objects.requireNonNull(owner); return transaction(() -> balanceInTransaction(owner)); }
    private static Opening read(ResultSet rs) throws SQLException {
        try {
            return new Opening(UUID.fromString(rs.getString("request")), UUID.fromString(rs.getString("owner")), rs.getLong("sequence"), rs.getInt("chance"),
                    new Reward(rs.getString("reward_id"),rs.getString("payload")), State.valueOf(rs.getString("state")));
        } catch (RuntimeException e) { throw new SQLException("invalid stored opening", e); }
    }
    private Opening find(UUID request) throws SQLException {
        try (var q = db.prepareStatement("SELECT * FROM openings WHERE request=?")) {
            q.setString(1,request.toString()); try (var rs = q.executeQuery()) { return rs.next() ? read(rs) : null; }
        }
    }
    public Opening opening(UUID request) throws Exception { Objects.requireNonNull(request); return transaction(() -> find(request)); }
    public UUID lineage() { return lineage; }

    /**
     * Compare a complete, independent Core source receipt snapshot with all openings.
     * Caller must hold exclusive ownership of the source across the bank snapshot and
     * this journal transaction. A null, stale or partial snapshot is not proof.
     */
    public boolean coinHistoryMatches(Map<UUID, Map<String, Long>> receipts) throws Exception {
        if (receipts == null) return false;
        return transaction(() -> {
            Map<UUID, Opening> coins = new HashMap<>();
            try (var q = db.prepareStatement("SELECT request,owner,sequence,chance,reward_id,payload,state FROM openings"); var rows = q.executeQuery()) {
                while (rows.next()) {
                    Opening opening = read(rows);
                    String payload = opening.reward().payload();
                    if (!payload.startsWith(BoxCoinDelivery.EPOCH + ":")) continue;
                    if (BoxCoinDelivery.amount(payload) < 1 || coins.put(opening.request(), opening) != null) return false;
                }
            }
            for (var owner : receipts.entrySet()) {
                if (owner.getKey() == null || owner.getValue() == null || owner.getValue().isEmpty()) return false;
                for (var row : owner.getValue().entrySet()) {
                    UUID request;
                    try { request = canonicalUuid(row.getKey()); } catch (IllegalArgumentException | NullPointerException invalid) { return false; }
                    Opening opening = coins.get(request);
                    if (row.getValue() == null || opening == null || !owner.getKey().equals(opening.owner())
                            || opening.state() == State.PENDING || row.getValue() != BoxCoinDelivery.amount(opening.reward().payload())) return false;
                }
            }
            for (var opening : coins.values()) {
                if (opening.state() == State.DELIVERED) {
                    var ownerReceipts = receipts.get(opening.owner());
                    if (ownerReceipts == null || !Long.valueOf(BoxCoinDelivery.amount(opening.reward().payload())).equals(ownerReceipts.get(opening.request().toString()))) return false;
                }
            }
            return true;
        });
    }
    /** Persist one fixed outcome and key consumption together; a retry returns the existing record without rerolling. */
    public Opening open(UUID request, UUID owner, BoxOdds.CurseCurve curve, Selector selector) throws Exception {
        Objects.requireNonNull(request); Objects.requireNonNull(owner); Objects.requireNonNull(curve); Objects.requireNonNull(selector);
        return transaction(() -> {
            Opening old = find(request);
            if (old != null) {
                if (!old.owner().equals(owner)) throw new SQLException("opening id conflict");
                return old;
            }
            Balance balance = balanceInTransaction(owner);
            if (balance.keys() == 0) throw new SQLException("no keys");
            try (var q = db.prepareStatement("SELECT 1 FROM openings WHERE owner=? AND state <> 'DELIVERED' LIMIT 1")) {
                q.setString(1,owner.toString()); try (var rs=q.executeQuery()) { if (rs.next()) throw new SQLException("unresolved opening"); }
            }
            long sequence = Math.addExact(balance.openings(), 1);
            int chance = curve.chance(balance.openings());
            Reward reward = Objects.requireNonNull(selector.choose(balance.openings()));
            try (var q = db.prepareStatement("INSERT INTO openings VALUES(?,?,?,?,?,?,'PENDING')")) {
                q.setString(1,request.toString()); q.setString(2,owner.toString()); q.setLong(3,sequence);
                q.setInt(4,chance); q.setString(5,reward.id()); q.setString(6,reward.payload()); q.executeUpdate();
            }
            return new Opening(request,owner,sequence,chance,reward,State.PENDING);
        });
    }
    /** State changes are witnesses only; they do not execute or verify a delivery. */
    public boolean transition(UUID request, State expected, State next) throws Exception {
        Objects.requireNonNull(request); Objects.requireNonNull(expected); Objects.requireNonNull(next);
        if (!((expected == State.PENDING && next == State.EXECUTING) || (expected == State.EXECUTING && (next == State.DELIVERED || next == State.REVIEW))))
            throw new IllegalArgumentException("unsafe transition");
        return transaction(() -> {
            try (var q = db.prepareStatement("UPDATE openings SET state=? WHERE request=? AND state=?")) {
                q.setString(1,next.name()); q.setString(2,request.toString()); q.setString(3,expected.name()); return q.executeUpdate() == 1;
            }
        });
    }
    /** Call only after exclusive startup: in-flight non-idempotent deliveries require manual review. */
    public int quarantineInterrupted() throws Exception {
        return transaction(() -> { try (var s = db.createStatement()) { return s.executeUpdate("UPDATE openings SET state='REVIEW' WHERE state='EXECUTING'"); } });
    }
    @Override public synchronized void close() throws SQLException { db.close(); }
}
