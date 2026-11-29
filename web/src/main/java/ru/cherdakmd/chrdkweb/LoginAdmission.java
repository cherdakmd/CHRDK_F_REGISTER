package ru.cherdakmd.chrdkweb;

import java.net.InetAddress;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.HashSet;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Additional, in-memory admission guard for future web credential verification.
 * It counts ALL admitted attempts, not just failures. It is not a replacement for
 * Core's persistent account/IP throttle, CAPTCHA or factor checks, and is not
 * wired to any HTTP route. Only one web attempt per account can be in flight;
 * this does not serialize attempts from the game. Callers must close the permit
 * in a finally block after all checks and bookkeeping, not just after hashing.
 */
final class LoginAdmission implements AutoCloseable {
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private final int concurrentLimit, globalLimit, accountLimit, ipLimit, maxKeys;
    private final long window;
    private final LongSupplier clock;
    private final Map<String, Counter> accounts = new HashMap<>(), peers = new HashMap<>();
    private final Set<String> activeAccounts = new HashSet<>();
    private Counter global;
    private int inFlight;
    private boolean closed;

    private static final class Counter {
        final long started;
        int count;
        Counter(long started) { this.started = started; }
    }
    LoginAdmission(int concurrentLimit, int globalLimit, int accountLimit, int ipLimit, int maxKeys, Duration window) {
        this(concurrentLimit, globalLimit, accountLimit, ipLimit, maxKeys, window, System::nanoTime);
    }
    LoginAdmission(int concurrentLimit, int globalLimit, int accountLimit, int ipLimit, int maxKeys, Duration window, LongSupplier clock) {
        if (concurrentLimit < 1 || concurrentLimit > 32 || globalLimit < 1 || globalLimit > 100_000
                || accountLimit < 1 || accountLimit > globalLimit || ipLimit < 1 || ipLimit > globalLimit
                || maxKeys < 1 || maxKeys > 100_000 || window == null || window.isNegative() || window.isZero()
                || window.compareTo(Duration.ofHours(1)) > 0) throw new IllegalArgumentException("Invalid admission limits");
        this.concurrentLimit = concurrentLimit; this.globalLimit = globalLimit; this.accountLimit = accountLimit;
        this.ipLimit = ipLimit; this.maxKeys = maxKeys; this.window = window.toNanos(); this.clock = Objects.requireNonNull(clock);
    }
    /**
     * Null means reject without password hashing. peer must be the actual socket peer,
     * or be obtained only from an explicitly configured and validated trusted proxy.
     * Do not expose which limit caused rejection or whether an account exists.
     */
    synchronized Permit acquire(String playerName, InetAddress peer) {
        if (closed || peer == null || playerName == null || !NAME.matcher(playerName).matches()) return null;
        long now = clock.getAsLong();
        if (global == null || expired(global, now)) global = new Counter(now);
        if (inFlight >= concurrentLimit || global.count >= globalLimit) return null;
        String account = playerName.toLowerCase(Locale.ROOT);
        if (activeAccounts.contains(account)) return null;
        String address = Base64.getEncoder().encodeToString(peer.getAddress());
        Counter a = current(accounts, account, now), p = current(peers, address, now);
        if ((a != null && a.count >= accountLimit) || (p != null && p.count >= ipLimit)) return null;
        if (a == null && accounts.size() >= maxKeys) purge(accounts, now);
        if (p == null && peers.size() >= maxKeys) purge(peers, now);
        if ((a == null && accounts.size() >= maxKeys) || (p == null && peers.size() >= maxKeys)) return null;
        if (a == null) { a = new Counter(now); accounts.put(account, a); }
        if (p == null) { p = new Counter(now); peers.put(address, p); }
        a.count++; p.count++; global.count++; inFlight++; activeAccounts.add(account);
        return new Permit(this, account);
    }
    private Counter current(Map<String, Counter> counters, String key, long now) {
        Counter counter = counters.get(key);
        if (counter != null && expired(counter, now)) { counters.remove(key); return null; }
        return counter;
    }
    private void purge(Map<String, Counter> counters, long now) { counters.values().removeIf(counter -> expired(counter, now)); }
    private boolean expired(Counter counter, long now) { return now - counter.started >= window; }
    private synchronized void release(String account) {
        if (!activeAccounts.remove(account)) throw new IllegalStateException("Unknown admission permit");
        inFlight--;
    }
    @Override public synchronized void close() { closed = true; accounts.clear(); peers.clear(); global = null; }

    static final class Permit implements AutoCloseable {
        private final LoginAdmission owner;
        private final String account;
        private boolean released;
        private Permit(LoginAdmission owner, String account) { this.owner = owner; this.account = account; }
        @Override public synchronized void close() {
            if (!released) { released = true; owner.release(account); }
        }
        @Override public String toString() { return "Permit[redacted]"; }
    }
}
