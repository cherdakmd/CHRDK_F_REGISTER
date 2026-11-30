package ru.cherdakmd.chrdkregister;

import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;

/**
 * Experimental, disconnected event correlation for a future global-chat bridge.
 * A candidate is NOT proof of actual delivery or of a publicly visible audience.
 * Call captureGlobal only for a Core-classified global message after moderation.
 * Call finish for every event (including cancelled ones) at MONITOR, on the event
 * dispatch thread. Never expose this to the web without further privacy analysis.
 * This class does not register handlers or modify the existing chat bridges.
 */
final class GlobalChatCandidates implements AutoCloseable {
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final int MAX_VIEWERS = 512, MAX_TEXT = 2048;
    private static final Duration MAX_TTL = Duration.ofSeconds(30);
    record Candidate(String playerName, String filteredText) {
        @Override public String toString() { return "Candidate[redacted]"; }
    }
    private record Pending(long time, Player player, String playerName, String filteredText,
                           Component message, ChatRenderer renderer, Set<Audience> viewers) { }
    private final Map<AsyncChatEvent, Pending> pending = new IdentityHashMap<>();
    private final int capacity;
    private final long ttl;
    private final LongSupplier clock;
    private boolean closed;

    GlobalChatCandidates(int capacity, Duration ttl, LongSupplier clock) {
        if (capacity < 1 || capacity > 1024 || ttl == null || ttl.isNegative() || ttl.isZero()
                || ttl.compareTo(MAX_TTL) > 0 || clock == null) throw new IllegalArgumentException("Invalid candidate limits");
        this.capacity = capacity; this.ttl = ttl.toNanos(); this.clock = clock;
    }

    /** Only the trusted Core channel classifier may call this, never a user-supplied flag. */
    synchronized boolean captureGlobal(AsyncChatEvent event, String filteredText) {
        if (closed || event == null) return false;
        long now = clock.getAsLong();
        purge(now);
        // A second capture for one event is ambiguous; invalidate rather than overwrite.
        if (pending.remove(event) != null) return false;
        if (pending.size() >= capacity || !validText(filteredText)) return false;
        try {
            if (event.isCancelled()) return false;
            Player player = event.getPlayer();
            String name = player == null ? null : player.getName();
            Component message = event.message();
            ChatRenderer renderer = event.renderer();
            Set<Audience> viewers = copyViewers(event.viewers());
            if (name == null || !NAME.matcher(name).matches() || message == null || renderer == null || viewers == null || viewers.isEmpty()) return false;
            pending.put(event, new Pending(now, player, name, filteredText, message, renderer, viewers));
            return true;
        } catch (RuntimeException error) { return false; }
    }

    /** Consume once, even on failure. A later MONITOR handler can still change the event. */
    synchronized Candidate finish(AsyncChatEvent event) {
        if (closed || event == null) return null;
        Pending entry = pending.remove(event);
        if (entry == null || clock.getAsLong() - entry.time() >= ttl) return null;
        try {
            if (event.isCancelled() || event.getPlayer() != entry.player()
                    || !entry.playerName().equals(entry.player().getName())
                    || !entry.message().equals(event.message()) || event.renderer() != entry.renderer()) return null;
            Set<Audience> current = copyViewers(event.viewers());
            if (current == null || current.isEmpty() || !sameViewers(entry.viewers(), current)) return null;
            return new Candidate(entry.playerName(), entry.filteredText());
        } catch (RuntimeException error) { return null; }
    }

    private void purge(long now) { pending.values().removeIf(value -> now - value.time() >= ttl); }
    private static Set<Audience> copyViewers(Set<Audience> source) {
        if (source == null || source.size() > MAX_VIEWERS) return null;
        Set<Audience> copy = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Audience audience : source) {
            if (audience == null || copy.size() >= MAX_VIEWERS) return null;
            copy.add(audience);
        }
        return copy;
    }
    private static boolean sameViewers(Set<Audience> first, Set<Audience> second) {
        return first.size() == second.size() && first.containsAll(second);
    }
    private static boolean validText(String text) {
        if (text == null || text.isBlank() || text.length() > MAX_TEXT) return false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isISOControl(c)) return false;
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(++i))) return false;
            } else if (Character.isLowSurrogate(c)) return false;
        }
        return true;
    }
    @Override public synchronized void close() { pending.clear(); closed = true; }
}
