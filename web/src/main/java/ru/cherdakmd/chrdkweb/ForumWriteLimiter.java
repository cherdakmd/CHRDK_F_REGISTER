package ru.cherdakmd.chrdkweb;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Bounded in-memory posting throttle by verified Core UUID, shared across sessions.
 * This is not an authentication fence, network DDoS protection or a durable ban.
 * State is lost on restart; the production policy and distributed operation need review.
 */
final class ForumWriteLimiter {
    private static final long WINDOW = Duration.ofMinutes(1).toNanos();
    private static final int MAX_WRITES = 30, MAX_TOPICS = 5, MAX_ACCOUNTS = 5000;
    private static final class History {
        final ArrayDeque<Long> writes=new ArrayDeque<>(), topics=new ArrayDeque<>();
    }
    private final Map<UUID,History> accounts=new HashMap<>();
    private final LongSupplier clock;
    ForumWriteLimiter() { this(System::nanoTime); }
    ForumWriteLimiter(LongSupplier clock) { this.clock=Objects.requireNonNull(clock); }

    synchronized boolean allow(UUID accountId, boolean topic) {
        Objects.requireNonNull(accountId);
        long now=clock.getAsLong();
        History history=accounts.get(accountId);
        if (history==null) {
            if (accounts.size()>=MAX_ACCOUNTS) {
                accounts.values().removeIf(item -> { expire(item,now); return item.writes.isEmpty(); });
                if (accounts.size()>=MAX_ACCOUNTS) return false;
            }
            history=new History(); accounts.put(accountId,history);
        }
        expire(history,now);
        if (history.writes.size()>=MAX_WRITES || topic && history.topics.size()>=MAX_TOPICS) return false;
        history.writes.addLast(now);
        if (topic) history.topics.addLast(now);
        return true;
    }
    private static void expire(History history,long now) {
        expireQueue(history.writes,now); expireQueue(history.topics,now);
    }
    private static void expireQueue(ArrayDeque<Long> times,long now) {
        while (!times.isEmpty()) {
            long elapsed=now-times.peekFirst();
            if (elapsed<0 || elapsed<WINDOW) break; // fail closed if a supplied test clock moves backwards
            times.removeFirst();
        }
    }
}
