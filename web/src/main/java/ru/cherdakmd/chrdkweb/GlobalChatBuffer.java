package ru.cherdakmd.chrdkweb;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * In-memory bounded snapshot for a future global chat bridge. This is NOT a listener,
 * HTTP endpoint, permission check or proof that a message was actually delivered.
 * Only a trusted integration may append a confirmed public global message. In particular,
 * do not connect this to the current Core global listener: it fires before later chat
 * event handlers can cancel or alter the event.
 *
 * No messages survive close or restart. Consumers must render text as text, not HTML.
 */
final class GlobalChatBuffer implements AutoCloseable {
    private static final Pattern PLAYER_NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final int MAX_MESSAGE_LENGTH = 2048;
    private static final int MAX_CAPACITY = 1000;
    private static final Duration MAX_RETENTION = Duration.ofHours(24);
    record Message(String playerName, String text) { }
    private record TimedMessage(Message message, long addedAt) { }

    private final int capacity;
    private final long retentionNanos;
    private final LongSupplier clock;
    private final ArrayDeque<TimedMessage> messages = new ArrayDeque<>();
    private boolean closed;

    GlobalChatBuffer(int capacity, Duration retention) {
        this(capacity, retention, System::nanoTime);
    }
    GlobalChatBuffer(int capacity, Duration retention, LongSupplier clock) {
        if (capacity < 1 || capacity > MAX_CAPACITY || retention == null || retention.isZero()
                || retention.isNegative() || retention.compareTo(MAX_RETENTION) > 0)
            throw new IllegalArgumentException("Invalid chat buffer limits");
        this.capacity = capacity;
        this.retentionNanos = retention.toNanos();
        this.clock = Objects.requireNonNull(clock);
    }

    /** Returns false for malformed input or after close; no partial or truncated message is stored. */
    synchronized boolean append(String playerName, String text) {
        if (closed || playerName == null || !PLAYER_NAME.matcher(playerName).matches() || !validText(text)) return false;
        long now = clock.getAsLong();
        purge(now);
        while (messages.size() >= capacity) messages.removeFirst();
        messages.addLast(new TimedMessage(new Message(playerName, text), now));
        return true;
    }

    /** Immutable oldest-first snapshot; callers must not treat the buffer as a durable chat log. */
    synchronized List<Message> snapshot() {
        if (closed) return List.of();
        purge(clock.getAsLong());
        return messages.stream().map(TimedMessage::message).toList();
    }

    /** Atomic availability/snapshot check for an HTTP response; closed is not an empty feed. */
    synchronized List<Message> snapshotIfOpen() {
        if (closed) return null;
        return snapshot();
    }

    private void purge(long now) {
        while (!messages.isEmpty() && now - messages.getFirst().addedAt() >= retentionNanos) messages.removeFirst();
    }
    private static boolean validText(String text) {
        if (text == null || text.isBlank() || text.length() > MAX_MESSAGE_LENGTH) return false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isISOControl(c)) return false;
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(++i))) return false;
            } else if (Character.isLowSurrogate(c)) return false;
        }
        return true;
    }
    @Override public synchronized void close() { messages.clear(); closed = true; }
}
